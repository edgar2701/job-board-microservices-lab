# React web app: built by Vite into web/dist, served by the nginx gateway on 127.0.0.1:8088.
# Node runs only on the host (web/ tooling); nothing runs Node in a container.

# Installs the locked dependencies and builds web/dist (the nginx mount needs it before web-up)
web-build:
    #!/usr/bin/env bash
    set -euo pipefail
    cd web && npm ci && npm run build

# Vite dev server on 127.0.0.1:5173 with the proxy to the gateway (hot reload)
web-dev:
    #!/usr/bin/env bash
    set -euo pipefail
    cd web && npm run dev

# Vitest unit and component tests (run in Node and jsdom)
web-test:
    #!/usr/bin/env bash
    set -euo pipefail
    cd web && npm test

# ESLint with the bans on dangerouslySetInnerHTML and the style prop
web-lint:
    #!/usr/bin/env bash
    set -euo pipefail
    cd web && npm run lint

# With notifications-b running the scaled invocation keeps its B upstream; otherwise the plain one (scale-down pattern)

# Recreates only nginx so it picks up the web/dist mount and the template
web-up:
    #!/usr/bin/env bash
    set -euo pipefail
    if [ "$(docker inspect training-notifications-b-1 2>/dev/null | jq -r '.[0].State.Running' || true)" = true ]; then
      just _scale-compose {{svc_profiles}} --profile gateway up -d --wait --force-recreate --no-deps nginx
    else
      just _svc-compose {{svc_profiles}} --profile gateway up -d --wait --force-recreate --no-deps nginx
    fi

# The checks of scripts/web-check.sh
web-check:
    bash scripts/web-check.sh

# Idempotent seed of the lab through the gateway: two dummy accounts and the jobs of scripts/seed-jobs.json (env SEED_PASSWORD overrides the dummy password)
seed:
    #!/usr/bin/env bash
    set -euo pipefail
    bash scripts/seed.sh

# Live check of the notification stream through the gateway. Uses the seed accounts (run just seed first) and creates no users; it creates jobs and applications, and demo-clean does not remove them
web-sse-check:
    bash scripts/web-sse-check.sh
