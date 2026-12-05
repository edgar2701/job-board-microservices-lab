#!/usr/bin/env bash
# Checks of the two-instance Notifications stack, run by `just scale-check` after `just scale-up`.
# Prints `OK <check>` for each passed check; on the first failure prints `FAIL <check>` and the reason on stderr, exit 1.
# Tokens reach curl through -K <(printf ...) and reach `docker exec` on stdin, never in argv.
set -euo pipefail
cd "$(dirname "$0")/.."

# Temporary files (the streams' output) go to TMPDIR, which must be set: never a hard-coded /tmp.
: "${TMPDIR:?scale-check: TMPDIR is not set}"
dir=$(mktemp -d "${TMPDIR%/}/scale-check.XXXXXX")
pids=""
cleanup() {
  for p in $pids; do kill "$p" 2>/dev/null || true; done
  rm -rf "$dir"
}
trap cleanup EXIT

A=training-notifications-1
B=training-notifications-b-1
E=training-aws-emulator-1
GATE=http://127.0.0.1:8088

fail() {
  local name=$1
  shift
  echo "FAIL $name"
  [ $# -eq 0 ] || printf '  %s\n' "$@" >&2
  exit 1
}

# ---- 1. both instances healthy
health() { docker inspect --format '{{.State.Health.Status}}' "$1" 2>/dev/null || true; }
for c in "$A" "$B"; do
  [ "$(health "$c")" = healthy ] || fail health "$c is not healthy (state: '$(health "$c")'): run just scale-up"
done
echo "OK health"

# ---- 2. notifications-b started after aws-emulator (a stale CA is the emulator's namespace restarted under it)
epoch() {
  local s
  s=$(docker inspect --format '{{.State.StartedAt}}' "$1")
  date -u -j -f '%Y-%m-%dT%H:%M:%S' "${s%%[.Z]*}" +%s
}
ea=$(epoch "$E")
eb=$(epoch "$B")
[ "$eb" -ge "$ea" ] || fail started-order \
  "$B started before $E: its network namespace is stale." \
  "After any emulator restart: just services-up, then just scale-up."
echo "OK started-order ($B $eb >= $E $ea, epoch seconds)"

# ---- 3. one consumer group, two members, each owning partitions
kafka() {
  docker compose exec -T -e KAFKA_HEAP_OPTS='-Xmx96m -Xms32m' kafka /opt/kafka/bin/kafka-consumer-groups.sh \
    --bootstrap-server kafka:19092 --describe --group notifications.applications "$@" || true
}
# The CLI prints a blank line, then a header, then one row per member/partition; rows start with the group name.
members() { kafka --members | awk '$1=="notifications.applications"' | wc -l | tr -d ' '; }
owners() { kafka | awk '$1=="notifications.applications" && $7 != "-" {print $7}' | sort -u | wc -l | tr -d ' '; }
deadline=$((SECONDS + 30))
m=0
o=0
while :; do
  m=$(members)
  o=$(owners)
  [ "$m" = 2 ] && [ "$o" = 2 ] && break
  [ "$SECONDS" -lt "$deadline" ] || break
  sleep 2
done
[ "$m" = 2 ] && [ "$o" = 2 ] || fail group \
  "members $m (want 2); consumers owning a partition $o (want 2) after 30 s."
echo "OK group (members $m, consumers owning partitions $o)"

# ---- 4. balance: 20 authenticated requests through nginx, both instances receive at least 3
tok=$(just dev-token "$(uuidgen)" candidate) || fail balance "could not mint a dev token: run just jwt-dev-keys"
t0=$(date +%s)
answered=0
code=000
for i in $(seq 1 20); do
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 \
    -K <(printf 'header = "Authorization: Bearer %s"\n' "$tok") "$GATE/notifications/?limit=20" || true)
  [ "$code" = 200 ] && answered=$((answered + 1)) || true
done
[ "$answered" = 20 ] || fail balance "$((20 - answered)) of 20 requests did not answer 200 (last code $code)"
count() { docker logs --since "$t0" "$1" 2>&1 | jq -Rc 'fromjson? | select(.path=="/" and .method=="GET")' | wc -l | tr -d ' ' || true; }
na=$(count "$A")
nb=$(count "$B")
# -c: one compact object per line, so wc -l counts requests (without it jq pretty-prints and lines are not requests).
[ "$((na + nb))" -ge 20 ] && [ "$na" -ge 3 ] && [ "$nb" -ge 3 ] || fail balance \
  "requests logged by $A: $na; by $B: $nb (want at least 20 in total and at least 3 each)."
