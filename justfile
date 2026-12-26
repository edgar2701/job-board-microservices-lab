set dotenv-load
set positional-arguments

import 'just/services.just'
import 'just/scale.just'
import 'just/web.just'

export COMPOSE_FILE := `ls compose.yaml services/*/compose.yaml 2>/dev/null | paste -sd: -`

kx := "docker compose exec -T -e KAFKA_HEAP_OPTS='-Xmx96m -Xms32m' kafka /opt/kafka/bin"

# Generate .env (random secrets) and .env.host (host-side URLs)
init:
    #!/usr/bin/env bash
    set -euo pipefail
    umask 077
    docker info >/dev/null 2>&1 || { echo "start colima"; exit 1; }
    if [ -f .env ]; then
      echo "regenerating .env.host from existing .env"
      # Grafana admin password: added once to an .env created before it existed; never printed.
      grep -q '^GRAFANA_ADMIN_PASSWORD=' .env || printf 'GRAFANA_ADMIN_PASSWORD=%s\n' "$(openssl rand -hex 16)" >> .env
    elif docker volume inspect training_pgdata >/dev/null 2>&1; then
      echo "old volumes hold old passwords: run just nuke"; exit 1
    else
      while IFS= read -r line; do
        case "$line" in
          *CHANGE_ME*) printf '%s=%s\n' "${line%%=*}" "$(openssl rand -hex 16)" ;;
          *) printf '%s\n' "$line" ;;
        esac
      done < .env.example > .env.tmp
      mv .env.tmp .env
      echo "generated .env"
    fi
    usr=$(grep '^POSTGRES_USER=' .env | cut -d= -f2-)
    pg=$(grep '^POSTGRES_PASSWORD=' .env | cut -d= -f2-)
    vk=$(grep '^VALKEY_PASSWORD=' .env | cut -d= -f2-)
    # per-service <NAME>_DATABASE_URL lines (written by just db-role) survive regeneration
    keep=$(grep -E '^[A-Z][A-Z0-9_]*_DATABASE_URL=' .env.host 2>/dev/null || true)
    printf '%s\n' \
      "DATABASE_URL=postgresql://${usr}:${pg}@127.0.0.1:5432/postgres" \
      "VALKEY_URL=redis://:${vk}@127.0.0.1:6379/0" \
      "KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:9092" \
      "OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:4318" \
      "OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf" \
      "AWS_ENDPOINT_URL=https://127.0.0.1:9297" \
      "AWS_REGION=us-east-1" \
      "AWS_DEFAULT_REGION=us-east-1" \
      "AWS_ACCESS_KEY_ID=test" \
      "AWS_SECRET_ACCESS_KEY=test" \
      "AWS_CA_BUNDLE=$PWD/.state/aws-emulator/ca.pem" > .env.host.tmp
    [ -z "$keep" ] || printf '%s\n' "$keep" >> .env.host.tmp
    mv .env.host.tmp .env.host

# Start all profiles from COMPOSE_PROFILES
up:
    #!/usr/bin/env bash
    set -euo pipefail
    [ -f .env ] && ! grep -q CHANGE_ME .env || { echo "run just init"; exit 1; }
    docker compose up -d --wait

# Same as up but without Grafana, to save memory (removes its container; `just up` brings it back)
up-light:
    #!/usr/bin/env bash
    set -euo pipefail
    [ -f .env ] && ! grep -q CHANGE_ME .env || { echo "run just init"; exit 1; }
    docker compose up -d --wait --scale grafana=0

# Stop everything (keeps volumes)
down:
    just _scale-stop
    POSTGRES_USER="${POSTGRES_USER:-x}" POSTGRES_PASSWORD="${POSTGRES_PASSWORD:-x}" VALKEY_PASSWORD="${VALKEY_PASSWORD:-x}" docker compose --profile '*' down

# Stop everything, delete volumes and generated env files
nuke:
    POSTGRES_USER="${POSTGRES_USER:-x}" POSTGRES_PASSWORD="${POSTGRES_PASSWORD:-x}" VALKEY_PASSWORD="${VALKEY_PASSWORD:-x}" docker compose --profile '*' down -v
    docker volume rm -f training_pgdata training_kafkadata
    rm -f .env .env.host

# Interactive psql
psql db='postgres':
    docker compose exec postgres psql -U "$POSTGRES_USER" -d "$1"

# Run one SQL statement against a database
sql db query:
    docker compose exec -T postgres psql -U "$POSTGRES_USER" -d "$1" -c "$2"

# valkey-cli inside the container (password from the host environment)
valkey *args:
    REDISCLI_AUTH="$VALKEY_PASSWORD" VALKEYCLI_AUTH="$VALKEY_PASSWORD" docker compose exec -T -e REDISCLI_AUTH -e VALKEYCLI_AUTH valkey valkey-cli "$@"

# Create a database if missing
db-create name:
    printf '%s\n' "SELECT format('CREATE DATABASE %I', :'dbname') WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'dbname')" '\gexec' | docker compose exec -T postgres psql -U "$POSTGRES_USER" -d postgres -v ON_ERROR_STOP=1 -v dbname="$1"

# Create or reset login role <name>_svc (owner of database <name>) and write <NAME>_DATABASE_URL to .env.host
db-role name:
    #!/usr/bin/env bash
    set -euo pipefail
    umask 077
    name="$1"
    [[ $name =~ ^[a-z][a-z0-9_]*$ ]] || { echo "name must match [a-z][a-z0-9_]*"; exit 1; }
    case "$name" in postgres|template0|template1) echo "reserved database name: $name"; exit 1;; esac
    role="${name}_svc"
    [ "${#role}" -le 63 ] || { echo "name too long (role would exceed 63 bytes)"; exit 1; }
    key="$(printf '%s' "$name" | tr '[:lower:]' '[:upper:]')_DATABASE_URL"
    just db-create "$name"
    pw="$(openssl rand -hex 16)"
    # SQL goes over stdin so the password never appears in the process list
    printf '%s\n' \
      "\\set role '$role'" \
      "\\set db '$name'" \
      "\\set pw '$pw'" \
      "SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'role', :'pw') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role') \\gexec" \
      "SELECT format('ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'role', :'pw') \\gexec" \
      "SELECT format('ALTER DATABASE %I OWNER TO %I', :'db', :'role') \\gexec" \
      | docker compose exec -T postgres psql -U "$POSTGRES_USER" -d postgres -v ON_ERROR_STOP=1 -q
    line="${key}=postgresql://${role}:${pw}@127.0.0.1:5432/${name}"
    { if [ -f .env.host ]; then grep -v "^${key}=" .env.host || true; fi; printf '%s\n' "$line"; } > .env.host.tmp
    mv .env.host.tmp .env.host
    echo "role ${role} ready; ${key} written to .env.host"

