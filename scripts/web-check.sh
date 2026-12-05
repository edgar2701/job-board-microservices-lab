#!/usr/bin/env bash
# Checks of the web app served by the gateway, run by `just web-check` after `just web-build` and `just web-up`.
# Prints `OK <check>` for each passed check; on the first failure prints `FAIL <check>` and the reason on stderr, exit 1.
# Checks 1 to 5 do not depend on the seed. Later tasks append checks after check 5 with the same ok/fail helpers.
set -euo pipefail
cd "$(dirname "$0")/.."

gw=http://127.0.0.1:8088
CSP="default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

ok() {
  echo "OK $1"
}

fail() {
  local name=$1
  shift
  echo "FAIL $name"
  [ $# -eq 0 ] || printf '  %s\n' "$@" >&2
  exit 1
}

# hval NAME: the value of header NAME (case-insensitive) in $hdrs, empty when absent.
hval() {
  printf '%s\n' "$hdrs" | awk -v n="$1" 'index(tolower($0), tolower(n)":")==1 {sub(/^[^:]*:[ \t]*/, ""); print; exit}'
}

# ---- 1. the index answers 200 text/html
resp=$(curl -sS -i --max-time 10 "$gw/" || true)
# normalized copies of the index for check 3: html0 has the lines joined (CR removed) and keeps the case of URLs;
# html1 is its lowercase copy, used only to decide (URLs are always read from html0).
html0=$(printf '%s\n' "$resp" | tr -d '\r' | tr '\n' ' ')
html1=$(printf '%s\n' "$html0" | tr '[:upper:]' '[:lower:]')
# the header block of the response (CR removed, up to the first empty line)
hdrs=$(printf '%s\n' "$resp" | tr -d '\r' | awk 'length($0)==0 {exit} {print}')
st=$(printf '%s\n' "$hdrs" | awk 'NR==1 {print $2}')
ct=$(hval content-type)
[ "$st" = 200 ] || fail index "GET $gw/ answered '${st:-no answer}' (expected 200); is nginx up with the web mount? (just web-build && just web-up)"
case "$ct" in
  text/html*) ;;
  *) fail index "GET $gw/ content-type is '$ct' (expected text/html)" ;;
esac
ok index

# ---- 2. headers of the index: the exact CSP policy, nosniff, no-referrer; the root div is in the body
[ "$(hval content-security-policy)" = "$CSP" ] || fail headers "Content-Security-Policy is '$(hval content-security-policy)' (expected the D3 policy)"
[ "$(hval x-content-type-options)" = nosniff ] || fail headers "X-Content-Type-Options is '$(hval x-content-type-options)' (expected nosniff)"
[ "$(hval referrer-policy)" = no-referrer ] || fail headers "Referrer-Policy is '$(hval referrer-policy)' (expected no-referrer)"
case "$resp" in
  *'<div id="root">'*) ;;
  *) fail headers 'the index body has no <div id="root">' ;;
esac
ok headers

# inline_scripts: reads HTML on stdin and prints each <script> that has no src= attribute, or has src= and a
# non-whitespace body (also when the tag or the body spans several lines). The HTML is joined into one line first.
inline_scripts() {
  local line open body
  tr '\n' ' ' | tr '[:upper:]' '[:lower:]' | awk '{gsub(/<script/, "\n<script"); print}' | grep '^<script' | while IFS= read -r line; do
    open=$(printf '%s' "$line" | sed 's/>.*$/>/')
    if ! printf '%s' "$open" | grep -q '[[:space:]]src='; then
      echo "$open"
      continue
    fi
    body=$(printf '%s' "$line" | sed -e 's/^<script[^>]*>//' -e 's/<\/script>.*$//')
    if printf '%s' "$body" | grep -q '[^[:space:]]'; then
      echo "$line"
    fi
  done
}
inline=$(printf '%s\n' "$html1" | inline_scripts || true)
[ -z "$inline" ] || fail assets "the index has an inline <script> or a <script src> with a body (CSP script-src 'self' blocks it): $inline"
if printf '%s\n' "$html1" | grep -q '[[:space:]]style='; then
  fail assets 'the index has a style= attribute (CSP style-src blocks it)'
fi
# URLs come from html0 (case kept): src= of each <script> tag, href= of each <link> tag whose rel is stylesheet
js=$(printf '%s\n' "$html0" | grep -io '<script[^>]*>' | sed -nE "s/.*[[:space:]]src=[\"']([^\"']*)[\"'].*/\1/Ip" || true)
css=$(printf '%s\n' "$html0" | grep -io '<link[^>]*>' | while IFS= read -r tag; do
  lt=$(printf '%s\n' "$tag" | tr '[:upper:]' '[:lower:]')
  [[ $lt == *[[:space:]]rel=*stylesheet* ]] || continue
  printf '%s\n' "$tag" | sed -nE "s/.*[[:space:]]href=[\"']([^\"']*)[\"'].*/\1/Ip"
done || true)
[ -n "$js" ] || fail assets 'the index has no <script src=...>'
[ -n "$css" ] || fail assets 'the index has no <link rel="stylesheet">'
# asset PATH: sets st and ct from one request (the body is discarded, so no temp file is needed)
asset() {
  local out
  out=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code} %{content_type}' "$gw$1" || true)
  st=${out%% *}
  ct=${out#* }
}
for u in $js; do
  asset "$u"
  [ "$st" = 200 ] || fail assets "$u answered '${st:-no answer}' (expected 200)"
  case "$ct" in
    application/javascript*|text/javascript*) ;;
    *) fail assets "$u content-type is '$ct' (expected a JavaScript type)" ;;
  esac
