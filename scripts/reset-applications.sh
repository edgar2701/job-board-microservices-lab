#!/usr/bin/env bash
# Clears the candidates' applications of the lab so the same candidate can apply again.
# Keeps the jobs (offers), the seed accounts and the Users profiles. Dry run by default.
#
#   bash scripts/reset-applications.sh          # shows what would be deleted, changes nothing
#   bash scripts/reset-applications.sh apply    # asks you to type RESET, then deletes
#
# Destructive for the applications database only. It never touches volumes, containers or other databases.
set -euo pipefail

cd "$(dirname "$0")/.."

mode="${1:-dry-run}"

count() { just sql applications "$1" 2>/dev/null | awk 'NR==3{print $1}'; }

applications=$(count "SELECT count(*) FROM applications")
outbox=$(count "SELECT count(*) FROM outbox")
jobs=$(just sql jobs "SELECT count(*) FROM jobs" 2>/dev/null | awk 'NR==3{print $1}')

echo "applications rows:      ${applications:-?}"
echo "applications outbox:    ${outbox:-?}"
echo "jobs kept:              ${jobs:-?}"

if [ "$mode" != "apply" ]; then
  echo
  echo "Dry run. Nothing was deleted. Run with 'apply' to delete the applications and their outbox rows."
  exit 0
fi

echo
read -r -p "Type RESET to delete the applications (jobs and accounts are kept): " answer
if [ "$answer" != "RESET" ]; then
  echo "Not confirmed. Nothing was deleted."
  exit 1
fi

just sql applications "DELETE FROM applications; DELETE FROM outbox;"

echo "Deleted. Remaining applications: $(count 'SELECT count(*) FROM applications')"
echo
echo "The Notifications inbox lives in the AWS emulator, which keeps nothing across restarts."
echo "To clear it too, restart the emulator and the services: just services-down, just aws-up, just services-up."
