#!/usr/bin/env bash
# Live end-to-end check of the notification stream through the gateway, run by `just web-sse-check`.
# It logs in with the two seed accounts (seed-recruiter, seed-candidate; run `just seed` or `just auth-provision` first)
# and creates no user. It creates two jobs whose titles carry the marker zq<12 hex>, and their applications: those jobs and
# applications stay under the seed accounts. `just demo-clean apply` only removes the Search rows with that marker.
# Checks S1 to S8 use curl only. Prints
# `OK <check>`; on the first failure prints `FAIL <check>` and the reason, exit 1. Tokens reach curl through -K and
# bodies through stdin; passwords and tokens are never printed. Bash 3.2 compatible.
set -euo pipefail
cd "$(dirname "$0")/.."

gw=${WEB_SSE_GATEWAY:-http://127.0.0.1:8088}
started=$(date -u +%Y-%m-%dT%H:%M:%SZ)
work=""
bg_pids=""

# cleanup: kills every background stream and removes the scratch dir (under .state/, git-ignored). Runs on EXIT, INT, TERM.
cleanup() {
  local p
  for p in $bg_pids; do kill "$p" 2>/dev/null || true; done
  bg_pids=""
  if [ -n "$work" ]; then rm -rf "$work"; fi
}

# call METHOD URL TOKEN BODY: prints the response body, a newline, then `<status>|<Retry-After>`. A transport failure
# prints status 000 and never exits (the caller decides). The body goes through stdin, the token through an inline -K.
call() {
  local method=$1 url=$2 token=$3 body=${4-}
  local -a args=(-s --max-time 10 -w '\n%{http_code}|%header{retry-after}' -X "$method")
  if [ -n "$body" ]; then
    args+=(-H 'Content-Type: application/json' --data-binary @-)
    if [ -n "$token" ]; then
      printf '%s' "$body" | curl "${args[@]}" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$url" || true
    else
      printf '%s' "$body" | curl "${args[@]}" "$url" || true
    fi
  else
    if [ -n "$token" ]; then
      curl "${args[@]}" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$url" </dev/null || true
    else
      curl "${args[@]}" "$url" </dev/null || true
    fi
  fi
}

ok() {
  echo "OK $1"
}

# fail NAME REASON: prints FAIL and the reason, exit 1 (the EXIT trap stops the streams and removes the scratch dir).
fail() {
  echo "FAIL $1"
  echo "  $2"
  exit 1
}

# detail BODY: the Problem detail of a response body (never the request).
detail() {
  local d
  d=$(printf '%s' "$1" | jq -r '.detail // .title // empty' 2>/dev/null) || true
  printf '%s' "${d:-no detail}"
}

# expect NAME RES WANT: RES is a call answer; OK when its status is WANT. Sets `code` and `body` (globals).
expect() {
  local name=$1 res=$2 want=$3 last
  last=${res##*$'\n'}
  code=${last%%|*}
  body=${res%$'\n'*}
  if [ "$code" = "$want" ]; then
    ok "$name"
  else
    fail "$name" "answered ${code:-nothing}, expected $want: $(detail "$body")"
  fi
}

# want_status NAME GOT WANT: OK when the status is WANT.
want_status() {
  if [ "$2" = "$3" ]; then ok "$1"; else fail "$1" "answered ${2:-nothing}, expected $3"; fi
}

# login_body EMAIL PASSWORD: the password reaches jq through stdin only.
login_body() { printf '%s' "$2" | jq -Rsc --arg e "$1" '{email: $e, password: .}'; }

# jwt_claim TOKEN NAME: a string claim of the JWT payload, decoded without verification (only sub is read here).
jwt_claim() {
  local p=${1#*.}
  p=${p%%.*}
  p=${p//-/+}
  p=${p//_//}
  case $(( ${#p} % 4 )) in
    2) p="$p==" ;;
    3) p="$p=" ;;
  esac
  printf '%s' "$p" | base64 --decode 2>/dev/null | jq -r --arg n "$2" '.[$n] // empty' 2>/dev/null || true
}

# status_of TOKEN [LAST_ID] [MAX]: the status of one GET /notifications/stream, closed after MAX seconds (default 5).
# An empty TOKEN sends no Authorization header. Prints the status only.
status_of() {
  local token=$1 last=${2-} max=${3:-5} url="$gw/notifications/stream"
  if [ -z "$token" ]; then
    curl -s -o /dev/null -w '%{http_code}' --max-time "$max" "$url" || true
  elif [ -z "$last" ]; then
    curl -s -o /dev/null -w '%{http_code}' --max-time "$max" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$url" || true
  else
    curl -s -o /dev/null -w '%{http_code}' --max-time "$max" -H "Last-Event-ID: $last" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$url" || true
  fi
}

# open_stream NAME TOKEN [LAST_ID]: starts a streaming GET of /notifications/stream in the background (curl -sN, bounded
# to 300 s). Headers go to $work/NAME.hdr, frames to $work/NAME.body. The pid is added to bg_pids.
open_stream() {
  local name=$1 token=$2 last=${3-}
  if [ -n "$last" ]; then
    curl -sN --max-time 300 -D "$work/$name.hdr" -o "$work/$name.body" -H "Last-Event-ID: $last" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$gw/notifications/stream" &
  else
    curl -sN --max-time 300 -D "$work/$name.hdr" -o "$work/$name.body" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$gw/notifications/stream" &
  fi
  bg_pids="$bg_pids $!"
}

# kill_streams: stops every background stream opened so far (the slots are freed by the server a moment later).
kill_streams() {
  local p
  for p in $bg_pids; do kill "$p" 2>/dev/null || true; done
  bg_pids=""
}

# status_in FILE: the status of the last response in a header dump, once its blank line has arrived; empty otherwise.
status_in() {
  [ -f "$1" ] || return 0
  tr -d '\r' <"$1" | awk '/^HTTP\//{ c = $2; d = 0 } /^$/{ if (c != "") d = 1 } END { if (d) print c }' || true
}

# wait_status FILE: polls the header dump of a stream request for its status, up to 10 s; prints the status or nothing.
wait_status() {
  local deadline st
  deadline=$(( $(date +%s) + 10 ))
  while :; do
    st=$(status_in "$1")
    if [ -n "$st" ] || [ "$(date +%s)" -ge "$deadline" ]; then
      printf '%s' "$st"
      return 0
    fi
    sleep 0.5
  done
}

# header_value FILE NAME: the value of a header (NAME in lower case) in a header dump; empty when absent.
header_value() {
  [ -f "$1" ] || return 0
  tr -d '\r' <"$1" | tr 'A-Z' 'a-z' | awk -F': ' -v n="$2" '$1 == n { v = $2 } END { print v }' || true
}

# frames FILE: one line per SSE frame, `id<TAB>event<TAB>data`. Comment lines (`: ping`) and frames without data are
# skipped; the id persists to the next frame as the SSE rules say. The server sends one data line per frame.
frames() {
  [ -f "$1" ] || return 0
  tr -d '\r' <"$1" | awk '
    /^id: / { id = substr($0, 5) }
    /^event: / { ev = substr($0, 8) }
    /^data: / { data = substr($0, 7); has = 1 }
    /^$/ { if (has) print id "\t" (ev == "" ? "message" : ev) "\t" data; ev = ""; data = ""; has = 0 }'
}

# complete_ids FILE: the ids of the complete frames only (a frame counts once its blank line has arrived).
complete_ids() {
  frames "$1" | cut -f1 || true
}

# frame_of FILE TYPE: every notification frame in FILE whose data.type is TYPE, as `id<TAB>data`.
frame_of() {
  local fid fev fdata
  frames "$1" | while IFS=$'\t' read -r fid fev fdata; do
    [ "$fev" = notification ] || continue
    if printf '%s' "$fdata" | jq -e --arg t "$2" '.type == $t' >/dev/null 2>&1; then
      printf '%s\t%s\n' "$fid" "$fdata"
    fi
  done
}

# wait_frame FILE TYPE [N]: polls FILE until its Nth notification frame of TYPE (default 1) is there, up to 10 s of wall
# clock. Sets `fid` (the frame id) and `fdata` (its JSON). Returns 1 at the deadline.
wait_frame() {
  local deadline hit
  deadline=$(( $(date +%s) + 10 ))
  while :; do
    hit=$(frame_of "$1" "$2" | awk -v n="${3:-1}" 'NR == n' || true)
    if [ -n "$hit" ]; then
      fid=${hit%%$'\t'*}
      fdata=${hit#*$'\t'}
      return 0
    fi
    if [ "$(date +%s)" -ge "$deadline" ]; then return 1; fi
    sleep 0.5
  done
}

# apply_job JOB_ID NAME: POST /applications/ as the candidate. A 404 (the Applications replica has not seen the job yet)
# is retried for up to 10 s, as applications-demo does. Sets `app_id`.
apply_job() {
  local deadline res last
  deadline=$(( $(date +%s) + 10 ))
  while :; do
    res=$(call POST "$gw/applications/" "$tok_c" "$(jq -cn --arg j "$1" '{job_id: $j}')")
    last=${res##*$'\n'}
    if [ "${last%%|*}" != 404 ] || [ "$(date +%s)" -ge "$deadline" ]; then break; fi
    sleep 0.5
  done
  expect "$2" "$res" 201
  app_id=$(printf '%s' "$body" | jq -r '.id // empty')
}

# stream_lines NAME: the /stream access lines of container NAME since the script start (a generous window).
stream_lines() {
  docker logs --since "$started" "$1" 2>&1 | grep -c '"/stream"' || true
}

# settled_count NAME: the count of stream_lines once it has stayed the same for 2 s (polls every 0.5 s, at most 6 s).
# 2 s of silence, not less: the access line of a stream is written when its connection closes, which can lag the kill by a moment.
settled_count() {
  local deadline last c same=0
  deadline=$(( $(date +%s) + 6 ))
  last=$(stream_lines "$1")
  while [ "$same" -lt 4 ] && [ "$(date +%s)" -lt "$deadline" ]; do
    sleep 0.5
    c=$(stream_lines "$1")
    if [ "$c" = "$last" ]; then same=$((same + 1)); else same=0; last=$c; fi
  done
  printf '%s' "$last"
}

# scaled_up: prints true when training-notifications-b-1 is running (just scale-up), otherwise false.
scaled_up() {
  local r
  r=$(docker inspect training-notifications-b-1 2>/dev/null | jq -r '.[0].State.Running' 2>/dev/null || true)
  if [ "$r" = true ]; then echo true; else echo false; fi
}

# reconnect_ok TOKEN LAST_ID: one reconnect bounded to 2 s, retried while the server answers 429 (a slot is freed a
# moment after a client drops) for up to 10 s. Returns 0 on 200.
reconnect_ok() {
  local deadline code
  deadline=$(( $(date +%s) + 10 ))
  while :; do
    code=$(status_of "$1" "$2" 2)
    if [ "$code" = 200 ]; then return 0; fi
    if [ "$code" != 429 ] || [ "$(date +%s)" -ge "$deadline" ]; then return 1; fi
    sleep 0.5
  done
}

# expect_profile NAME RES: a profile create answers 201 (new) or 409 (already there); both are fine.
expect_profile() {
  local name=$1 res=$2 last
  last=${res##*$'\n'}
  code=${last%%|*}
  if [ "$code" = 201 ] || [ "$code" = 409 ]; then ok "$name"; else fail "$name" "answered ${code:-nothing}, expected 201 or 409"; fi
}

# ---- main
echo "web-sse-check: uses the seed accounts (creates jobs and applications, no users)"
health=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$gw/auth/health" || true)
if [ "$health" != 200 ]; then
  fail gateway "GET $gw/auth/health answered ${health:-nothing}: the gateway is not answering: run just services-up"
fi

# The scratch dir lives under .state/ (git-ignored), made by mktemp -d; the trap removes it.
mkdir -p "$PWD/.state"
work=$(mktemp -d "$PWD/.state/web-sse-check.XXXXXX")
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

email_r="seed-recruiter@example.com"
email_c="seed-candidate@example.com"
marker="zq$(openssl rand -hex 6)"
# The seed password: the same value `just seed` provisions. It reaches jq through stdin (login_body), never argv.
pw_r=${SEED_PASSWORD:-seed-lab-password-1}
pw_c=$pw_r

res=$(call POST "$gw/auth/login" "" "$(login_body "$email_r" "$pw_r")")
expect "log in the seed recruiter" "$res" 200
tok_r=$(printf '%s' "$body" | jq -r '.access_token // empty')
[ -n "$tok_r" ] || fail "log in the seed recruiter" "the answer has no access_token"
res=$(call POST "$gw/auth/login" "" "$(login_body "$email_c" "$pw_c")")
expect "log in the seed candidate" "$res" 200
tok_c=$(printf '%s' "$body" | jq -r '.access_token // empty')
[ -n "$tok_c" ] || fail "log in the seed candidate" "the answer has no access_token"
sub_c=$(jwt_claim "$tok_c" sub)
[ -n "$sub_c" ] || fail "read the candidate's sub" "the token has no sub claim"

# The Users profiles: without them actor_name is always null. 201 (new) or 409 (already there) both mean the profile exists.
res=$(call POST "$gw/users/" "$tok_r" "$(jq -cn --arg e "$email_r" '{email: $e, display_name: "Seed Recruiter"}')")
expect_profile "the seed recruiter's profile (Users)" "$res"
res=$(call POST "$gw/users/" "$tok_c" "$(jq -cn --arg e "$email_c" '{email: $e, display_name: "Seed Candidate"}')")
expect_profile "the seed candidate's profile (Users)" "$res"

job_body() { jq -cn --arg t "$1" '{title: $t, description: "Created by just web-sse-check.", company: "Lab SSE check", location: "Remote"}'; }
res=$(call POST "$gw/jobs/" "$tok_r" "$(job_body "$marker engineer one")")
expect "publish job 1 as the recruiter" "$res" 201
job1=$(printf '%s' "$body" | jq -r '.id // empty')
res=$(call POST "$gw/jobs/" "$tok_r" "$(job_body "$marker engineer two")")
expect "publish job 2 as the recruiter" "$res" 201
job2=$(printf '%s' "$body" | jq -r '.id // empty')

open_stream cand "$tok_c"
want_status "the candidate stream answers 200" "$(wait_status "$work/cand.hdr")" 200

# S1: the recruiter stream
open_stream rec "$tok_r"
st=$(wait_status "$work/rec.hdr")
ctype=$(header_value "$work/rec.hdr" content-type)
if [ "$st" != 200 ]; then fail "S1 recruiter stream" "answered ${st:-nothing}, expected 200"; fi
case "$ctype" in
  text/event-stream*) ;;
  *) fail "S1 recruiter stream" "content-type is ${ctype:-absent}, expected text/event-stream" ;;
esac
ok "S1 recruiter stream: 200 text/event-stream"

# S2: the candidate applies to job 1; the recruiter stream shows the frame with the candidate's name
apply_job "$job1" "S2 the candidate applies to job 1 (201)"
app1=$app_id
if ! wait_frame "$work/rec.body" application.submitted 1; then
  fail "S2 recruiter stream shows application.submitted" "no such frame within 10 s"
fi
first_id=$fid
actor=$(printf '%s' "$fdata" | jq -r '.actor_id // empty')
actor_name=$(printf '%s' "$fdata" | jq -r '.actor_name // empty')
[ "$actor" = "$sub_c" ] || fail "S2 recruiter stream shows application.submitted" "actor_id is ${actor:-absent}, expected the candidate's sub"
[ -n "$actor_name" ] || fail "S2 recruiter stream shows application.submitted" "actor_name is null: the Users service gave no name (check that Users answers behind the gateway)"
ok "S2 recruiter stream shows application.submitted from the candidate, with actor_name"

# S3: the candidate applies to job 2; the earlier id comes from the inbox (newest first: items[1] is the first frame),
# and a new stream with that Last-Event-ID replays only the second frame, exactly once
apply_job "$job2" "S3 the candidate applies to job 2 (201)"
if ! wait_frame "$work/rec.body" application.submitted 2; then
  fail "S3 second frame on the recruiter stream" "no second application.submitted within 10 s"
fi
second_id=$fid
res=$(call GET "$gw/notifications/?limit=2" "$tok_r" "")
expect "S3 the recruiter inbox lists the two notifications" "$res" 200
earlier_id=$(printf '%s' "$body" | jq -r '.items[1].id // empty')
[ -n "$earlier_id" ] || fail "S3 the recruiter inbox lists the two notifications" "fewer than two items"
[ "$earlier_id" = "$first_id" ] || fail "S3 the inbox's earlier id is the first live frame" "inbox items[1] is $earlier_id, the first live frame is $first_id"
open_stream rep "$tok_r" "$earlier_id"
want_status "S3 the replay stream answers 200" "$(wait_status "$work/rep.hdr")" 200
# Bounded settle: poll up to 2 s for the expected frame, then wait 1 s more so a duplicate is counted too.
deadline=$(( $(date +%s) + 2 ))
until [ "$(complete_ids "$work/rep.body" | grep -cx "$second_id" || true)" -ge 1 ] || [ "$(date +%s)" -ge "$deadline" ]; do
  sleep 0.5
done
sleep 1
replayed=$(complete_ids "$work/rep.body")
if [ "$replayed" != "$second_id" ]; then
  fail "S3 replay after Last-Event-ID" "complete replayed ids were ${replayed:-none}, expected only $second_id once (not $earlier_id)"
fi
ok "S3 Last-Event-ID replays the second frame exactly once"

# S4: the recruiter accepts application 1; the candidate stream (opened before the applications) shows it
res=$(call POST "$gw/applications/$app1/decision" "$tok_r" '{"decision":"accepted"}')
expect "S4 the recruiter accepts application 1 (200)" "$res" 200
if ! wait_frame "$work/cand.body" application.accepted 1; then
  fail "S4 candidate stream shows application.accepted" "no such frame within 10 s"
fi
ok "S4 candidate stream shows application.accepted"

# S5: a stream without a token is 401; a malformed Last-Event-ID is 400 (with a token, so auth passes first)
want_status "S5 a stream without a token answers 401" "$(status_of "")" 401
want_status "S5 Last-Event-ID not-an-id answers 400" "$(status_of "$tok_r" not-an-id)" 400

# S6: with S1 and the replay stream open, three more make five; the sixth is refused
# (rare: a server-side listener resubscribe can free a slot, and then the sixth answers 200)
# The cap is per process: under scale-up nginx splits requests between two instances, so the 429 is not asserted then.
if [ "$(scaled_up)" = true ]; then
  echo "SKIP S6 per-process cap under scale-up"
else
  open_stream s6a "$tok_r"
  want_status "S6 the third stream answers 200" "$(wait_status "$work/s6a.hdr")" 200
  open_stream s6b "$tok_r"
  want_status "S6 the fourth stream answers 200" "$(wait_status "$work/s6b.hdr")" 200
  open_stream s6c "$tok_r"
  want_status "S6 the fifth stream answers 200" "$(wait_status "$work/s6c.hdr")" 200
  want_status "S6 the sixth stream is refused with 429" "$(status_of "$tok_r")" 429
fi

# S7: mark the recruiter's NEWEST notification read (the code takes items[0] of the inbox, which is newest first)
res=$(call GET "$gw/notifications/?limit=1" "$tok_r" "")
expect "S7 the recruiter inbox lists a notification" "$res" 200
nid=$(printf '%s' "$body" | jq -r '.items[0].id // empty')
[ -n "$nid" ] || fail "S7 the recruiter inbox lists a notification" "the inbox has no items"
res=$(call POST "$gw/notifications/$nid/read" "$tok_r" "")
expect "S7 POST read answers 200" "$res" 200
read_at=$(printf '%s' "$body" | jq -r '.read_at // empty')
[ -n "$read_at" ] || fail "S7 read_at is set" "read_at is null after the read"
ok "S7 read_at is set on the first notification"

# S8: two instances, only when training-notifications-b-1 runs. Only the 20 reconnects count: each instance's
# /stream lines are read as a baseline before them and again after them, and the deltas are the answer. A killed
# stream logs its line when it ends, so every count is read after a bounded settle.
kill_streams
b_running=$(docker inspect training-notifications-b-1 2>/dev/null | jq -r '.[0].State.Running' 2>/dev/null || true)
if [ "$b_running" != true ]; then
  echo "SKIP two-instance: training-notifications-b-1 is not running (just scale-up starts it)"
else
  base_1=$(settled_count training-notifications-1)
  base_b=$(settled_count training-notifications-b-1)
  n=0
  while [ "$n" -lt 20 ]; do
    n=$((n + 1))
    if ! reconnect_ok "$tok_r" "$first_id"; then
      fail "S8 two-instance reconnect $n" "the reconnect with Last-Event-ID $first_id did not answer 200 within 10 s"
    fi
  done
  now_1=$(settled_count training-notifications-1)
  now_b=$(settled_count training-notifications-b-1)
  d1=$((now_1 - base_1))
  db=$((now_b - base_b))
  if [ $((d1 + db)) -ne 20 ]; then
    fail "S8 two-instance: 20 reconnects, 20 /stream lines" "training-notifications-1 logged $d1, training-notifications-b-1 logged $db (total $((d1 + db)), expected 20)"
  fi
  if [ "$d1" -lt 1 ] || [ "$db" -lt 1 ]; then
    fail "S8 two-instance: both instances served reconnects" "the reconnects reached one instance only: training-notifications-1 logged $d1, training-notifications-b-1 logged $db"
  fi
  ok "S8 two-instance: training-notifications-1 logged $d1 /stream lines, training-notifications-b-1 logged $db"
fi

echo "web-sse-check: the jobs and applications of this run stay under the seed accounts; demo-clean apply only removes their Search rows (docs/runbook.md)"
echo "web-sse-check: OK"
