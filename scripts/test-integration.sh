#!/usr/bin/env bash
# Runs the integration suites two at a time, so that they do not take all the CPU of the lab: `just test-integration [svc...]`.
# Every suite runs even after a failure. Each one logs to its own file; the end of a failed log is printed.
set -uo pipefail
cd "$(dirname "$0")/.."

all="users notifications applications auth jobs search" # longest first: shorter total time
[ $# -gt 0 ] || set -- $all
for s in "$@"; do
  case " $all " in *" $s "*) ;; *) echo "test-integration: unknown service $s (use: $all)" >&2; exit 2 ;; esac
done
bash scripts/preflight.sh test || exit 1

logs=$(mktemp -d "${TMPDIR:-/tmp}/test-integration.XXXXXX")
export logs
echo "logs: $logs"
printf '%s\n' "$@" | xargs -n1 -P2 bash -c '
  start=$SECONDS
  if just "$1-test-integration" >"$logs/$1.log" 2>&1; then echo "OK   $1 $((SECONDS - start))s"
  else echo "FAIL $1 $((SECONDS - start))s"; touch "$logs/$1.failed"; fi' _

rc=0
for s in "$@"; do
  [ -e "$logs/$s.failed" ] || continue
  rc=1
  echo "--- $s: last lines of $logs/$s.log"
  tail -n 25 "$logs/$s.log"
done
exit $rc
