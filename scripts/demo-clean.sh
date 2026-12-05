#!/usr/bin/env bash
# Removes the rows the demo recipes create (just demo, auth-demo, jobs-demo, applications-demo, search-demo).
# Usage: scripts/demo-clean.sh [dry-run|apply]. Dry-run is the default and deletes nothing.
# A demo row is one whose credentials e-mail matches RE (demo e-mails are <prefix>-<12 hex>@example.com, from
# openssl rand -hex 6). Every other row is reached through the user ids of those credentials, except the Search
# rows, which are also matched by the zq<12 hex> title marker or by the exact company 'Demo Company' (jobs of earlier
# demos whose Jobs rows are gone have no owner left to follow). Each statement is built once and used in both modes,
# so a dry-run counts exactly the rows apply would delete.
# Passwords never reach argv: psql runs as the container superuser over the local socket and SQL goes on stdin;
# the emulator is reached with the AWS_* values of .env.host (no secrets in the command line either).
set -euo pipefail
cd "$(dirname "$0")/.."

mode="${1:-dry-run}"
case "$mode" in dry-run|apply) ;; *) echo "demo-clean: argument must be dry-run or apply"; exit 1 ;; esac
if [ "$mode" = apply ]; then verb=deleted; else verb="would delete"; fi

RE='^(demo|recruiter|candidate|demo-recruiter|demo-candidate)-[0-9a-f]{12}@example\.com$'
UUID_RE='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
# search-demo titles carry a marker word zq<12 hex> (openssl rand -hex 6); Search rows of those titles are demo rows too
ZQ_RE='zq[0-9a-f]{12}'
: "${POSTGRES_USER:?demo-clean: POSTGRES_USER is not set: run it through just demo-clean}"

# psql_db DATABASE: reads SQL on stdin
psql_db() { docker compose exec -T postgres psql -U "$POSTGRES_USER" -d "$1" -X -q -A -t -v ON_ERROR_STOP=1; }

# ids DATABASE SQL: prints the uuids a read-only query returns; anything else stops the script
ids() {
  local v
  psql_db "$1" <<<"$2" | while IFS= read -r v; do
    [ -n "$v" ] || continue
    [[ $v =~ $UUID_RE ]] || { echo "demo-clean: $1 returned a value that is not a uuid" >&2; exit 1; }
    echo "$v"
  done
}

# arr: newline-separated uuids on stdin -> SQL uuid[] literal
arr() { printf "'{%s}'::uuid[]" "$(paste -sd, -)"; }

# step LABEL TABLE WHERE: one statement; counts the rows in dry-run, deletes them in apply (same WHERE)
step() {
  if [ "$mode" = apply ]; then
    printf "WITH d AS (DELETE FROM %s WHERE %s RETURNING 1) SELECT '%s|' || count(*) FROM d;\n" "$2" "$3" "$1"
  else
    printf "SELECT '%s|' || count(*) FROM %s WHERE %s;\n" "$1" "$2" "$3"
  fi
}

# run_db DATABASE SQL: apply runs the statements in one transaction; prints one line per statement
run_db() {
  local sql=$2
  if [ "$mode" = apply ]; then sql="BEGIN;"$'\n'"$sql"$'\n'"COMMIT;"; fi
  psql_db "$1" <<<"$sql" | while IFS='|' read -r label n; do
    printf '%-24s %-14s %s\n' "$label" "$verb" "$n"
  done
}

echo "demo-clean: mode $mode (regex $RE)"

