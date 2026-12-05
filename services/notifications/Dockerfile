# Build context: services/notifications. Debian slim so the wheels install (not Alpine).
# uv comes from a pinned image (uv_build needs >= 0.13.10). The service has no migrations: the table is created at start.
# In compose this container shares the network namespace of aws-emulator, so it listens on 0.0.0.0:8086 of that namespace.
# No secret enters an ARG, ENV or layer.
FROM ghcr.io/astral-sh/uv:0.13.10 AS uv

FROM python:3.13.18-slim-bookworm AS build
COPY --from=uv /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never
WORKDIR /app
COPY pyproject.toml uv.lock .python-version ./
RUN uv sync --frozen --no-dev --no-install-project
COPY src ./src
RUN uv sync --frozen --no-dev

FROM python:3.13.18-slim-bookworm
ENV PATH=/app/.venv/bin:$PATH PYTHONUNBUFFERED=1
WORKDIR /app
COPY --from=build /app /app
USER 10001:10001
EXPOSE 8086
CMD ["opentelemetry-instrument", "uvicorn", "notifications.main:build_app", "--factory", "--host", "0.0.0.0", "--port", "8086", "--no-access-log", "--timeout-graceful-shutdown", "5"]