done
for u in $css; do
  asset "$u"
  [ "$st" = 200 ] || fail assets "$u answered '${st:-no answer}' (expected 200)"
  case "$ct" in
    text/css*) ;;
    *) fail assets "$u content-type is '$ct' (expected text/css)" ;;
  esac
done
ok assets

# ---- 4. unknown paths are 404; the prefixes of the other services still win over /
code() {
  curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$1" || true
}
[ "$(code "$gw/nope.js")" = 404 ] || fail prefixes "GET $gw/nope.js is not 404"
[ "$(code "$gw/metrics")" = 404 ] || fail prefixes "GET $gw/metrics is not 404 (metrics stay private)"
[ "$(code "$gw/auth/health")" = 200 ] || fail prefixes "GET $gw/auth/health is not 200: location / is shadowing a prefix"
ok prefixes

# ---- 5. path abuse: never 5xx, never file content
for p in '/../etc/passwd' '//etc/passwd' '/assets/' '/%00' '/%2e%2e/%2e%2e/etc/passwd' '/index.html/x'; do
  out=$(curl -sS --path-as-is --max-time 10 -w '\n%{http_code}' "$gw$p" || true)
  st=${out##*$'\n'}
  body=${out%$'\n'*}
  case "$st" in
    400|401|402|403|404) ;;
    *) fail path-abuse "GET $p answered '${st:-no answer}' (expected 400 to 404)" ;;
  esac
  case "$body" in
    *root:*) fail path-abuse "GET $p returned file content (a root: line)" ;;
  esac
done
ok path-abuse

# ---- 6 to 9: the seed. Read-only: this script never creates accounts or jobs and never runs
# seed.sh; a missing seed is a FAIL that says to run just seed.
seed_file="$PWD/scripts/seed-jobs.json"
seed_cand=seed-candidate@example.com
seed_pw=${SEED_PASSWORD:-seed-lab-password-1}
[ -f "$seed_file" ] || fail seed-candidate 'scripts/seed-jobs.json is missing'