# Plan (read-only, the same in both modes)
U=$(ids auth "SELECT user_id FROM credentials WHERE email ~ '$RE' ORDER BY 1")
ua=$(arr <<<"$U")
# Jobs of the demo recruiters: from the jobs DB, and from the Applications replica (known_jobs keeps owner_id)
# Two plain assignments so a failing query stops the script (errexit does not see a failure inside a $(... | ...) group)
J1=$(ids jobs "SELECT id FROM jobs WHERE owner_id = ANY($ua) ORDER BY 1")
J2=$(ids applications "SELECT job_id FROM known_jobs WHERE owner_id = ANY($ua) ORDER BY 1")
J=$(printf '%s\n%s\n' "$J1" "$J2" | sort -u | grep . || true)
ja=$(arr <<<"$J")
# Envelope ids of those jobs' outbox rows: processed_events keys on the envelope id of each jobs.events record
E=$(ids jobs "SELECT id FROM outbox WHERE aggregate_id = ANY($ja) ORDER BY 1")
ea=$(arr <<<"$E")
AP=$(ids applications "SELECT id FROM applications WHERE job_id = ANY($ja) OR candidate_id = ANY($ua) ORDER BY 1")
apa=$(arr <<<"$AP")
echo "plan      demo users $(grep -c . <<<"$U" || true) (from credentials), demo jobs $(grep -c . <<<"$J" || true), demo applications $(grep -c . <<<"$AP" || true)"

# Delete order: users, search, jobs, applications, DynamoDB, then credentials last (a rerun after a failure still finds the ids)
run_db users "$(step users.outbox outbox "aggregate_id = ANY($ua)")
$(step users.users users "id = ANY($ua)")"

# Search (database search): search_jobs by the job ids above or by the zq marker of search-demo titles;
# processed_events by the envelope ids: Search stores the outbox id of each jobs.events record, not the job id.
# Before the jobs step, because the outbox ids come from the jobs database and a rerun must still find them.
run_db search "$(step search.search_jobs search_jobs "id = ANY($ja) OR title ~ '$ZQ_RE' OR company = 'Demo Company'")
$(step search.processed_events processed_events "event_id = ANY($ea)")"

run_db jobs "$(step jobs.outbox outbox "aggregate_id = ANY($ja)")
$(step jobs.jobs jobs "owner_id = ANY($ua)")"

run_db applications "$(step applications.applications applications "job_id = ANY($ja) OR candidate_id = ANY($ua)")
$(step applications.outbox outbox "aggregate_id = ANY($apa)")
$(step applications.known_jobs known_jobs "job_id = ANY($ja)")
$(step applications.processed_events processed_events "event_id = ANY($ea)")"

# DynamoDB: the inbox items of the demo users (pk USER#<id>), through the emulator with its CA
# Same export loop as the notifications-test recipe: only the seven AWS variables, never the whole file
for name in AWS_ENDPOINT_URL AWS_REGION AWS_DEFAULT_REGION AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_CA_BUNDLE; do
  value="$(grep -E "^$name=" .env.host | tail -n1 | cut -d= -f2- || true)"
  if [ -n "$value" ]; then export "$name=$value"; fi
done
table="${NOTIFICATIONS_TABLE:-notifications_inbox}"
ddb_items() {
  aws dynamodb query --table-name "$table" --key-condition-expression 'pk = :pk' \
    --expression-attribute-values "$(jq -cn --arg pk "USER#$1" '{":pk":{"S":$pk}}')" --output json
}
ddb_n=0
while IFS= read -r u; do
  [ -n "$u" ] || continue
  items=$(ddb_items "$u")
  if [ "$mode" = apply ]; then
    keys=$(jq -c '.Items[] | {pk, sk}' <<<"$items")
    while IFS= read -r key; do
      [ -n "$key" ] || continue
      aws dynamodb delete-item --table-name "$table" --key "$key" >/dev/null
      ddb_n=$((ddb_n + 1))
    done <<<"$keys"
  else
    n=$(jq '.Items | length' <<<"$items")
    ddb_n=$((ddb_n + n))
  fi
done <<<"$U"
printf '%-24s %-14s %s\n' "notifications_inbox" "$verb" "$ddb_n"

# Credentials last
run_db auth "$(step credentials credentials "user_id = ANY($ua) AND email ~ '$RE'")"
