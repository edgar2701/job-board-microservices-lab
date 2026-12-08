#!/usr/bin/env bash
# Seed of the web lab, run by `just seed`. Talks to the gateway; the two accounts come from the auth container (no registration).
# Provisions the two dummy accounts (no registration: `auth.provision` creates or updates them in the auth container,
# with the password on stdin), logs in with both, creates a dummy public profile for each (POST /users/, 409 when it exists),
# then creates the jobs of scripts/seed-jobs.json as the seed recruiter,
# only for titles without an open job of that recruiter (idempotent), and waits up to 30 s until Search finds the last
# title. Prints `seed: OK <created> created, <existing> already there` and exits 0; otherwise prints the reason, exits 1.
# The password (env SEED_PASSWORD, default a published dummy for the local lab) reaches jq through stdin and curl
# through stdin: it is never in argv. Tokens reach curl through -K, never in argv. Errors go to stderr.
set -euo pipefail
cd "$(dirname "$0")/.."

gw=${SEED_GATEWAY:-http://127.0.0.1:8088}
recruiter_email=seed-recruiter@example.com
candidate_email=seed-candidate@example.com
jobs_file=scripts/seed-jobs.json
search_word=Rust

# call METHOD URL TOKEN BODY: prints the response body, a newline, then `<status>|<Retry-After>`.
# A transport error exits 1. The body goes through stdin (--data-binary @-), the token through -K.
# The -K process substitution is written inline on each curl line: bash 3.2 loses it when it sits in an array.
# CALL_MAX_TIME (default 10) bounds the curl call; wait_search sets it for one poll only.
call() {
  local method=$1 url=$2 token=$3 body=${4-}
  local -a args=(-s --max-time "${CALL_MAX_TIME:-10}" -w '\n%{http_code}|%header{retry-after}' -X "$method")
  if [ -n "$body" ]; then
    args+=(-H 'Content-Type: application/json' --data-binary @-)
    if [ -n "$token" ]; then
      printf '%s' "$body" | curl "${args[@]}" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$url" || { echo "seed: no answer from $method $url" >&2; exit 1; }
    else
      printf '%s' "$body" | curl "${args[@]}" "$url" || { echo "seed: no answer from $method $url" >&2; exit 1; }
    fi
  else
    if [ -n "$token" ]; then
      curl "${args[@]}" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$url" </dev/null || { echo "seed: no answer from $method $url" >&2; exit 1; }
    else
      curl "${args[@]}" "$url" </dev/null || { echo "seed: no answer from $method $url" >&2; exit 1; }
    fi
  fi
}

# detail BODY: the Problem detail (or title) of a response body; never the request.
detail() {
  local d
  d=$(printf '%s' "$1" | jq -r '.detail // .title // empty' 2>/dev/null) || true
  printf '%s' "${d:-no detail}"
}

# check LABEL RESPONSE CODE...: the status must be one of CODE. Sets `code` and `body` (globals) to the status and
# the answer body. Otherwise a 429 prints Retry-After, anything else prints the Problem detail, and the script exits 1.
check() {
  local label=$1 res=$2 last retry want
  last=${res##*$'\n'}
  code=${last%%|*}
  retry=${last#*|}
  body=${res%$'\n'*}
  for want in "${@:3}"; do
    if [ "$code" = "$want" ]; then return 0; fi
  done
  if [ "$code" = 429 ]; then
    echo "seed: $label is rate limited (429), Retry-After ${retry:-unknown} s" >&2
    exit 1
  fi
  echo "seed: $label failed with $code: $(detail "$body")" >&2
  exit 1
}

# jwt_claim TOKEN NAME: a string claim of the JWT payload, decoded without verification (only needed for `sub`).
jwt_claim() {
  local p=${1#*.}
  p=${p%%.*}
  p=${p//-/+}
  p=${p//_//}
  case $(( ${#p} % 4 )) in
    2) p="$p==" ;;
    3) p="$p=" ;;
  esac
  printf '%s' "$p" | base64 --decode | jq -r --arg n "$2" '.[$n] // empty'
}

# ensure_profile TOKEN EMAIL NAME: creates the caller's own public profile (POST /users/, docs/openapi/users.yaml).
# 201 when it is new; 409 when the caller already has one or the e-mail is used: both are fine (idempotent).
# The body reaches curl through stdin, like every other call.
ensure_profile() {
  local tok=$1 email=$2 name=$3 profile_body res
  profile_body=$(jq -nc --arg e "$email" --arg n "$name" '{email: $e, display_name: $n, bio: "Dummy profile of the web lab seed."}')
  res=$(call POST "$gw/users/" "$tok" "$profile_body")
  check "create profile $email" "$res" 201 409
  echo "profile $email -> $code"
}

# list_open_jobs TOKEN: sets `items` (one JSON job per line) with every job of GET /jobs/, following next_cursor.
# At most 100 pages; a cursor that was already returned (a cycle such as A, B, A) is an error.
list_open_jobs() {
  local tok=$1 pages=0 cursor="" seen=" " next url
  items=""
  while :; do
    pages=$((pages + 1))
    if [ "$pages" -gt 100 ]; then
      echo "seed: the job list did not end after 100 pages" >&2
      exit 1
    fi
    url="$gw/jobs/?limit=100"
    if [ -n "$cursor" ]; then url="$url&cursor=$(printf '%s' "$cursor" | jq -sRr @uri)"; fi
    res=$(call GET "$url" "$tok" "")
    check "list jobs" "$res" 200
    if ! printf '%s' "$body" | jq -e '.items | type == "array"' >/dev/null 2>&1; then
      echo "seed: unexpected answer from GET $url" >&2
      exit 1
    fi
    items="$items$(printf '%s' "$body" | jq -c '.items[]')"$'\n'
    next=$(printf '%s' "$body" | jq -r '.next_cursor // empty')
    if [ -z "$next" ]; then break; fi
    case "$seen" in
      *" $next "*)
        echo "seed: the job list returned a cursor it had already returned" >&2
        exit 1
        ;;
    esac
    seen="$seen$next "
    cursor=$next
  done
}

# wait_search TITLE: polls Search with the candidate token until TITLE is in the results. The deadline is 30 s of
# wall clock (date +%s before the loop). No poll starts at or after the deadline, and each poll's curl is bounded by
# the time left (at most 10 s, at least 1 s), with a 1 s sleep between polls. A non-200 answer, a transport failure
# or a body without TITLE is retried until the deadline; then the timeout is printed with the last status seen, exit 1.
wait_search() {
  local title=$1 start now left max last_status="none" res last code
  start=$(date +%s)
  while :; do
    now=$(date +%s)
    left=$((30 - (now - start)))
    if [ "$left" -le 0 ]; then break; fi
    max=10
    if [ "$left" -lt 10 ]; then max=$left; fi
    res=$(CALL_MAX_TIME=$max call GET "$gw/search/?q=$search_word" "$tok_c" "" 2>/dev/null) || res=""
    last=${res##*$'\n'}
    code=${last%%|*}
    if [ "$code" = 200 ]; then
      body=${res%$'\n'*}
      if printf '%s' "$body" | jq -e --arg t "$title" '.items[] | select(.title == $t)' >/dev/null; then
        return 0
      fi
      last_status="200 without the title"
    else
      last_status="${code:-no answer}"
    fi
    now=$(date +%s)
    if [ $((now - start)) -ge 30 ]; then break; fi
    sleep 1
  done
  echo "seed: Search did not index $title in 30 s" >&2
  echo "  last answer: $last_status" >&2
  exit 1
}

# The gateway must answer before anything is written.
health=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$gw/auth/health" || true)
if [ "$health" != 200 ]; then
  echo "seed: the gateway is not answering: run just services-up" >&2
  exit 1
fi

pw=${SEED_PASSWORD:-seed-lab-password-1}
if [ "${#pw}" -lt 8 ] || [ "${#pw}" -gt 128 ]; then
  echo "seed: SEED_PASSWORD must be 8 to 128 characters" >&2
  exit 1
fi

# The bodies are built by jq from the password on stdin, so the password never reaches a command line.
login_body() { printf '%s' "$pw" | jq -Rsc --arg e "$1" '{email: $e, password: .}'; }

# The two accounts are created (or their password updated) by the auth container, not by an API call: there is no registration.
printf '%s' "$pw" | just _svc-compose --profile core --profile events --profile obs --profile aws --profile services exec -T auth python -m auth.provision \
  || { echo "seed: auth.provision failed: the auth container must run the image with auth.provision (run just services-build && just services-up)" >&2; exit 1; }

res=$(call POST "$gw/auth/login" "" "$(login_body "$recruiter_email")")
check "login $recruiter_email" "$res" 200
tok_r=$(printf '%s' "$body" | jq -r '.access_token // empty')
[ -n "$tok_r" ] || { echo "seed: login of $recruiter_email returned no access_token" >&2; exit 1; }
echo "login $recruiter_email -> 200"
res=$(call POST "$gw/auth/login" "" "$(login_body "$candidate_email")")
check "login $candidate_email" "$res" 200
tok_c=$(printf '%s' "$body" | jq -r '.access_token // empty')
[ -n "$tok_c" ] || { echo "seed: login of $candidate_email returned no access_token" >&2; exit 1; }
echo "login $candidate_email -> 200"

sub=$(jwt_claim "$tok_r" sub)
[ -n "$sub" ] || { echo "seed: the recruiter token has no sub claim" >&2; exit 1; }

ensure_profile "$tok_r" "$recruiter_email" "Seed Recruiter"
ensure_profile "$tok_c" "$candidate_email" "Seed Candidate"

# All open jobs, following next_cursor.
list_open_jobs "$tok_r"

created=0
existing=0
while IFS= read -r job; do
  title=$(printf '%s' "$job" | jq -r '.title')
  if printf '%s' "$items" | jq -e --arg s "$sub" --arg t "$title" \
    'select(.status == "open" and .owner_id == $s and .title == $t)' >/dev/null; then
    existing=$((existing + 1))
  else
    res=$(call POST "$gw/jobs/" "$tok_r" "$job")
    check "create job $title" "$res" 201
    created=$((created + 1))
    echo "create job $title -> 201"
  fi
done < <(jq -c '.[]' "$jobs_file")

# Search indexes the new jobs asynchronously: wait up to 30 s with the candidate's token.
last_title=$(jq -r '.[-1].title' "$jobs_file")
wait_search "$last_title"

echo "seed: OK $created created, $existing already there"
