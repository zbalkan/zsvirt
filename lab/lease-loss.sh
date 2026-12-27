#!/usr/bin/env bash
# One host, real lvmlockd and sanlock. A process keeps writing to an exclusively locked LV.
# The storage disappears until the host lease has expired, then returns.
# Question: can the process still write afterwards?
#   none  = no action when the lease is lost
#   block = lvmlockctl_kill_command replaces the LV by an error target
set -uo pipefail
readonly HOOK=$1 IO=5 VG=labvg
say(){ echo "LAB[$HOOK] $(date +%T) $*"; }

modprobe -a dm_mod loop 2>/dev/null
truncate -s 3G /tmp/pv.img; LOOP=$(losetup -f --show /tmp/pv.img); SIZE=$(blockdev --getsz "$LOOP")
dmsetup create san --table "0 $SIZE linear $LOOP 0"

systemctl stop sanlock wdmd lvmlockd 2>/dev/null; pkill -9 sanlock; pkill -9 lvmlockd
mkdir -p /run/sanlock /run/lvm
cat > /usr/local/bin/lab-block <<'B'
#!/usr/bin/env bash
# called by lvmlockd with the VG name
for lv in $(dmsetup ls --target linear | awk '{print $1}' | grep "^$1-" | grep -v lvmlock); do
  dmsetup wipe_table --noflush --nolockfs "$lv" 2>/dev/null || dmsetup wipe_table "$lv"
  logger -t lab-block "blocked $lv"; echo "$(date +%T) blocked $lv" >> /tmp/blocked
done
B
chmod +x /usr/local/bin/lab-block; : > /tmp/blocked
CFG='global { use_lvmlockd = 1 }
devices { filter = [ "a|/dev/mapper/san|", "r|.*|" ] use_devicesfile = 0 }
local { host_id = 1 }'
[ "$HOOK" = block ] && CFG="$CFG
global { lvmlockctl_kill_command = \"/usr/local/bin/lab-block\" }"
echo "$CFG" > /etc/lvm/lvmlocal.conf
sed -i 's/^\(\s*\)filter = .*//' /etc/lvm/lvm.conf
sanlock daemon -w 0 -U root -G root
lvmlockd --sanlock-timeout $IO 2>/dev/null || lvmlockd
sleep 2
vgcreate --shared $VG /dev/mapper/san; vgchange --lock-start $VG
for i in $(seq 40); do lvcreate -y -an -L 100M -n vol $VG >/dev/null 2>&1 && break; sleep 2; done
lvchange -aey $VG/vol && say "LV active: $(lvs --noheadings -o lv_name,lv_active $VG 2>/dev/null | xargs)"
sanlock client status

# stands for a VM process that cannot be killed: it retries for ever
python3 - <<'P' &
import os,mmap,time
fd=os.open('/dev/labvg/vol',os.O_RDWR|os.O_DIRECT|os.O_SYNC); b=mmap.mmap(-1,4096); n=0
while True:
    n+=1; b[0:16]=b'%016d'%n
    try: os.pwrite(fd,b,0); r='OK'
    except OSError as e: r='ERR %d'%e.errno
    open('/tmp/writer','w').write('%d %s %d'%(time.time(),r,n)); time.sleep(0.5)
P
W=$!; sleep 3; say "writer before the failure: $(cut -d' ' -f2- /tmp/writer)"
on_disk(){ dd if=/dev/mapper/san bs=4096 skip="$OFF" count=1 iflag=direct 2>/dev/null | head -c 16; }
OFF=$(( $(dmsetup table $VG-vol | awk '{print $5}') / 8 ))
say "value on the array: $(on_disk)"

say "storage lost"; dmsetup suspend --noflush --nolockfs san; dmsetup load san --table "0 $SIZE error"; dmsetup resume san
T0=$(date +%s); while [ $(( $(date +%s) - T0 )) -lt $((IO*8+45)) ]; do sleep 5; done
say "after $((IO*8+45)) s, longer than the $((IO*8)) s after which another host may take the lock"
say "hook log: $(tr '\n' ';' < /tmp/blocked)"; say "lvmlockctl: $(lvmlockctl -i 2>&1 | grep -E '^VG|LK LV|info' | head -5 | tr '\n' ';')"
grep -hE "lvmlockctl|kill" /var/log/sanlock.log | tail -5
say "LV table: $(dmsetup table $VG-vol)"
dmsetup suspend --noflush --nolockfs san; dmsetup load san --table "0 $SIZE linear $LOOP 0"; dmsetup resume san
A=$(on_disk); say "storage back, value on the array: $A"; sleep 6; B=$(on_disk); say "6 s later:                          $B"
say "writer now: $(cut -d' ' -f2- /tmp/writer), process alive: $(kill -0 $W 2>/dev/null && echo yes || echo no)"
if [ "$A" != "$B" ]; then say "RESULT old writer CAN write after its lease expired"; else say "RESULT old writer is BLOCKED"; fi
kill -9 $W
