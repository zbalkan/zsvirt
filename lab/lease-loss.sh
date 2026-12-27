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
#!/bin/bash
# $1: VG name. Must not access the storage, which is not available at this point.
# lvmlockctl drops the lock of the VG if this succeeds, so report any volume that is not blocked.
vg=${1//-/--}
failed=0
maps=$(dmsetup ls) || exit 1
for lv in $(echo "$maps" | awk '{print $1}' | grep "^${vg}-" | grep -v "^${vg}-lvmlock$"); do
    timeout -s SIGKILL 10 dmsetup wipe_table --noflush --nolockfs "$lv" || failed=1
    logger -t zstack-block-vg "block $lv after the lease of $1 was lost, failed: $failed"
done
exit $failed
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
say "hook log: $(journalctl -t zstack-block-vg -o short --no-pager 2>/dev/null | tail -3 | tr '\n' ';')"; say "lvmlockctl: $(lvmlockctl -i 2>&1 | grep -E '^VG|LK LV|info' | head -5 | tr '\n' ';')"
grep -hE "lvmlockctl|kill" /var/log/sanlock.log | tail -5
say "LV table: $(dmsetup table $VG-vol)"

# Second host: its own path to the array, its own sanlock daemon.
read -r _ LSZ _ _ LOFF < <(dmsetup table $VG-lvmlock); dmsetup create lockB --table "0 $LSZ linear $LOOP $LOFF"
read -r VOFF VSZ < <(echo "$((OFF*8)) 204800"); dmsetup create volB --table "0 $VSZ linear $LOOP $VOFF"
RES=$(sanlock direct dump /dev/mapper/lockB 2>/dev/null | awk '$2=="lvm_labvg" && length($3)>30 {print $1":"$3; exit}'); ROFF=${RES%%:*}; RID=${RES#*:}
mkdir -p /run/sanlockB; export SANLOCK_RUN_DIR=/run/sanlockB
sanlock daemon -w 0 -h 0 -l 0 -U root -G root -e hostB
sleep 1; sanlock client add_lockspace -s lvm_$VG:2:/dev/mapper/lockB:0 -o $IO; say "host B joined: rc=$?"
T1=$(date +%s); GOT=no; say "lease of the volume: id=$RID offset=$ROFF"
while [ $(( $(date +%s) - T1 )) -lt 300 ] && [ $GOT = no ]; do
  sanlock client command -r "lvm_$VG:$RID:/dev/mapper/lockB:$((10#$ROFF))" -c /bin/sleep 900 >/tmp/b.out 2>&1 & C=$!
  while kill -0 $C 2>/dev/null; do sleep 1; sanlock client status | grep '^r ' | grep -qv ADD && { GOT=yes; break; }; done
done
say "$(( $(date +%s) - T0 )) s after the failure"; [ $GOT = yes ] || { tail -3 /tmp/b.out; sanlock client log_dump | tail -8; }
say "host B owns the volume lock: $GOT"
[ $GOT = yes ] && printf 'DATA-OF-HOST-B..' | dd of=/dev/mapper/volB bs=4096 count=1 conv=sync oflag=direct 2>/dev/null
unset SANLOCK_RUN_DIR
say "written by host B: $(dd if=/dev/mapper/volB bs=4096 count=1 iflag=direct 2>/dev/null | head -c 16)"

dmsetup suspend --noflush --nolockfs san; dmsetup load san --table "0 $SIZE linear $LOOP 0"; dmsetup resume san
say "storage of host A is back"; sleep 6
NOW=$(dd if=/dev/mapper/volB bs=4096 count=1 iflag=direct 2>/dev/null | head -c 16)
say "host B reads its volume: $NOW"; say "old writer on host A: $(cut -d' ' -f2- /tmp/writer), process alive: $(kill -0 $W 2>/dev/null && echo yes || echo no)"
if [ $GOT != yes ]; then say "RESULT inconclusive"; elif [ "$NOW" = "DATA-OF-HOST-B.." ]; then say "RESULT data of host B is intact"; else say "RESULT data of host B was OVERWRITTEN by host A"; fi
kill -9 $W; pkill -9 sleep; true
