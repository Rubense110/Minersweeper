---
layout: default
title: Troubleshooting
---

# Troubleshooting

## The Java service does not start

Check the following:

- `tools/prom-lite-1.4-all-platforms/` exists in the repository
- the Split Miner slim JAR was generated with `./tools/build_splitminer_slim.sh`
- Docker was able to build `src/mining-service/Dockerfile`
- `PROM_WORKER_COUNT * (PROM_WORKER_XMX + PROM_WORKER_NATIVE_RESERVE)` plus coordinator reserves fits within `PROM_SERVICE_MEM_LIMIT` (see `.env.example`)

## The optimization service cannot evaluate pipelines

Verify:

- `prom_service` is healthy (`curl -sS http://localhost:7070/health`)
- `optimization_service` is healthy (`curl -sS http://localhost:8080/health`)
- `JAVA_SERVICE_URL` points to `http://prom_service:7070` in Docker
- `JAVA_SERVICE_TIMEOUT_SECONDS` exceeds `PROM_EVALUATION_TIMEOUT_SECONDS` plus startup/queue/grace budgets

## No logs appear in the UI or API

Verify:

- the `.xes` files exist inside `event_logs/`
- the directory is mounted into `/data/logs` for both `prom_service` and `optimization_service`
- the requested `log_path` matches the mounted filename or `/data/logs/<file>.xes`

## Automatic worker sizing reports unavailable

Verify:

- `prom_service` is reachable and `/health` includes resource limits
- `GET http://localhost:8080/resources` returns a `200` payload
- To enable adaptive heap sizing in Docker, set both `PROM_WORKER_COUNT=auto` and `PROM_WORKER_XMX=auto` in `.env`

## Frontend cannot reach the API

Verify:

- `optimization_service` is running on port `8080`
- `VITE_OPTIMIZATION_API_URL` is set to `http://localhost:8080`
- no local firewall or reverse proxy is blocking requests or SSE streams

## Database-related issues

Check:

- PostgreSQL 16 container health (`optimization_db`)
- the `OPT_DB_URL` value (`postgresql+psycopg://...`)
- whether stale local volumes need to be reset with `docker compose down -v`

## Useful debug commands

```bash
docker compose ps
docker compose logs -f prom_service
docker compose logs -f optimization_service
docker compose logs -f postgres
```