# Create Kafka topics listed in config/kafka/topics.txt
topics-init:
    #!/usr/bin/env bash
    set -euo pipefail
    while read -r t || [ -n "$t" ]; do
      [ -z "$t" ] || [[ $t == \#* ]] || {{kx}}/kafka-topics.sh --bootstrap-server kafka:19092 --create --if-not-exists --partitions 3 --topic "$t" </dev/null
    done < config/kafka/topics.txt

# Consumer group lag
lag group:
    {{kx}}/kafka-consumer-groups.sh --bootstrap-server kafka:19092 --describe --group "$1"

# Start the read-only Kafka UI (profile tools) and wait until it answers
ui:
    #!/usr/bin/env bash
    set -euo pipefail
    docker compose --profile tools up -d kafka-ui
    for i in $(seq 30); do curl -sf http://127.0.0.1:8090/actuator/health >/dev/null && { echo "kafka-ui: http://127.0.0.1:8090"; exit 0; }; sleep 2; done
    echo "kafka-ui did not become healthy"; exit 1

# Memory and PIDs per container; exit 1 on any OOM kill, WARN above 80% memory
stats:
    #!/usr/bin/env bash
    set -uo pipefail
    ids=$(docker compose --profile '*' ps -aq)
    [ -n "$ids" ] || { echo "no containers running"; exit 1; }
    out=$(docker stats --no-stream --format '{{ "{{" }}.Name{{ "}}" }} {{ "{{" }}.MemPerc{{ "}}" }} {{ "{{" }}.PIDs{{ "}}" }}' $ids)
    echo "$out"
    printf '%s\n' "$out" | while read -r n p _; do
      awk -v p="${p%\%}" 'BEGIN{exit !(p+0 > 80)}' && echo "WARN $n memory $p" || true
    done
    rc=0
    for id in $ids; do
      name=$(docker inspect -f '{{ "{{" }}.Name{{ "}}" }}' "$id")
      oom=$(docker inspect -f '{{ "{{" }}.State.OOMKilled{{ "}}" }}' "$id")
      echo "OOMKilled=$oom $name"
      [ "$oom" = true ] && rc=1
    done
    exit $rc

# Health check for each running service
health:
    #!/usr/bin/env bash
    set -uo pipefail
    fail=0
    svcs=$(docker compose config --services)
    [ -n "$svcs" ] || { echo "no services configured"; exit 1; }
    run() { s=$1; shift; if "$@" >/dev/null 2>&1; then echo "OK   $s"; else echo "FAIL $s"; fail=1; fi; }
    for s in $svcs; do
      case $s in
        postgres) run "$s" docker compose exec -T postgres pg_isready -h 127.0.0.1 ;;
        valkey) run "$s" sh -c 'REDISCLI_AUTH="$VALKEY_PASSWORD" docker compose exec -T -e REDISCLI_AUTH valkey valkey-cli ping | grep -q PONG' ;;
        kafka) run "$s" {{kx}}/kafka-topics.sh --bootstrap-server kafka:19092 --list ;;
        jaeger) run "$s" curl --retry 20 --retry-connrefused --retry-delay 2 -sf http://127.0.0.1:16686/ ;;
        aws-emulator) run "$s" curl --cacert .state/aws-emulator/ca.pem -sf https://127.0.0.1:9297/__admin/health ;;
        prometheus) run "$s" curl -sf http://127.0.0.1:9090/-/healthy ;;
        grafana)
          # No container at all means up-light; a stopped or broken one still fails.
          if ids=$(docker compose ps -aq grafana) && [ -z "$ids" ]; then echo "SKIP $s (not created: just up starts it)"
          else run "$s" curl -sf http://127.0.0.1:3000/api/health; fi ;;
        *) echo "SKIP $s" ;;
      esac
    done
    exit $fail

# Send 5 telemetrygen traces through the container OTLP path and confirm Jaeger lists the service
smoke-traces:
    #!/usr/bin/env bash
    set -euo pipefail
    svc="smoke-$(date +%s)"
    sent=0
    for i in $(seq 10); do docker compose run --rm telemetrygen traces --otlp-insecure --otlp-endpoint jaeger:4317 --traces 5 --service "$svc" && { sent=1; break; }; sleep 3; done
    [ "$sent" = 1 ] || { echo "smoke-traces: telemetrygen could not send (is the obs profile up?)"; exit 1; }
    for i in $(seq 15); do curl -sf http://127.0.0.1:16686/api/v3/services | jq -e --arg s "$svc" '.services|index($s)' >/dev/null && { echo "OK $svc"; exit 0; }; sleep 2; done
    echo "smoke-traces: $svc not visible in Jaeger"; exit 1

# AWS Emulator (profile aws): build, start, copy the per-start CA, check health
aws-up:
    #!/usr/bin/env bash
    set -euo pipefail
    docker compose --profile aws up -d --build aws-emulator
    just aws-ca
    just aws-health

# Copy the CA and Java truststore out of the emulator (regenerated on every start)
aws-ca:
    #!/usr/bin/env bash
    set -euo pipefail
    src=/home/emulator/.aws/emulator/9297
    for i in $(seq 20); do docker compose --profile aws exec -T aws-emulator test -f "$src/ca.pem" && break; sleep 1; done
    docker compose --profile aws exec -T aws-emulator test -f "$src/ca.pem"
    mkdir -p .state/aws-emulator
    docker compose --profile aws cp "aws-emulator:$src/ca.pem" .state/aws-emulator/ca.pem
    docker compose --profile aws cp "aws-emulator:$src/truststore.p12" .state/aws-emulator/truststore.p12

# Check the emulator health endpoint with the current CA (prints ok)
aws-health:
    #!/usr/bin/env bash
    set -euo pipefail
    curl --cacert .state/aws-emulator/ca.pem -sf https://127.0.0.1:9297/__admin/health
    echo

# Auth service tests. Default tier: no Docker, no running service (the integration tier -m integration is deselected here).
# .env.host is not exported to the tests.
auth-test:
    ( . ./scripts/env.sh; cd services/auth && uv run pytest )

# Auth integration tests: real Postgres in a testcontainers container (needs Docker; fails when Docker is down).
auth-test-integration:
    ( . ./scripts/env.sh; cd services/auth && uv run pytest -m integration )

# Shared dev JWT signing keys in .state/jwt (existing keys are never overwritten; never printed)
jwt-dev-keys:
    #!/usr/bin/env bash
    set -euo pipefail
    umask 077
    dir=".state/jwt"
    priv="$dir/private.pem"
    pub="$dir/public.pem"
    mkdir -p "$dir"
    if [ ! -f "$priv" ]; then
        openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$priv.tmp"
        mv "$priv.tmp" "$priv"
        rm -f "$pub"   # a new private key always gets a matching public key
    fi
    chmod 600 "$priv"
    if [ ! -f "$pub" ]; then
        openssl rsa -in "$priv" -pubout -out "$pub.tmp"
        mv "$pub.tmp" "$pub"
    fi
    echo "dev keys ready: $priv (mode 600), $pub"

# Print a dev bearer token (RS256, iss job-board-auth, aud job-board, exp +1h) for a user id and role.
# Arguments are positional ($1, $2), validated before use, and never interpolated into the script text.
dev-token sub role='candidate':
    #!/usr/bin/env bash
    set -euo pipefail
    sub="$1"
    role="$2"
    [[ "$sub" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]] || { echo "sub must be a UUID"; exit 1; }
    sub="$(printf '%s' "$sub" | tr 'A-F' 'a-f')"   # canonical lowercase: downstream code compares sub as text
    case "$role" in candidate|recruiter) ;; *) echo "role must be candidate or recruiter"; exit 1;; esac
    key="{{justfile_directory()}}/.state/jwt/private.pem"
    [ -f "$key" ] || { echo "run just jwt-dev-keys first"; exit 1; }
    b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
    iat=$(date +%s)
    exp=$((iat + 3600))
    jti=$(uuidgen | tr 'A-Z' 'a-z')
    header=$(printf '%s' '{"alg":"RS256","typ":"JWT"}' | b64url)
    claims=$(printf '{"iss":"job-board-auth","aud":"job-board","sub":"%s","role":"%s","iat":%s,"exp":%s,"jti":"%s"}' "$sub" "$role" "$iat" "$exp" "$jti" | b64url)
    signing_input="$header.$claims"
    sig=$(printf '%s' "$signing_input" | openssl dgst -sha256 -sign "$key" -binary | b64url)
    printf '%s.%s\n' "$signing_input" "$sig"

# Build and run the Auth service on 127.0.0.1:8081 (needs `just jwt-dev-keys` and `just db-role auth` first)
auth-run:
    #!/usr/bin/env bash
    set -euo pipefail
    # Checks run before anything starts: each failure names the command that fixes it.
    [ -f "$PWD/.state/jwt/private.pem" ] || { echo "auth: $PWD/.state/jwt/private.pem is missing: run just jwt-dev-keys"; exit 1; }
    [ -n "$(grep -E '^AUTH_DATABASE_URL=.' .env.host 2>/dev/null || true)" ] || { echo "auth: AUTH_DATABASE_URL is not set in .env.host: run just db-role auth"; exit 1; }
    if [ -n "$(lsof -nP -iTCP:8081 -sTCP:LISTEN 2>/dev/null || true)" ]; then echo "auth: port 8081 is already in use"; exit 1; fi
    ( set -a; . ./.env.host; set +a
      # DATABASE_URL is overridden: .env.host also defines the superuser URL.
      # OTEL_EXPORTER_OTLP_ENDPOINT and _PROTOCOL come from .env.host. --no-access-log: the JSON access log replaces uvicorn's.
      exec env DATABASE_URL="$AUTH_DATABASE_URL" PORT=8081 OTEL_SERVICE_NAME=auth \
        OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none \
        JWT_PRIVATE_KEY_FILE="$PWD/.state/jwt/private.pem" \
        uv run --project services/auth opentelemetry-instrument \
        uvicorn auth.main:build_app --factory --host 127.0.0.1 --port 8081 --no-access-log )

