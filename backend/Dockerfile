FROM ghcr.io/astral-sh/uv:0.13.9 AS uv
FROM python:3.12-slim-bookworm

ENV PYTHONUNBUFFERED=1 UV_LINK_MODE=copy PLAYWRIGHT_BROWSERS_PATH=/opt/playwright
WORKDIR /app
COPY --from=uv /uv /bin/uv
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates fonts-dejavu-core git libatomic1 tzdata \
    && rm -rf /var/lib/apt/lists/*
COPY pyproject.toml uv.lock ./
RUN uv sync --locked --no-dev && .venv/bin/playwright install --with-deps --only-shell chromium \
    && rm -rf /root/.cache/uv /var/lib/apt/lists/*
COPY aulaclara ./aulaclara
RUN useradd --system --create-home aula
USER aula
EXPOSE 8000
CMD ["sh", "-c", "exec .venv/bin/uvicorn aulaclara.api:render_app --factory --host 0.0.0.0 --port \"${PORT:-8000}\""]
