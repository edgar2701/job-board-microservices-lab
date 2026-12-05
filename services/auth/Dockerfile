# Build context: services/auth. Debian slim so the wheels install (not Alpine).
# uv comes from a pinned image (uv_build needs >= 0.13.10). The migrations are read from /app/migrations
# (auth/db.py resolves parents[2] of the imported package, which is /app for the editable src layout).
# No secret enters an ARG, ENV or layer.
FROM ghcr.io/astral-sh/uv:0.13.10 AS uv

FROM python:3.13.18-slim-bookworm AS build
COPY --from=uv /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never
WORKDIR /app
COPY pyproject.toml uv.lock .python-version ./
RUN uv sync --frozen --no-dev --no-install-project
COPY src ./src
COPY migrations ./migrations
RUN uv sync --frozen --no-dev

FROM python:3.13.18-slim-bookworm
ENV PATH=/app/.venv/bin:$PATH PYTHONUNBUFFERED=1
WORKDIR /app
COPY --from=build /app /app
USER 10001:10001
EXPOSE 8081
CMD ["opentelemetry-instrument", "uvicorn", "auth.main:build_app", "--factory", "--host", "0.0.0.0", "--port", "8081", "--no-access-log"]