# Create or update the two lab accounts (hybrid mode). Needs `just db-role auth` first.
# The password comes from SEED_PASSWORD (default: the published dummy) on stdin; it is never printed or passed as an argument.
auth-provision:
    #!/usr/bin/env bash
    set -euo pipefail
    [ -n "$(grep -E '^AUTH_DATABASE_URL=.' .env.host 2>/dev/null || true)" ] || { echo "auth-provision: AUTH_DATABASE_URL is not set in .env.host: run just db-role auth"; exit 1; }
    printf '%s' "${SEED_PASSWORD:-seed-lab-password-1}" | ( set -a; . ./.env.host; set +a; export DATABASE_URL="$AUTH_DATABASE_URL"; exec uv run --project services/auth python -m auth.provision )

# Demo: log in as the seed recruiter, create the Users profile (201 or 409), read it back by the token's sub.
# Needs `just seed` (containers) or `just auth-provision` (hybrid) first, plus `just auth-run` (127.0.0.1:8081) and `just users-run` (127.0.0.1:8082).
# The password is never a process argument.
auth-demo:
    #!/usr/bin/env bash
    set -euo pipefail
    auth=http://127.0.0.1:8081
    users=http://127.0.0.1:8082
    curl -s -o /dev/null --max-time 2 "$auth/health" || { echo "auth-demo: Auth is not listening on 127.0.0.1:8081: run just auth-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$users/health" || { echo "auth-demo: Users is not listening on 127.0.0.1:8082: run just users-run"; exit 1; }
    seed_pw="${SEED_PASSWORD:-seed-lab-password-1}"
    email="seed-recruiter@example.com"
    # Bodies go through stdin and the Bearer header through a curl config, so neither appears in argv.
    login=$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email" '{email:$e,password:.}' | curl -s -w '\n%{http_code}' -H 'Content-Type: application/json' --data-binary @- "$auth/login")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login -> $code"
    [ "$code" = 200 ] || { echo "auth-demo: login failed: run just seed or just auth-provision first"; exit 1; }
    token=$(printf '%s' "$body" | jq -r '.access_token')
    # The profile id is the token's sub claim (base64url payload, decoded here).
    sub=$(printf '%s' "$token" | cut -d. -f2 | tr '_-' '/+' | awk '{ n=length($0)%4; if (n==2) $0=$0"=="; else if (n==3) $0=$0"="; printf "%s", $0 }' | openssl base64 -d -A | jq -r '.sub')
    created=$(jq -cn --arg e "$email" '{email:$e,display_name:"Seed Recruiter"}' | curl -s -w '\n%{http_code}' -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") -H 'Content-Type: application/json' --data-binary @- "$users/")
    code=${created##*$'\n'}; body=${created%$'\n'*}
    echo "users     POST $users/ -> $code"
    [ "$code" = 201 ] || [ "$code" = 409 ] || { echo "auth-demo: Users create failed: $(printf '%s' "$body" | jq -r '.detail // .title // "no detail"' 2>/dev/null || true)"; exit 1; }
    fetched=$(curl -s -w '\n%{http_code}' -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$users/$sub")
    code=${fetched##*$'\n'}
    echo "users     GET  $users/$sub -> $code"
    [ "$code" = 200 ] || { echo "auth-demo: Users get failed"; exit 1; }
    echo "auth-demo: OK (profile $sub, account $email)"
    echo "look in Jaeger http://127.0.0.1:16686 for services 'auth' and 'users'"

# Users service tests (Testcontainers needs the Colima socket from scripts/env.sh). Only KAFKA_BOOTSTRAP_SERVERS
# is taken from .env.host; the rest of the file is not exported to the JVM.
users-test:
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep -E '^KAFKA_BOOTSTRAP_SERVERS=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"; cd services/users && ./gradlew test --rerun-tasks )

# Integration tier (tags integration and kafka): real Postgres and Valkey through Testcontainers, so Docker must run
users-test-integration:
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep -E '^KAFKA_BOOTSTRAP_SERVERS=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"; cd services/users && ./gradlew integrationTest --rerun )

# Kafka relay integration test only, against the dev broker; fails (does not skip) when the broker is down
users-test-kafka:
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep -E '^KAFKA_BOOTSTRAP_SERVERS=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"; cd services/users && USERS_KAFKA_IT_REQUIRED=1 ./gradlew integrationTest --tests 'jobboard.users.KafkaRelayIT' --rerun )

# Deprecated: Users reads the shared pair from `just jwt-dev-keys` now; kept until removed.
# Dev JWT signing keys in .state/users (existing keys are never overwritten)
users-dev-keys:
    #!/usr/bin/env bash
    set -euo pipefail
    umask 077
    dir=".state/users"
    priv="$dir/jwt-private.pem"
    pub="$dir/jwt-public.pem"
    mkdir -p "$dir"
    if [ ! -f "$priv" ]; then
        openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$priv.tmp"
        mv "$priv.tmp" "$priv"
        rm -f "$pub"   # a new private key always gets a matching public key
    fi
    chmod 600 "$priv"
    if [ ! -f "$pub" ]; then
        openssl rsa -in "$priv" -pubout -out "$pub.tmp"
        mv "$pub.tmp" "$pub"
    fi
    echo "dev keys ready: $priv (mode 600), $pub"

# Deprecated: signs with the old Users-only key, which users-run no longer accepts; use `just dev-token`.
# Print a dev bearer token (RS256, iss job-board-auth, aud job-board, exp +1h) for a user id
users-token sub:
    #!/usr/bin/env bash
    set -euo pipefail
    sub="$1"
    [[ "$sub" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]] || { echo "sub must be a UUID"; exit 1; }
    [ -f "{{justfile_directory()}}/.state/users/jwt-private.pem" ] || { echo "run just users-dev-keys first"; exit 1; }
    cd services/users && ./gradlew -q devToken --args="$sub {{justfile_directory()}}/.state/users/jwt-private.pem"

# Build and run the Users service on 127.0.0.1:8082 (needs `just db-role users` and `just jwt-dev-keys` first)
users-run:
    #!/usr/bin/env bash
    set -euo pipefail
    # Checks run before Gradle: each failure names the command that fixes it.
    [ -f "$PWD/.state/jwt/public.pem" ] || { echo "users: $PWD/.state/jwt/public.pem is missing: run just jwt-dev-keys"; exit 1; }
    [ -n "$(grep -E '^USERS_DATABASE_URL=.' .env.host 2>/dev/null || true)" ] || { echo "users: USERS_DATABASE_URL is not set in .env.host: run just db-role users"; exit 1; }
    endpoint="$(grep -E '^OTEL_EXPORTER_OTLP_ENDPOINT=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"
    [ -n "$endpoint" ] || { echo "users: OTEL_EXPORTER_OTLP_ENDPOINT is empty in .env.host: run just init"; exit 1; }
    if [ -n "$(lsof -nP -iTCP:8082 -sTCP:LISTEN 2>/dev/null || true)" ]; then echo "users: port 8082 is already in use"; exit 1; fi
    (cd services/users && ./gradlew -q installDist downloadOtelAgent)
    ( set -a; . ./.env.host; set +a
      # The agent is the only tracer. Its own startup logs go through logback (JSON), not raw stdout.
      # The relay sets traceparent itself, so the agent's Kafka producer propagation is off.
      exec env DATABASE_URL="$USERS_DATABASE_URL" PORT=8082 OTEL_SERVICE_NAME=users \
        OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none \
        JWT_PUBLIC_KEY_FILE="$PWD/.state/jwt/public.pem" \
        JAVA_OPTS="-Xmx256m -javaagent:$PWD/services/users/build/otel/opentelemetry-javaagent.jar -Dotel.javaagent.logging=application -Dotel.instrumentation.kafka.producer-propagation.enabled=false" \
        services/users/build/install/users/bin/users )

# Jobs service tests; only KAFKA_BOOTSTRAP_SERVERS is taken from .env.host (same as users-test); -race needs cgo
jobs-test:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/jobs && go test -count=1 -race ./... )

# Jobs tests that need the dev Postgres (testcontainers) or the broker; tagged `integration`, so they are not part of jobs-test
jobs-test-integration:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/jobs && go test -count=1 -race -tags integration ./... )

# Jobs Kafka integration tests against the dev broker; fails when the broker is down (JOBS_KAFKA_IT_REQUIRED=1)
jobs-test-kafka:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/jobs && JOBS_KAFKA_IT_REQUIRED=1 go test -race -count=1 -tags integration -run Kafka -v ./internal/outbox/ )

# Build and run the Jobs service on 127.0.0.1:8083 (needs `just jwt-dev-keys`, `just db-role jobs` and `just init` first)
jobs-run:
    #!/usr/bin/env bash
    set -euo pipefail
    # Checks run BEFORE the build: each failure names the command that fixes it.
    [ -f "$PWD/.state/jwt/public.pem" ] || { echo "jobs: $PWD/.state/jwt/public.pem is missing: run just jwt-dev-keys"; exit 1; }
    [ -n "$(grep -E '^JOBS_DATABASE_URL=.' .env.host 2>/dev/null || true)" ] || { echo "jobs: JOBS_DATABASE_URL is not set in .env.host: run just db-role jobs"; exit 1; }
    endpoint="$(grep -E '^OTEL_EXPORTER_OTLP_ENDPOINT=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"
    [ -n "$endpoint" ] || { echo "jobs: OTEL_EXPORTER_OTLP_ENDPOINT is empty in .env.host: run just init"; exit 1; }
    if [ -n "$(lsof -nP -iTCP:8083 -sTCP:LISTEN 2>/dev/null || true)" ]; then echo "jobs: port 8083 is already in use"; exit 1; fi
    (cd services/jobs && go build -o bin/jobs ./cmd/jobs)
    ( set -a; . ./.env.host; set +a
      # DATABASE_URL is overridden: .env.host also defines the superuser URL.
      exec env DATABASE_URL="$JOBS_DATABASE_URL" PORT=8083 OTEL_SERVICE_NAME=jobs \
        JWT_PUBLIC_KEY_FILE="$PWD/.state/jwt/public.pem" \
        services/jobs/bin/jobs )

# Demo: seed recruiter publishes a job, seed candidate reads it (403 on create), recruiter closes it.
# Needs `just seed` (containers) or `just auth-provision` (hybrid) first, plus auth-run and jobs-run. Creates a job, never a user.
jobs-demo:
    #!/usr/bin/env bash
    set -euo pipefail
    # Passwords and tokens are generated or read here and never printed; bodies go through stdin and Bearer tokens
    # through a curl config, so neither appears in argv.
    auth=http://127.0.0.1:8081
    jobs=http://127.0.0.1:8083
    curl -s -o /dev/null --max-time 2 "$auth/health" || { echo "jobs-demo: Auth is not listening on 127.0.0.1:8081: run just auth-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$jobs/health" || { echo "jobs-demo: Jobs is not listening on 127.0.0.1:8083: run just jobs-run"; exit 1; }
    # call METHOD URL TOKEN BODY: prints the response body, a newline, then the status code
    call() {
      local method=$1 url=$2 token=$3 body=${4-}
      local -a args=(-s -w '\n%{http_code}' -X "$method")
      if [ -n "$token" ]; then args+=(-K <(printf 'header = "Authorization: Bearer %s"\n' "$token")); fi
      if [ -n "$body" ]; then
        args+=(-H 'Content-Type: application/json' --data-binary @-)
        curl "${args[@]}" "$url" <<<"$body"
      else
        curl "${args[@]}" "$url" </dev/null
      fi
    }
    detail() { printf '%s' "$1" | jq -r '.detail // .title // "no detail"' 2>/dev/null || true; }
    seed_pw="${SEED_PASSWORD:-seed-lab-password-1}"
    email_r="seed-recruiter@example.com"
    email_c="seed-candidate@example.com"

    login=$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_r" '{email:$e,password:.}')")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login (seed recruiter) -> $code"
    [ "$code" = 200 ] || { echo "jobs-demo: seed recruiter login failed: run just seed or just auth-provision first"; exit 1; }
    token_r=$(printf '%s' "$body" | jq -r '.access_token')
    login=$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_c" '{email:$e,password:.}')")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login (seed candidate) -> $code"
    [ "$code" = 200 ] || { echo "jobs-demo: seed candidate login failed: run just seed or just auth-provision first"; exit 1; }
    token_c=$(printf '%s' "$body" | jq -r '.access_token')

    job_body=$(jq -cn '{title:"Demo backend engineer",description:"Created by just jobs-demo.",company:"Demo Company",location:"Remote"}')
    created=$(call POST "$jobs/" "$token_r" "$job_body")
    code=${created##*$'\n'}; body=${created%$'\n'*}
    echo "create    POST $jobs/ (recruiter) -> $code"
    [ "$code" = 201 ] || { echo "jobs-demo: create failed: $(detail "$body")"; exit 1; }
    job_id=$(printf '%s' "$body" | jq -r '.id')

    listed=$(call GET "$jobs/" "$token_c" "")
    code=${listed##*$'\n'}; body=${listed%$'\n'*}
    echo "list      GET $jobs/ (candidate) -> $code"
    [ "$code" = 200 ] || { echo "jobs-demo: list failed"; exit 1; }
    printf '%s' "$body" | jq -e --arg id "$job_id" '.items | any(.id == $id)' >/dev/null || { echo "jobs-demo: the new job is not in the open list"; exit 1; }

    read_job=$(call GET "$jobs/$job_id" "$token_c" "")
    code=${read_job##*$'\n'}
    echo "read      GET $jobs/$job_id (candidate) -> $code"
    [ "$code" = 200 ] || { echo "jobs-demo: read failed"; exit 1; }

    refused=$(call POST "$jobs/" "$token_c" "$job_body")
    code=${refused##*$'\n'}
    echo "create    POST $jobs/ (candidate) -> $code"
    [ "$code" = 403 ] || { echo "jobs-demo: a candidate create should be 403"; exit 1; }

    closed=$(call POST "$jobs/$job_id/close" "$token_r" "")
    code=${closed##*$'\n'}; body=${closed%$'\n'*}
    echo "close     POST $jobs/$job_id/close (recruiter) -> $code"
    [ "$code" = 200 ] || { echo "jobs-demo: close failed: $(detail "$body")"; exit 1; }
    printf '%s' "$body" | jq -e '.status == "closed"' >/dev/null || { echo "jobs-demo: the job is not closed"; exit 1; }

    echo "jobs-demo: OK (job $job_id)"
    echo "look in Jaeger http://127.0.0.1:16686 for services 'auth' and 'jobs' (one jobs trace with the HTTP span and pgx spans)"
    echo "Kafka topic jobs.events carries job.created and job.closed: kcat -C -b 127.0.0.1:9092 -t jobs.events -o beginning -e -f '%k|%s\\n'"

# Search service tests; only KAFKA_BOOTSTRAP_SERVERS is taken from .env.host (same as jobs-test); -race needs cgo
search-test:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/search && go test -count=1 -race ./... )

# Search tests that need the dev Postgres (testcontainers) or the broker; tagged `integration`, so they are not part of search-test
search-test-integration:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/search && go test -count=1 -race -tags integration ./... )

# Search Kafka integration tests against the dev broker; fails (instead of skipping) when KAFKA_BOOTSTRAP_SERVERS is empty (SEARCH_KAFKA_IT_REQUIRED=1); -v shows any skip
search-test-kafka:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/search && SEARCH_KAFKA_IT_REQUIRED=1 go test -race -count=1 -tags integration -run Kafka -v ./... )

# Build and run the Search service on 127.0.0.1:8085 (needs `just jwt-dev-keys`, `just db-role search` and `just init` first)
search-run:
    #!/usr/bin/env bash
    set -euo pipefail
    # Checks run BEFORE the build: each failure names the command that fixes it.
    [ -f "$PWD/.state/jwt/public.pem" ] || { echo "search: $PWD/.state/jwt/public.pem is missing: run just jwt-dev-keys"; exit 1; }
    [ -n "$(grep -E '^SEARCH_DATABASE_URL=.' .env.host 2>/dev/null || true)" ] || { echo "search: SEARCH_DATABASE_URL is not set in .env.host: run just db-role search"; exit 1; }
    endpoint="$(grep -E '^OTEL_EXPORTER_OTLP_ENDPOINT=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"
    [ -n "$endpoint" ] || { echo "search: OTEL_EXPORTER_OTLP_ENDPOINT is empty in .env.host: run just init"; exit 1; }
    if [ -n "$(lsof -nP -iTCP:8085 -sTCP:LISTEN 2>/dev/null || true)" ]; then echo "search: port 8085 is already in use"; exit 1; fi
    (cd services/search && go build -o bin/search ./cmd/search)
    ( set -a; . ./.env.host; set +a
      # DATABASE_URL is overridden: .env.host also defines the superuser URL. The role URL is exported in the shell, never passed in argv.
      export DATABASE_URL="$SEARCH_DATABASE_URL"
      exec env PORT=8085 OTEL_SERVICE_NAME=search JWT_PUBLIC_KEY_FILE="$PWD/.state/jwt/public.pem" services/search/bin/search )

# Search demo via the gateway (job with a unique title word, found by both roles, 401 and 400 checks, gone once closed); needs Search behind the gateway.
# Logs in with the seed recruiter and seed candidate: run `just seed` (containers) or `just auth-provision` (hybrid) first. Creates a job, never a user.
search-demo:
    #!/usr/bin/env bash
    set -euo pipefail
    # Same rules as jobs-demo: passwords and tokens are generated or read here and never printed; bodies go
    # through stdin and Bearer tokens through a curl config, so neither appears in argv.
    auth=http://127.0.0.1:8081
    gw=http://127.0.0.1:8088
    curl -s -o /dev/null --max-time 2 "$auth/health" || { echo "search-demo: Auth is not listening on 127.0.0.1:8081: run just auth-run"; exit 1; }
    curl -sf -o /dev/null --max-time 2 "$gw/search/health" || { echo "search-demo: the gateway does not reach Search at /search/: run just search-run (hybrid) or just services-up (container)"; exit 1; }
    # call METHOD URL TOKEN BODY: prints the response body, a newline, then the status code
    call() {
      local method=$1 url=$2 token=$3 body=${4-}
      local -a args=(-s -w '\n%{http_code}' -X "$method")
      if [ -n "$token" ]; then args+=(-K <(printf 'header = "Authorization: Bearer %s"\n' "$token")); fi
      if [ -n "$body" ]; then
        args+=(-H 'Content-Type: application/json' --data-binary @-)
        curl "${args[@]}" "$url" <<<"$body" || { echo "search-demo: no answer from $method $url" >&2; exit 1; }
      else
        curl "${args[@]}" "$url" </dev/null || { echo "search-demo: no answer from $method $url" >&2; exit 1; }
      fi
    }
    detail() { printf '%s' "$1" | jq -r '.detail // .title // "no detail"' 2>/dev/null || true; }
    # poll TOKEN FILTER: asks the search for the word every 0.5 s, up to 30 times (15 s); FILTER is a jq test on .items with $id
    poll() {
      local token=$1 filter=$2 res code body
      POLLS=0
      while :; do
        res=$(call GET "$gw/search/?q=$word" "$token" "") || { echo "search-demo: the search request failed"; return 1; }
        code=${res##*$'\n'}; body=${res%$'\n'*}
        [ "$code" = 200 ] || { echo "search-demo: search answered $code: $(detail "$body")"; return 1; }
        printf '%s' "$body" | jq -e --arg id "$job_id" "$filter" >/dev/null && return 0
        [ "$POLLS" -lt 30 ] || return 1
        POLLS=$((POLLS + 1))
        sleep 0.5
      done
    }
    seed_pw="${SEED_PASSWORD:-seed-lab-password-1}"
    email_r="seed-recruiter@example.com"
    email_c="seed-candidate@example.com"
    word="zq$(openssl rand -hex 6)"

    login=$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_r" '{email:$e,password:.}')")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login (seed recruiter) -> $code"
    [ "$code" = 200 ] || { echo "search-demo: seed recruiter login failed: run just seed or just auth-provision first"; exit 1; }
    token_r=$(printf '%s' "$body" | jq -r '.access_token')
    login=$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_c" '{email:$e,password:.}')")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login (seed candidate) -> $code"
    [ "$code" = 200 ] || { echo "search-demo: seed candidate login failed: run just seed or just auth-provision first"; exit 1; }
    token_c=$(printf '%s' "$body" | jq -r '.access_token')
    token_c=$(printf '%s' "$body" | jq -r '.access_token')

    job_body=$(jq -cn --arg t "$word engineer" '{title:$t,description:"Created by just search-demo.",company:"Demo Company",location:"Remote"}')
    created=$(call POST "$gw/jobs/" "$token_r" "$job_body")
    code=${created##*$'\n'}; body=${created%$'\n'*}
    echo "create    POST $gw/jobs/ (recruiter) -> $code"
    [ "$code" = 201 ] || { echo "search-demo: create failed: $(detail "$body")"; exit 1; }
    job_id=$(printf '%s' "$body" | jq -r '.id')

    poll "$token_r" '.items | any(.id == $id)' || { echo "search-demo: the recruiter does not find job $job_id within 15 s"; exit 1; }
    echo "search    GET $gw/search/?q=$word (recruiter) -> 200, job found after $POLLS polls of 0.5 s"
    poll "$token_c" '.items | any(.id == $id)' || { echo "search-demo: the candidate does not find job $job_id within 15 s"; exit 1; }
    echo "search    GET $gw/search/?q=$word (candidate) -> 200, job found after $POLLS polls of 0.5 s"

    anon=$(call GET "$gw/search/?q=$word" "" "")
    code=${anon##*$'\n'}
    echo "search    GET $gw/search/?q=$word (no token) -> $code"
    [ "$code" = 401 ] || { echo "search-demo: a search without a token should be 401"; exit 1; }
    empty=$(call GET "$gw/search/?q=" "$token_c" "")
    code=${empty##*$'\n'}
    echo "search    GET $gw/search/?q= (candidate) -> $code"
    [ "$code" = 400 ] || { echo "search-demo: an empty q should be 400"; exit 1; }

    closed=$(call POST "$gw/jobs/$job_id/close" "$token_r" "")
    code=${closed##*$'\n'}; body=${closed%$'\n'*}
    echo "close     POST $gw/jobs/$job_id/close (recruiter) -> $code"
    [ "$code" = 200 ] || { echo "search-demo: close failed: $(detail "$body")"; exit 1; }
    printf '%s' "$body" | jq -e '.status == "closed"' >/dev/null || { echo "search-demo: the job is not closed"; exit 1; }

    poll "$token_c" '(.items | length) == 0' || { echo "search-demo: the closed job $job_id is still in the search after 15 s"; exit 1; }
    echo "search    GET $gw/search/?q=$word (candidate) -> items empty after $POLLS polls of 0.5 s"
    echo "search-demo: OK (job $job_id)"

# Applications service tests; only KAFKA_BOOTSTRAP_SERVERS is taken from .env.host (same as jobs-test)
applications-test:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/applications && ./gradlew test --rerun-tasks )

# Applications integration tier (tag integration: Postgres via Testcontainers, KafkaIT); needs Docker
applications-test-integration:
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep '^KAFKA_BOOTSTRAP_SERVERS=' .env.host | cut -d= -f2-)"; cd services/applications && ./gradlew integrationTest --rerun )

# Kafka integration test only (jobs.events consumer and applications.events relay) against the dev broker; fails (does not skip) when the broker is down
applications-test-kafka:
    ( . ./scripts/env.sh; export KAFKA_BOOTSTRAP_SERVERS="$(grep -E '^KAFKA_BOOTSTRAP_SERVERS=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"; cd services/applications && APPLICATIONS_KAFKA_IT_REQUIRED=1 ./gradlew integrationTest --tests 'jobboard.applications.KafkaIT' --rerun )

# Build and run the Applications service on 127.0.0.1:8084 (needs `just jwt-dev-keys`, `just db-role applications`, `just init`)
applications-run:
    #!/usr/bin/env bash
    set -euo pipefail
    # Checks run BEFORE the build: each failure names the command that fixes it.
    [ -f "$PWD/.state/jwt/public.pem" ] || { echo "applications: $PWD/.state/jwt/public.pem is missing: run just jwt-dev-keys"; exit 1; }
    [ -n "$(grep -E '^APPLICATIONS_DATABASE_URL=.' .env.host 2>/dev/null || true)" ] || { echo "applications: APPLICATIONS_DATABASE_URL is not set in .env.host: run just db-role applications"; exit 1; }
    endpoint="$(grep -E '^OTEL_EXPORTER_OTLP_ENDPOINT=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"
    [ -n "$endpoint" ] || { echo "applications: OTEL_EXPORTER_OTLP_ENDPOINT is empty in .env.host: run just init"; exit 1; }
    if [ -n "$(lsof -nP -iTCP:8084 -sTCP:LISTEN 2>/dev/null || true)" ]; then echo "applications: port 8084 is already in use"; exit 1; fi
    (cd services/applications && ./gradlew -q installDist downloadOtelAgent)
    ( set -a; . ./.env.host; set +a
      # DATABASE_URL is overridden: .env.host also defines the superuser URL.
      # The agent is the only tracer (same flags as users-run). The relay sets traceparent itself, so the agent's
      # Kafka producer propagation is off.
      exec env DATABASE_URL="$APPLICATIONS_DATABASE_URL" PORT=8084 OTEL_SERVICE_NAME=applications \
        OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none \
        JWT_PUBLIC_KEY_FILE="$PWD/.state/jwt/public.pem" \
        JAVA_OPTS="-Xmx256m -javaagent:$PWD/services/applications/build/otel/opentelemetry-javaagent.jar -Dotel.javaagent.logging=application -Dotel.instrumentation.kafka.producer-propagation.enabled=false" \
        services/applications/build/install/applications/bin/applications )

# Demo: recruiter job, candidate apply (retried on replica lag), 409 on repeat, accept, 403 on candidate decision.
# Uses the seed recruiter and seed candidate: run `just seed` (containers) or `just auth-provision` (hybrid) first. Creates jobs and applications, never users.
applications-demo:
    #!/usr/bin/env bash
    set -euo pipefail
    # Bodies go through here-strings and Bearer tokens through a curl config, so no password or token is in argv.
    auth=http://127.0.0.1:8081
    jobs=http://127.0.0.1:8083
    apps=http://127.0.0.1:8084
    curl -s -o /dev/null --max-time 2 "$auth/health" || { echo "applications-demo: Auth is not listening on 127.0.0.1:8081: run just auth-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$jobs/health" || { echo "applications-demo: Jobs is not listening on 127.0.0.1:8083: run just jobs-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$apps/health" || { echo "applications-demo: Applications is not listening on 127.0.0.1:8084: run just applications-run"; exit 1; }
    # call METHOD URL TOKEN BODY: prints the response body, a newline, then the status code. A transport error (no
    # answer at all) prints one applications-demo line and exits 1; every call is guarded by its caller's set -e.
    call() {
      local method=$1 url=$2 token=$3 body=${4-}
      local -a args=(-s --max-time 10 -w '\n%{http_code}' -X "$method")
      if [ -n "$token" ]; then args+=(-K <(printf 'header = "Authorization: Bearer %s"\n' "$token")); fi
      if [ -n "$body" ]; then
        args+=(-H 'Content-Type: application/json' --data-binary @-)
        curl "${args[@]}" "$url" <<<"$body" || { echo "applications-demo: no answer from $method $url" >&2; exit 1; }
      else
        curl "${args[@]}" "$url" </dev/null || { echo "applications-demo: no answer from $method $url" >&2; exit 1; }
      fi
    }
    detail() { printf '%s' "$1" | jq -r '.detail // .title // "no detail"' 2>/dev/null || true; }
    seed_pw="${SEED_PASSWORD:-seed-lab-password-1}"
    email_r="seed-recruiter@example.com"
    email_c="seed-candidate@example.com"

    login=$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_r" '{email:$e,password:.}')")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login (seed recruiter) -> $code"
    [ "$code" = 200 ] || { echo "applications-demo: seed recruiter login failed: run just seed or just auth-provision first"; exit 1; }
    token_r=$(printf '%s' "$body" | jq -r '.access_token')
    login=$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_c" '{email:$e,password:.}')")
    code=${login##*$'\n'}; body=${login%$'\n'*}
    echo "login     POST $auth/login (seed candidate) -> $code"
    [ "$code" = 200 ] || { echo "applications-demo: seed candidate login failed: run just seed or just auth-provision first"; exit 1; }
    token_c=$(printf '%s' "$body" | jq -r '.access_token')

    job_body='{"title":"Demo backend engineer","description":"Created by just applications-demo.","company":"Demo Company","location":"Remote"}'
    created=$(call POST "$jobs/" "$token_r" "$job_body")
    code=${created##*$'\n'}; body=${created%$'\n'*}
    echo "create    POST $jobs/ (recruiter) -> $code"
    [ "$code" = 201 ] || { echo "applications-demo: job create failed: $(detail "$body")"; exit 1; }
    job_id=$(printf '%s' "$body" | jq -r '.id')

    # The Applications replica of the job comes from jobs.events, so the first apply can be 404 for a moment.
    apply_body=$(printf '{"job_id":"%s"}' "$job_id")
    for i in $(seq 1 15); do
      res=$(call POST "$apps/" "$token_c" "$apply_body")
      code=${res##*$'\n'}; body=${res%$'\n'*}
      if [ "$code" != 404 ]; then break; fi
      sleep 1
    done
    echo "apply     POST $apps/ (candidate, attempt $i) -> $code"
    if [ "$code" = 404 ]; then
      echo "applications-demo: the job is still unknown to Applications after 15 s: $(detail "$body"); see just lag applications.jobs"
      exit 1
    fi
    [ "$code" = 201 ] || { echo "applications-demo: apply failed: $(detail "$body")"; exit 1; }
    app_id=$(printf '%s' "$body" | jq -r '.id')
    submitted=$(printf '%s' "$body" | jq -r '.status')

    again=$(call POST "$apps/" "$token_c" "$apply_body")
    code=${again##*$'\n'}
    echo "apply     POST $apps/ (candidate, again) -> $code"
    [ "$code" = 409 ] || { echo "applications-demo: a second apply should be 409"; exit 1; }

    decided=$(call POST "$apps/$app_id/decision" "$token_r" '{"decision":"accepted"}')
    code=${decided##*$'\n'}; body=${decided%$'\n'*}
    echo "decision  POST $apps/$app_id/decision (recruiter, accepted) -> $code"
    [ "$code" = 200 ] || { echo "applications-demo: accept failed: $(detail "$body")"; exit 1; }

    read_app=$(call GET "$apps/$app_id" "$token_c" "")
    code=${read_app##*$'\n'}; body=${read_app%$'\n'*}
    final=$(printf '%s' "$body" | jq -r '.status' 2>/dev/null || true)
    echo "read      GET $apps/$app_id (candidate) -> $code, status $final"
    [ "$code" = 200 ] && [ "$final" = accepted ] || { echo "applications-demo: the candidate does not read status accepted"; exit 1; }

    refused=$(call POST "$apps/$app_id/decision" "$token_c" '{"decision":"rejected"}')
    code=${refused##*$'\n'}
    echo "decision  POST $apps/$app_id/decision (candidate) -> $code"
    [ "$code" = 403 ] || { echo "applications-demo: a candidate decision should be 403"; exit 1; }

    echo "statuses: submitted at apply ($submitted), then accepted by the recruiter; candidate decision refused (403)"
    echo "applications-demo: OK (application $app_id for job $job_id)"
    echo "look in Jaeger http://127.0.0.1:16686 for services 'auth', 'jobs' and 'applications'"
    echo "Kafka topic applications.events carries application.submitted and application.accepted: kcat -C -b 127.0.0.1:9092 -t applications.events -o beginning -e -f '%k|%s\\n'"
    echo "consumer lag of jobs.events in Applications: just lag applications.jobs"

# End-to-end demo with the two seed accounts: profiles (201 or 409), a job, an application, live SSE notifications
# to both sides, the inboxes, and a read. Needs `just seed` (containers) or `just auth-provision` (hybrid) first, and the
# five services listening (auth, users, jobs, applications, notifications). Creates a job and an application, never a user.
# The password comes from SEED_PASSWORD on stdin; bodies and Bearer tokens never go into argv.
demo:
    #!/usr/bin/env bash
    set -euo pipefail
    auth=http://127.0.0.1:8081
    users=http://127.0.0.1:8082
    jobs=http://127.0.0.1:8083
    apps=http://127.0.0.1:8084
    notif=http://127.0.0.1:8086
    curl -s -o /dev/null --max-time 2 "$auth/health" || { echo "demo: Auth is not listening on 127.0.0.1:8081: run just auth-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$users/health" || { echo "demo: Users is not listening on 127.0.0.1:8082: run just users-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$jobs/health" || { echo "demo: Jobs is not listening on 127.0.0.1:8083: run just jobs-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$apps/health" || { echo "demo: Applications is not listening on 127.0.0.1:8084: run just applications-run"; exit 1; }
    curl -s -o /dev/null --max-time 2 "$notif/health" || { echo "demo: Notifications is not listening on 127.0.0.1:8086: run just notifications-run"; exit 1; }
    # call METHOD URL TOKEN BODY: prints the response body, a newline, then the status code (a transport error exits 1).
    call() {
      local method=$1 url=$2 token=$3 body=${4-}
      local -a args=(-s --max-time 10 -w '\n%{http_code}' -X "$method")
      if [ -n "$token" ]; then args+=(-K <(printf 'header = "Authorization: Bearer %s"\n' "$token")); fi
      if [ -n "$body" ]; then
        args+=(-H 'Content-Type: application/json' --data-binary @-)
        curl "${args[@]}" "$url" <<<"$body" || { echo "demo: no answer from $method $url" >&2; exit 1; }
      else
        curl "${args[@]}" "$url" </dev/null || { echo "demo: no answer from $method $url" >&2; exit 1; }
      fi
    }
    detail() { printf '%s' "$1" | jq -r '.detail // .title // "no detail"' 2>/dev/null || true; }
    # expect LABEL WANTED RESPONSE: checks the status code of a call() answer, or aborts with the Problem detail.
    expect() {
      local label=$1 wanted=$2 response=$3 code body
      code=${response##*$'\n'}; body=${response%$'\n'*}
      # Stderr: the caller captures stdout (the body), and `exit` here only leaves this subshell.
      echo "$label -> $code" >&2
      [ "$code" = "$wanted" ] || { echo "demo: $label failed: $(detail "$body")" >&2; exit 1; }
      printf '%s' "$body"
    }
    # open_stream TOKEN FILE: a background `curl -N` on the recruiter's or candidate's /stream (sets stream_pid).
    open_stream() {
      local token=$1 file=$2
      curl -sN --max-time 120 -D "$file.headers" -K <(printf 'header = "Authorization: Bearer %s"\n' "$token") "$notif/stream" > "$file" 2>/dev/null &
      stream_pid=$!
    }
    # wait_frame FILE TYPE: prints the first data frame of that notification type within 10 s, or fails.
    wait_frame() {
      local file=$1 type=$2 line=""
      for _ in $(seq 1 50); do
        line=$(grep '^data: ' "$file" 2>/dev/null | sed 's/^data: //' | jq -c --arg t "$type" 'select(.type == $t)' 2>/dev/null | head -n1 || true)
        if [ -n "$line" ]; then printf '%s' "$line"; return 0; fi
        sleep 0.2
      done
      return 1
    }
    dir=$(mktemp -d)
    stream_r=""; stream_c=""
    trap 'kill "$stream_r" "$stream_c" 2>/dev/null || true; rm -rf "$dir"' EXIT

    # token_sub TOKEN: the profile id is the token's sub claim (base64url payload, decoded here).
    token_sub() { printf '%s' "$1" | cut -d. -f2 | tr '_-' '/+' | awk '{ n=length($0)%4; if (n==2) $0=$0"=="; else if (n==3) $0=$0"="; printf "%s", $0 }' | openssl base64 -d -A | jq -r '.sub'; }
    # The two seed accounts exist after `just seed` or `just auth-provision`; the password is read from SEED_PASSWORD and sent on stdin.
    seed_pw="${SEED_PASSWORD:-seed-lab-password-1}"
    email_r="seed-recruiter@example.com"
    email_c="seed-candidate@example.com"
    body=$(expect "login     POST $auth/login (seed recruiter)" 200 "$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_r" '{email:$e,password:.}')")")
    token_r=$(printf '%s' "$body" | jq -r '.access_token')
    body=$(expect "login     POST $auth/login (seed candidate)" 200 "$(call POST "$auth/login" "" "$(printf '%s' "$seed_pw" | jq -Rsc --arg e "$email_c" '{email:$e,password:.}')")")
    token_c=$(printf '%s' "$body" | jq -r '.access_token')
    recruiter_id=$(token_sub "$token_r")
    candidate_id=$(token_sub "$token_c")
    # Profile create answers 201 (new) or 409 (already there); either way the profile is read back for its display_name.
    res=$(call POST "$users/" "$token_r" '{"email":"'"$email_r"'","display_name":"Seed Recruiter"}')
    code=${res##*$'\n'}
    echo "profile   POST $users/ (seed recruiter) -> $code"
    [ "$code" = 201 ] || [ "$code" = 409 ] || { echo "demo: recruiter profile failed: $(detail "${res%$'\n'*}")"; exit 1; }
    res=$(call POST "$users/" "$token_c" '{"email":"'"$email_c"'","display_name":"Seed Candidate"}')
    code=${res##*$'\n'}
    echo "profile   POST $users/ (seed candidate) -> $code"
    [ "$code" = 201 ] || [ "$code" = 409 ] || { echo "demo: candidate profile failed: $(detail "${res%$'\n'*}")"; exit 1; }
    recruiter_name=$(expect "profile   GET $users/$recruiter_id (seed recruiter)" 200 "$(call GET "$users/$recruiter_id" "$token_r" "")" | jq -r '.display_name')
    candidate_name=$(expect "profile   GET $users/$candidate_id (seed candidate)" 200 "$(call GET "$users/$candidate_id" "$token_c" "")" | jq -r '.display_name')

    body=$(expect "create    POST $jobs/ (recruiter)" 201 "$(call POST "$jobs/" "$token_r" '{"title":"Demo backend engineer","description":"Created by just demo.","company":"Demo Company","location":"Remote"}')")
    job_id=$(printf '%s' "$body" | jq -r '.id')

    open_stream "$token_r" "$dir/recruiter.sse"; stream_r=$stream_pid
    open_stream "$token_c" "$dir/candidate.sse"; stream_c=$stream_pid
    for file in "$dir/recruiter.sse" "$dir/candidate.sse"; do
      for _ in $(seq 1 50); do grep -q ' 200' "$file.headers" 2>/dev/null && break; sleep 0.2; done
      grep -q ' 200' "$file.headers" 2>/dev/null || { echo "demo: a stream did not answer 200 within 10 s"; exit 1; }
    done
    echo "stream    GET $notif/stream (recruiter and candidate) -> 200, both open"

    # The Applications replica of the job comes from jobs.events, so the first apply can be 404 for a moment.
    apply_body=$(printf '{"job_id":"%s"}' "$job_id")
    for i in $(seq 1 15); do
      res=$(call POST "$apps/" "$token_c" "$apply_body")
      code=${res##*$'\n'}; body=${res%$'\n'*}
      if [ "$code" != 404 ]; then break; fi
      sleep 1
    done
    body=$(expect "apply     POST $apps/ (candidate, attempt $i)" 201 "$res")
    app_id=$(printf '%s' "$body" | jq -r '.id')

    frame=$(wait_frame "$dir/recruiter.sse" application.submitted) || { echo "demo: the recruiter's stream showed no application.submitted within 10 s"; exit 1; }
    actor=$(printf '%s' "$frame" | jq -r '.actor_name')
    [ "$actor" = "$candidate_name" ] || { echo "demo: the submitted frame has actor_name '$actor', expected '$candidate_name'"; exit 1; }
    submitted_id=$(printf '%s' "$frame" | jq -r '.id')
    echo "live      recruiter stream: id $submitted_id, application.submitted, actor_name \"$actor\""

    expect "decision  POST $apps/$app_id/decision (recruiter, accepted)" 200 "$(call POST "$apps/$app_id/decision" "$token_r" '{"decision":"accepted"}')" >/dev/null

    frame=$(wait_frame "$dir/candidate.sse" application.accepted) || { echo "demo: the candidate's stream showed no application.accepted within 10 s"; exit 1; }
    actor=$(printf '%s' "$frame" | jq -r '.actor_name')
    [ "$actor" = "$recruiter_name" ] || { echo "demo: the accepted frame has actor_name '$actor', expected '$recruiter_name'"; exit 1; }
    accepted_id=$(printf '%s' "$frame" | jq -r '.id')
    echo "live      candidate stream: id $accepted_id, application.accepted, actor_name \"$actor\""

    body=$(expect "inbox     GET $notif/ (recruiter)" 200 "$(call GET "$notif/?limit=20" "$token_r" "")")
    printf '%s' "$body" | jq -e --arg id "$submitted_id" '.items | any(.id == $id)' >/dev/null || { echo "demo: the recruiter's inbox does not list $submitted_id"; exit 1; }
    echo "inbox     recruiter: $(printf '%s' "$body" | jq -r '.items | length') item(s), includes $submitted_id"
    body=$(expect "inbox     GET $notif/ (candidate)" 200 "$(call GET "$notif/?limit=20" "$token_c" "")")
    printf '%s' "$body" | jq -e --arg id "$accepted_id" '.items | any(.id == $id)' >/dev/null || { echo "demo: the candidate's inbox does not list $accepted_id"; exit 1; }
    echo "inbox     candidate: $(printf '%s' "$body" | jq -r '.items | length') item(s), includes $accepted_id"

    body=$(expect "read      POST $notif/$submitted_id/read (recruiter)" 200 "$(call POST "$notif/$submitted_id/read" "$token_r" "")")
    read_at=$(printf '%s' "$body" | jq -r '.read_at')
    [ "$read_at" != null ] && [ -n "$read_at" ] || { echo "demo: read_at is not set after the read"; exit 1; }
    echo "read      read_at $read_at"

    { kill "$stream_r" "$stream_c"; wait "$stream_r" "$stream_c"; } 2>/dev/null || true
    stream_r=""; stream_c=""
    echo "demo: OK (application $app_id for job $job_id; recruiter $recruiter_id, candidate $candidate_id)"
    echo "look in Jaeger http://127.0.0.1:16686 for services 'auth', 'users', 'jobs', 'applications' and 'notifications'"
    echo "Kafka topic applications.events carries application.submitted and application.accepted: kcat -C -b 127.0.0.1:9092 -t applications.events -o beginning -e -f '%k|%s\\n'"
    echo "consumer lag of the Notifications consumer: just lag notifications.applications"

# Removes the demo rows whose credentials e-mail matches demo-/recruiter-/candidate- plus 12 hex (the accounts of the old
# demos). It does NOT remove the seed accounts (seed-recruiter, seed-candidate), so the jobs and applications the demos and
# web-sse-check create under them stay in place. Search rows marked zq or company 'Demo Company' are removed, which leaves
# those jobs out of search. Do not run `apply` to clean up seed-account data (see docs/runbook.md).
# Dry-run by default; `just demo-clean apply` deletes.
demo-clean mode='dry-run':
    bash scripts/demo-clean.sh "{{mode}}"

# Notifications service tests. Exports ONLY the AWS and Kafka variables from .env.host (never the whole file).
# Default tier: no Docker, no running service. The integration tier (-m integration) is deselected here; run it with notifications-test-integration.
notifications-test:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh
      for name in AWS_ENDPOINT_URL AWS_REGION AWS_DEFAULT_REGION AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_CA_BUNDLE KAFKA_BOOTSTRAP_SERVERS; do
        value="$(grep -E "^$name=" .env.host | tail -n1 | cut -d= -f2- || true)"
        if [ -n "$value" ]; then export "$name=$value"; fi
      done
      cd services/notifications && uv run pytest )

# Same environment as notifications-test, but the integration tests FAIL instead of skipping when a dependency does not answer.
notifications-test-integration:
    #!/usr/bin/env bash
    set -euo pipefail
    ( . ./scripts/env.sh
      export NOTIFICATIONS_AWS_IT_REQUIRED=1 NOTIFICATIONS_KAFKA_IT_REQUIRED=1
      for name in AWS_ENDPOINT_URL AWS_REGION AWS_DEFAULT_REGION AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_CA_BUNDLE KAFKA_BOOTSTRAP_SERVERS; do
        value="$(grep -E "^$name=" .env.host | tail -n1 | cut -d= -f2- || true)"
        if [ -n "$value" ]; then export "$name=$value"; fi
      done
      cd services/notifications && uv run pytest -m integration )

# Run the Notifications service on 127.0.0.1:8086 (hybrid mode, needs the AWS emulator and Valkey from `just up`)
notifications-run:
    #!/usr/bin/env bash
    set -euo pipefail
    # Checks run before anything starts: each failure names the command that fixes it.
    [ -f "$PWD/.state/jwt/public.pem" ] || { echo "notifications: $PWD/.state/jwt/public.pem is missing: run just jwt-dev-keys"; exit 1; }
    [ -f "$PWD/.state/aws-emulator/ca.pem" ] || { echo "notifications: $PWD/.state/aws-emulator/ca.pem is missing: run just aws-up"; exit 1; }
    curl --cacert "$PWD/.state/aws-emulator/ca.pem" -sf --max-time 3 https://127.0.0.1:9297/__admin/health >/dev/null || { echo "notifications: the AWS emulator does not answer: run just aws-up"; exit 1; }
    [ -n "$(grep -E '^VALKEY_URL=.' .env.host 2>/dev/null || true)" ] || { echo "notifications: VALKEY_URL is not set in .env.host: run just init"; exit 1; }
    endpoint="$(grep -E '^OTEL_EXPORTER_OTLP_ENDPOINT=' .env.host 2>/dev/null | tail -n1 | cut -d= -f2- || true)"
    [ -n "$endpoint" ] || { echo "notifications: OTEL_EXPORTER_OTLP_ENDPOINT is empty in .env.host: run just init"; exit 1; }
    if [ -n "$(lsof -nP -iTCP:8086 -sTCP:LISTEN 2>/dev/null || true)" ]; then echo "notifications: port 8086 is already in use"; exit 1; fi
    # --timeout-graceful-shutdown 5: open SSE connections would otherwise block a normal stop.
    # The agent is the tracer (same flags as auth-run): metrics and logs exporters off, traces to OTEL_EXPORTER_OTLP_ENDPOINT.
    ( set -a; . ./.env.host; set +a
      exec env PORT=8086 JWT_PUBLIC_KEY_FILE="$PWD/.state/jwt/public.pem" OTEL_SERVICE_NAME=notifications \
        OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none \
        uv run --project services/notifications opentelemetry-instrument \
        uvicorn notifications.main:build_app --factory \
        --host 127.0.0.1 --port 8086 --no-access-log --timeout-graceful-shutdown 5 )

# Copies the committed tree to training-public and commits there. Never pushes.
publish-public:
    bash scripts/publish-public.sh

# Prometheus rule tests: promtool from the pinned image; the config directory is mounted at /p, so
# rules/slo.yml resolves inside the test. Needs Docker. Not part of check, so check still runs with Colima stopped.
slo-test:
    docker run --rm -v "$PWD/config/prometheus:/p:ro" --entrypoint promtool prom/prometheus:v3.16.0 test rules /p/slo_test.yml

# Spec lint: Redocly for OpenAPI, the AsyncAPI CLI for AsyncAPI, both pinned. docs/asyncapi/common.yaml is a
# components fragment (not a document), so it is checked through the per-service files that $ref it.
specs-lint:
    npx --yes @redocly/cli@2.94.0 lint docs/openapi/*.yaml
    for f in docs/asyncapi/applications.yaml docs/asyncapi/jobs.yaml docs/asyncapi/notifications.yaml docs/asyncapi/search.yaml docs/asyncapi/users.yaml; do npx --yes @asyncapi/cli@6.3.1 validate "$f"; done

# Go lint: golangci-lint v2.16.0 with services/jobs/.golangci.yml; the integration tag is included.
jobs-lint:
    cd services/jobs && go run github.com/golangci/golangci-lint/v2/cmd/golangci-lint@v2.16.0 run ./...

# Go lint: golangci-lint v2.16.0 with services/search/.golangci.yml; the integration tag is included.
search-lint:
    cd services/search && go run github.com/golangci/golangci-lint/v2/cmd/golangci-lint@v2.16.0 run ./...

# Python lint: ruff, rule set in services/auth/pyproject.toml.
auth-lint:
    cd services/auth && uv run --frozen ruff check .

# Python lint: ruff, rule set in services/notifications/pyproject.toml.
notifications-lint:
    cd services/notifications && uv run --frozen ruff check .

# Local gate: every unit tier, the lint recipes and web lint. Runs each one even after a failure, prints a summary, exits non-zero if any failed.
check:
    #!/usr/bin/env bash
    fail=0
    for r in auth-test users-test jobs-test applications-test search-test notifications-test jobs-lint search-lint auth-lint notifications-lint specs-lint web-test web-lint; do
        if just "$r"; then echo "check: $r OK"; else echo "check: $r FAIL"; fail=1; fi
    done
    exit "$fail"
