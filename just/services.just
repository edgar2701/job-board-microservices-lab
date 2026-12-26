# Container mode for the services. Hybrid recipes never load compose.services.yaml.
# Every services-* recipe goes through _svc-compose, the one place that names the two compose files and the env files.
# All recipes pass the full profile set: compose validates depends_on against the active profiles.

svc_profiles := "--profile core --profile events --profile obs --profile aws --profile services"

# Compose invocation for the container stack; extra arguments are passed to docker compose unchanged
[private]
_svc-compose *args:
    #!/usr/bin/env bash
    set -euo pipefail
    [ -f .state/containers.env ] || { echo "services: .state/containers.env is missing: run just services-env"; exit 1; }
    exec docker compose -f compose.yaml -f compose.services.yaml --env-file .env --env-file .state/containers.env "$@"

# Names of the services of the services profile (read from the merged config)
[private]
_svc-names:
    #!/usr/bin/env bash
    set -euo pipefail
    just _svc-compose {{svc_profiles}} config --format json | jq -r '.services | to_entries[] | select((.value.profiles // []) | index("services")) | .key'

# Writes .state/containers.env from .env.host: container hosts, *_UPSTREAM for nginx, no superuser URL. Never prints values.
services-env:
    #!/usr/bin/env bash
    set -euo pipefail
    umask 077
    [ -f .env.host ] || { echo "services-env: .env.host is missing: run just init"; exit 1; }
    for svc in auth users jobs applications search; do
      SVC="$(printf '%s' "$svc" | tr '[:lower:]' '[:upper:]')"
      grep -qE "^${SVC}_DATABASE_URL=." .env.host || { echo "services-env: ${SVC}_DATABASE_URL is not set in .env.host: run just db-role $svc"; exit 1; }
    done
    [ -f .state/jwt/public.pem ] && [ -f .state/jwt/private.pem ] || { echo "services-env: .state/jwt keys are missing: run just jwt-dev-keys"; exit 1; }
    tmp=.state/containers.env.tmp
    # Drops the superuser DATABASE_URL line; keeps the per-service role URLs and every other host setting, rewritten for the container network.
    grep -vE '^DATABASE_URL=' .env.host \
      | sed -E \
        -e 's#127\.0\.0\.1:5432#postgres:5432#' \
        -e 's#127\.0\.0\.1:6379#valkey:6379#' \
        -e 's#127\.0\.0\.1:9092#kafka:19092#' \
        -e 's#127\.0\.0\.1:4318#jaeger:4318#' \
        -e 's#^AWS_CA_BUNDLE=.*#AWS_CA_BUNDLE=/certs/ca.pem#' > "$tmp"
    printf '%s\n' \
      'AUTH_UPSTREAM=auth:8081' \
      'USERS_UPSTREAM=users:8082' \
      'JOBS_UPSTREAM=jobs:8083' \
      'APPLICATIONS_UPSTREAM=applications:8084' \
      'SEARCH_UPSTREAM=search:8085' \
      'NOTIFICATIONS_UPSTREAM=aws-emulator:8086' >> "$tmp"
    mv "$tmp" .state/containers.env
    echo "wrote .state/containers.env"

# Builds the images of the services profile (no argument: all of them). Classic builder only (no buildx).
services-build *svcs: (preflight "build")
    #!/usr/bin/env bash
    set -euo pipefail
    if [ "$#" -eq 0 ]; then
      names="$(just _svc-names)"
      [ -n "$names" ] || { echo "services-build: could not read the service names from the compose config"; exit 1; }
      set -- $names
    fi
    just _svc-compose {{svc_profiles}} build "$@"

# Starts the container stack: emulator first, then aws-ca, then everything else; Notifications is recreated, then nginx.
services-up:
    #!/usr/bin/env bash
    set -euo pipefail
    just _scale-stop
    [ -f .state/aws-emulator/ca.pem ] || { echo "services-up: .state/aws-emulator/ca.pem is missing: run just aws-up"; exit 1; }
    just _svc-compose {{svc_profiles}} up -d --wait aws-emulator
    just aws-ca
    # Notifications is left out of the generic up: when it is alive with a stale CA it never turns healthy, and
    # `up --wait` would block on it and abort before the forced recreate.
    names="$(just _svc-names)"
    [ -n "$names" ] || { echo "services-up: could not read the service names from the compose config"; exit 1; }
    others="$(printf '%s\n' "$names" | grep -vx notifications || true)"
    just _svc-compose {{svc_profiles}} up -d --wait aws-emulator $others
    if printf '%s\n' "$names" | grep -qx notifications; then
      just _svc-compose {{svc_profiles}} up -d --wait --force-recreate --no-deps notifications
    fi
    # nginx by name only (gateway-stub carries the alias `jobs` and would round-robin with the real Jobs). Forced so its
    # *_UPSTREAM environment from containers.env always takes effect.
    just _svc-compose {{svc_profiles}} --profile gateway up -d --wait --force-recreate --no-deps nginx

# Stops and removes the containers of the services profile and nginx (infra and the emulator keep running).
# `just down` does not stop these containers (it never loads compose.services.yaml), and the emulator keeps the
# 127.0.0.1:8086 mapping it got from compose.services.yaml (run `just aws-up` before a hybrid notifications-run).
services-down:
    #!/usr/bin/env bash
    set -euo pipefail
    just _scale-stop
    names="$(just _svc-names)"
    just _svc-compose {{svc_profiles}} --profile gateway rm -sf $names nginx

# Status and memory of the container stack (health from compose ps, usage from docker stats)
services-ps:
    #!/usr/bin/env bash
    set -euo pipefail
    just _svc-compose {{svc_profiles}} --profile gateway ps
    ids="$(just _svc-compose {{svc_profiles}} --profile gateway ps -q)"
    [ -n "$ids" ] || exit 0
    docker stats --no-stream $ids
