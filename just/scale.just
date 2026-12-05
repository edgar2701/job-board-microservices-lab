# Simulated scaling: a second Notifications instance behind nginx. Container mode only.
# Only the recipes here load compose.scale.yaml; the services-* recipes and `down` reach it only through _scale-stop, to remove notifications-b.

# Compose invocation for the scaled stack; extra arguments are passed to docker compose unchanged
[private]
_scale-compose *args:
    #!/usr/bin/env bash
    set -euo pipefail
    [ -f .state/containers.env ] || { echo "scale: .state/containers.env is missing: run just services-env"; exit 1; }
    exec docker compose -f compose.yaml -f compose.services.yaml -f compose.scale.yaml --env-file .env --env-file .state/containers.env "$@"

# Removes notifications-b. Run first by services-up, services-down and down: after an emulator restart the
# second instance keeps a stale network namespace and never becomes healthy. Tolerates a missing container.
[private]
_scale-stop:
    #!/usr/bin/env bash
    set -euo pipefail
    [ -f .state/containers.env ] || exit 0
    just _scale-compose {{svc_profiles}} rm -sf notifications-b

# Starts notifications-b, then recreates nginx so its B upstream points at it. Needs the container stack up.
scale-up:
    #!/usr/bin/env bash
    set -euo pipefail
    [ "$(docker inspect training-notifications-1 2>/dev/null | jq -r '.[0].State.Running' || true)" = true ] \
      || { echo "scale-up: notifications is not running: run just services-up first"; exit 1; }
    just _scale-compose {{svc_profiles}} up -d --wait notifications-b
    just _scale-compose {{svc_profiles}} --profile gateway up -d --wait --force-recreate --no-deps nginx

# Removes notifications-b, then recreates nginx without the scale file: the B upstream falls back to the first one.
scale-down:
    #!/usr/bin/env bash
    set -euo pipefail
    just _scale-stop
    just _svc-compose {{svc_profiles}} --profile gateway up -d --wait --force-recreate --no-deps nginx

# The checks of scripts/scale-check.sh
scale-check:
    bash scripts/scale-check.sh
