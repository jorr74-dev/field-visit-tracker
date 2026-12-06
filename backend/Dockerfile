FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /srv

COPY requirements.txt requirements-postgres.in ./
# requirements-postgres.in = Postgres driver for the container only (dev/tests use SQLite and do not need it).
RUN pip install --no-cache-dir -r requirements.txt -r requirements-postgres.in

COPY app ./app

RUN useradd --system --uid 10001 ecvt && chown -R ecvt /srv
USER ecvt

EXPOSE 8000
HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
  CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/healthz').status==200 else 1)"

# Proxy-header trust follows ECVT_TRUST_PROXY (docker-compose defaults it to 1; the published port is
# loopback-only, so only the local reverse proxy can reach uvicorn). Trusted: uvicorn accepts forwarded headers
# from the proxy (scheme/host) and the app keys login throttling on the last X-Forwarded-For hop. Not trusted:
# uvicorn ignores forwarded headers entirely and the app uses the direct peer.
CMD ["sh", "-c", "if [ \"${ECVT_TRUST_PROXY:-0}\" = \"1\" ]; then exec uvicorn app.main:app --host 0.0.0.0 --port 8000 --proxy-headers --forwarded-allow-ips='*'; else exec uvicorn app.main:app --host 0.0.0.0 --port 8000 --no-proxy-headers; fi"]
