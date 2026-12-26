#!/usr/bin/env bash
# Checks run before image builds and integration tests: `just preflight build|test`. It changes nothing.
# FAIL (exit 1): Docker does not answer, or its disk or memory is too low. A full Docker disk stops the lab's Kafka.
# WARN (exit 0): busy CPU or a lab container in trouble; the run is slower or may time out, but it breaks nothing.
# Override a limit with PREFLIGHT_MIN_DISK_MB or PREFLIGHT_MIN_MEM_MB (0 turns that check off).
set -uo pipefail
cd "$(dirname "$0")/.."
. ./scripts/env.sh

case "${1:-}" in
  build) min_disk=${PREFLIGHT_MIN_DISK_MB:-10240} min_mem=${PREFLIGHT_MIN_MEM_MB:-1024} ;; # intermediate stages take 1 to 2 GB per service
  test) min_disk=${PREFLIGHT_MIN_DISK_MB:-3072} min_mem=${PREFLIGHT_MIN_MEM_MB:-1024} ;; # six suites at once used about 700 MB
  *) echo "usage: preflight.sh build|test" >&2; exit 2 ;;
esac
case "$min_disk$min_mem" in *[!0-9]*) echo "preflight: the limits must be whole numbers of MB" >&2; exit 2 ;; esac

rc=0
ok() { echo "OK   $1"; }
warn() { echo "WARN $1"; }
fail() { echo "FAIL $1"; rc=1; }

docker info >/dev/null 2>&1 || { fail "docker: does not answer (is Colima running?)"; exit 1; }

# Read from a container: the disk and memory that matter are those of the Docker VM, not of the Mac.
image=$(sed -n 's/^ *image: *\(postgres:[^ ]*\).*/\1/p' compose.yaml | head -n1)
if docker image inspect "$image" >/dev/null 2>&1; then
  out=$(docker run --rm --pull=never --network none --entrypoint sh "$image" -c \
    'df -Pk / | awk "NR==2{print int(\$4/1024)}"; awk "/^MemAvailable/{print int(\$2/1024)}" /proc/meminfo' 2>&1)
  disk=$(printf '%s\n' "$out" | sed -n 1p) mem=$(printf '%s\n' "$out" | sed -n 2p)
  case "${disk:-x}${mem:-x}" in
    *[!0-9]*) fail "disk and memory: could not be read: $(printf '%s' "$out" | head -n1)" ;;
    *)
      if [ "$disk" -ge "$min_disk" ]; then ok "disk: $disk MB free (needs $min_disk)"
      else fail "disk: $disk MB free, needs $min_disk. Look at docker system df and remove images you do not need"; fi
      if [ "$mem" -ge "$min_mem" ]; then ok "memory: $mem MB available (needs $min_mem)"
      else fail "memory: $mem MB available, needs $min_mem. Stop something first (just services-down)"; fi ;;
  esac
else
  warn "disk and memory: not checked, $image is not here yet (just up pulls it)"
fi

cores=$(getconf _NPROCESSORS_ONLN)
load=$(uptime | sed 's/.*load average[s]*: *//; s/[, ].*//')
if awk -v l="$load" -v c="$cores" 'BEGIN{exit !(l+0 > c+0)}'; then warn "cpu: load $load on $cores cores; close heavy applications, tests may time out"
else ok "cpu: load $load on $cores cores"; fi

bad=$( { docker ps --filter label=com.docker.compose.project=training --filter health=unhealthy --format '{{.Names}}'
         docker ps --filter label=com.docker.compose.project=training --filter status=restarting --format '{{.Names}}'; } | sort -u | tr '\n' ' ')
if [ -n "$bad" ]; then warn "lab: in trouble: $bad"; else ok "lab: no unhealthy or restarting container"; fi

exit $rc