echo "OK balance (20 of 20 answered 200; $A logged $na, $B logged $nb)"

# ---- 5. SSE fan-out: one publish on the user's Valkey channel reaches instance A, instance B and nginx
uid=$(uuidgen | tr 'A-Z' 'a-z')
actor=$(uuidgen | tr 'A-Z' 'a-z')
tok5=$(just dev-token "$uid" candidate) || fail sse-fanout "could not mint a dev token: run just jwt-dev-keys"
mark="scale-check-$(uuidgen | tr 'A-Z' 'a-z')"

# open_py CONTAINER URL OUTFILE: a stdlib client run inside CONTAINER. The program and the token go on stdin.
open_py() {
  local container=$1 url=$2 out=$3
  {
    printf 'TOKEN = "%s"\nURL = "%s"\nMARK = "%s"\n' "$tok5" "$url" "$mark"
    cat <<'PY'
import time, urllib.request
req = urllib.request.Request(URL, headers={"Authorization": "Bearer " + TOKEN})
resp = urllib.request.urlopen(req, timeout=40)
print("READY", resp.status, flush=True)
end = time.time() + 40
while time.time() < end:
    line = resp.readline()
    if not line:
        break
    text = line.decode("utf-8", "replace").rstrip("\n")
    print(text, flush=True)
    if MARK in text:
        break
PY
  } | docker exec -i "$container" python >"$out" 2>&1 &
  pids="$pids $!"
}
# open_gate OUTFILE: the same stream through nginx, headers kept in OUTFILE.headers
open_gate() {
  curl -sN --max-time 60 -D "$1.headers" -K <(printf 'header = "Authorization: Bearer %s"\n' "$tok5") \
    "$GATE/notifications/stream" >"$1" 2>/dev/null &
  pids="$pids $!"
}
open_py "$A" http://127.0.0.1:8086/stream "$dir/a.sse"
open_py "$B" http://127.0.0.1:8096/stream "$dir/b.sse"
open_gate "$dir/gate.sse"
for _ in $(seq 1 50); do
  if grep -q '^READY 200' "$dir/a.sse" 2>/dev/null && grep -q '^READY 200' "$dir/b.sse" 2>/dev/null \
    && grep -q ' 200' "$dir/gate.sse.headers" 2>/dev/null; then break; fi
  sleep 0.2
done
grep -q '^READY 200' "$dir/a.sse" 2>/dev/null || fail sse-fanout "stream on $A did not answer 200 within 10 s" "$(cat "$dir/a.sse" 2>/dev/null)"
grep -q '^READY 200' "$dir/b.sse" 2>/dev/null || fail sse-fanout "stream on $B did not answer 200 within 10 s" "$(cat "$dir/b.sse" 2>/dev/null)"
grep -q ' 200' "$dir/gate.sse.headers" 2>/dev/null || fail sse-fanout "stream through nginx did not answer 200 within 10 s"

created=$(date -u +%Y-%m-%dT%H:%M:%S.000Z)
json=$(jq -cn --arg id "$mark" --arg rec "$uid" --arg actor "$actor" --arg at "$created" \
  '{id: $id, type: "application.submitted", recipient_id: $rec, actor_id: $actor, actor_name: null,
    application_id: "scale-check", job_id: "scale-check", created_at: $at, read_at: null, emailed_at: null}')
receivers=$(just valkey PUBLISH "notifications:user:$uid" "$json") || fail sse-fanout "PUBLISH failed: is Valkey up?"

for _ in $(seq 1 25); do
  if grep -q "$mark" "$dir/a.sse" && grep -q "$mark" "$dir/b.sse" && grep -q "$mark" "$dir/gate.sse"; then break; fi
  sleep 0.2
done
miss=""
for f in a b gate; do grep -q "$mark" "$dir/$f.sse" 2>/dev/null || miss="$miss $f"; done
[ -z "$miss" ] || fail sse-fanout "no message within 5 s on:$miss (PUBLISH reached $receivers subscriber(s))"
echo "OK sse-fanout (one PUBLISH, $receivers subscriber(s); seen on $A, $B and through nginx within 5 s)"
