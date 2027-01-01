#!/usr/bin/env bash
set -euo pipefail

# Only disposable containers on a dedicated internal Docker network.
if ! docker info >/dev/null 2>&1; then
  echo "Q1 UNSUPPORTED: Docker runtime unavailable"
  exit 1
fi

suffix="${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"
net="zsv-q1-$suffix"
server="zsv-q1-server-$suffix"
client="zsv-q1-client-$suffix"
fixture="$RUNNER_TEMP/zsv-q1-fixture"
classes="$RUNNER_TEMP/zsv-q1-classes"
failed=0
cleanup() {
  docker rm -f "$client" "$server" >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
}
trap cleanup EXIT

mkdir -p "$fixture" "$classes"
printf '%s\n' '{"runningWatchdogFireTimeout":60}' > "$fixture/report.json"
javac -d "$classes" \
  premium/sharedblock/src/main/java/org/zstack/storage/primary/sharedblock/SharedBlockLeaseReadiness.java \
  .github/workflows/SharedBlockProbeCheck.java

docker image pull python:3.12
docker network create --internal "$net" >/dev/null
docker run -d --name "$server" --network "$net" --network-alias peer \
  -v "$fixture:/fixture:ro" python:3.12 \
  python -m http.server 8000 --directory /fixture >/dev/null
docker run -d --name "$client" --network "$net" python:3.12 sleep 600 >/dev/null

probe() {
  docker exec "$client" python -c 'import json,urllib.request; print(json.load(urllib.request.urlopen("http://peer:8000/report.json", timeout=2))["runningWatchdogFireTimeout"])'
}
wait_ready() {
  for i in $(seq 1 10); do
    if probe >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}
check_case() {
  local name="$1" expected="$2" report actual
  if report=$(probe 2>/dev/null); then
    actual=READY
  else
    report=""
    actual=UNKNOWN_RUNTIME
  fi
  if [[ "$actual" == "$expected" ]] && java -cp "$classes" SharedBlockProbeCheck "$report" "$expected"; then
    echo "CASE $name PASS" | tee -a "$GITHUB_STEP_SUMMARY"
  else
    echo "CASE $name FAIL" | tee -a "$GITHUB_STEP_SUMMARY"
    failed=1
  fi
}

wait_ready || true
check_case healthy READY
docker stop --time 2 "$server" >/dev/null
check_case process_interruption UNKNOWN_RUNTIME
docker start "$server" >/dev/null
wait_ready || true
check_case process_restoration READY
docker network disconnect "$net" "$server"
check_case fixture_connectivity_loss UNKNOWN_RUNTIME
docker network connect --alias peer "$net" "$server"
wait_ready || true
check_case fixture_reconnect READY
docker stop --time 2 "$server" >/dev/null
check_case repeated_interruption UNKNOWN_RUNTIME
docker start "$server" >/dev/null
wait_ready || true
check_case repeated_restoration READY
exit "$failed"