# api_get PATH [curl -G --data-urlencode ARGS...]: GET through the gateway with the token in $tok; sets st and body.
# The token reaches curl through -K <(...), never argv.
api_get() {
  local path=$1 out
  shift
  out=$(curl -sS --max-time 10 -G -K <(printf 'header = "Authorization: Bearer %s"\n' "$tok") "$@" -w '\n%{http_code}' "$gw$path" || true)
  st=${out##*$'\n'}
  body=${out%$'\n'*}
}

# ---- 6. login as the seed candidate (the password goes to jq on stdin, the body to curl on stdin); the first page
# of Jobs has 5 items and a next_cursor
login_out=$(printf '%s' "$seed_pw" | jq -Rs --arg e "$seed_cand" '{email: $e, password: .}' \
  | curl -sS --max-time 10 -X POST -H 'Content-Type: application/json' --data-binary @- -w '\n%{http_code}' "$gw/auth/login" || true)
lst=${login_out##*$'\n'}
lbody=${login_out%$'\n'*}
[ "$lst" = 200 ] || fail seed-candidate "login as $seed_cand answered '${lst:-no answer}' (expected 200); a 401 means the seed accounts are missing: run just seed"
tok=$(jq -r '.access_token // empty' <<<"$lbody" || true)
[ -n "$tok" ] || fail seed-candidate 'the login answer has no access_token'
api_get /jobs/ --data-urlencode limit=5
[ "$st" = 200 ] || fail seed-candidate "GET $gw/jobs/?limit=5 answered '${st:-no answer}' (expected 200)"
jq -e '(.items | length) == 5 and (.next_cursor | type) == "string"' <<<"$body" >/dev/null 2>&1 \
  || fail seed-candidate 'GET /jobs/?limit=5 is not 5 items with a next_cursor (run just seed if the seed is missing)'
ok seed-candidate

# ---- 7. following next_cursor (limit 100) lists every seed title exactly once
titles=""
cursor=""
pages=0
while :; do
  pages=$((pages + 1))
  [ "$pages" -le 100 ] || fail seed-titles 'more than 100 pages of 100 jobs: the cursor loop does not end'
  if [ -n "$cursor" ]; then
    api_get /jobs/ --data-urlencode limit=100 --data-urlencode "cursor=$cursor"
  else
    api_get /jobs/ --data-urlencode limit=100
  fi
  [ "$st" = 200 ] || fail seed-titles "GET $gw/jobs/ (limit 100) answered '${st:-no answer}' (expected 200)"
  page_titles=$(jq -r '.items[].title' <<<"$body") || fail seed-titles 'a page of Jobs is not JSON'
  titles+="$page_titles"$'\n'
  cursor=$(jq -r '.next_cursor // empty' <<<"$body") || fail seed-titles 'a page of Jobs is not JSON'
  [ -n "$cursor" ] || break
done
seed_titles=$(jq -r '.[].title' "$seed_file") || fail seed-titles 'scripts/seed-jobs.json is not JSON'
while IFS= read -r t; do
  c=$(printf '%s' "$titles" | grep -cxF -- "$t" || true)
  [ "$c" = 1 ] || fail seed-titles "the seed title '$t' is listed $c times in Jobs (expected exactly once)"
done <<<"$seed_titles"
ok seed-titles

# ---- 8. Search finds seed titles by their distinctive words (Rust, Lakehouse); each comes back byte-identical
rust_title=$(jq -r '[.[] | select(.title | contains("Rust")) | .title] | .[0] // empty' "$seed_file")
[ -n "$rust_title" ] || fail search 'scripts/seed-jobs.json has no title with the word Rust'
api_get /search/ --data-urlencode q=Rust --data-urlencode limit=10
[ "$st" = 200 ] || fail search "GET $gw/search/?q=Rust answered '${st:-no answer}' (expected 200)"
jq -e --arg t "$rust_title" '.items | any(.title == $t)' <<<"$body" >/dev/null 2>&1 \
  || fail search "GET $gw/search/?q=Rust does not return '$rust_title' (run just seed; Search may need a few seconds)"
lake_title=$(jq -r '[.[] | select(.title | contains("Lakehouse")) | .title] | .[0] // empty' "$seed_file")
[ -n "$lake_title" ] || fail search 'scripts/seed-jobs.json has no title with the word Lakehouse'
api_get /search/ --data-urlencode q=Lakehouse --data-urlencode limit=10
[ "$st" = 200 ] || fail search "GET $gw/search/?q=Lakehouse answered '${st:-no answer}' (expected 200)"
jq -e --arg t "$lake_title" '.items | any(.title == $t)' <<<"$body" >/dev/null 2>&1 \
  || fail search "GET /search/?q=Lakehouse does not return '$lake_title' byte-identical (run just seed; Search may need a few seconds)"
ok search

# ---- 9. the seed e-mails do not match the RE of scripts/demo-clean.sh (read from the script, line 18); the dry-run
# keeps the same demo-user count from one run to the next
re=$(sed -n "s/^RE='\(.*\)'\$/\1/p" scripts/demo-clean.sh)
[ -n "$re" ] || fail demo-clean 'scripts/demo-clean.sh has no RE=... line'
grep -qE -- "$re" <<<"demo-recruiter-0123456789ab@example.com" \
  || fail demo-clean 'the RE read from scripts/demo-clean.sh does not match a demo e-mail (positive control)'
for e in seed-recruiter@example.com "$seed_cand"; do
  if grep -qE -- "$re" <<<"$e"; then
    fail demo-clean "$e matches the RE of scripts/demo-clean.sh: just demo-clean would delete the seed account"
  fi
done
dry1=$(just demo-clean 2>&1) || fail demo-clean "just demo-clean (dry-run) failed: $(tail -n 3 <<<"$dry1")"
dc1=$(sed -nE 's/^plan +demo users ([0-9]+) .*/\1/p' <<<"$dry1")
dry2=$(just demo-clean 2>&1) || fail demo-clean "just demo-clean (dry-run, second run) failed: $(tail -n 3 <<<"$dry2")"
dc2=$(sed -nE 's/^plan +demo users ([0-9]+) .*/\1/p' <<<"$dry2")
[ -n "$dc1" ] || fail demo-clean 'the dry-run printed no plan line with a demo users count'
[ "$dc1" = "$dc2" ] || fail demo-clean "the demo users count changed between two dry-runs ($dc1, then $dc2)"
ok demo-clean

# ---- 10. lint and build of web/ exit 0; the source has no HTML sink: no dangerouslySetInnerHTML, innerHTML or eval(
# WEB_SRC defaults to web/src; the red run points it at a scratch copy with a planted innerHTML.
WEB_SRC=${WEB_SRC:-web/src}
lint_out=$(cd web && npm run lint 2>&1) || fail lint 'npm run lint in web/ failed' "$(tail -n 20 <<<"$lint_out")"
build_out=$(cd web && npm run build 2>&1) || fail lint 'npm run build in web/ failed' "$(tail -n 20 <<<"$build_out")"
ban_out=$(grep -rn "dangerouslySetInnerHTML\|innerHTML\|eval(" "$WEB_SRC" 2>&1) && ban_rc=0 || ban_rc=$?
case "$ban_rc" in
  1) ;;
  0) fail lint "the source under $WEB_SRC has an HTML sink (the lint rules ban them)" "$ban_out" ;;
  *) fail lint "grep over $WEB_SRC failed with exit $ban_rc" "$ban_out" ;;
esac
ok lint
