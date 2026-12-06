---
layout: default
title: Running with Docker
---

# Running with Docker

## Start the stack

From the repository root:

```bash
docker compose up --build -d
```

## Services

After startup, the following services are available:

- `prom_service`: `http://localhost:7070` (interactive OpenAPI docs at `http://localhost:7070/docs`)
- `optimization_service`: `http://localhost:8080` (interactive OpenAPI docs at `http://localhost:8080/docs`)
- `frontend_service`: `http://localhost:5173`
- `postgres`: `localhost:5432`

Default PostgreSQL credentials used by Compose:

- database: `minersweeper`
- user: `minersweeper`
- password: `minersweeper`

## Resource sizing (`.env`)

`docker-compose.yml` reads `.env` for worker pool and container memory budgets (see `.env.example`):

- `PROM_SERVICE_MEM_LIMIT` (default `10g`): hard memory cap for `prom_service`
- `PROM_WORKER_COUNT` (default `1`): number of isolated ProM worker JVMs (`auto` enables automatic sizing when paired with `PROM_WORKER_XMX=auto`)
- `PROM_WORKER_XMX` / `PROM_JAVA_XMX` (default `8g`): maximum heap per worker JVM
- `PROM_EVALUATION_TIMEOUT_SECONDS` (default `300`): per-evaluation timeout inside `prom_service`
- `OPT_MAX_EVALUATION_WORKERS` (default `4`): upper bound on concurrent evaluation requests from `optimization_service`

## Health checks

Verify that the core services are ready:

```bash
curl -sS http://localhost:7070/health
curl -sS http://localhost:8080/health
curl -sS http://localhost:8080/resources
```

## Launch an optimization

Example request:

```bash
curl -sS -X POST http://localhost:8080/optimizations \
  -H 'Content-Type: application/json' \
  -d '{
    "execution_name": "run_test_python_api",
    "log_path": "/data/logs/BPI_Challenge_2013_open_problems.xes",
    "conformance_mode": "replay-token",
    "max_evaluations": 50,
    "population_size": 20,
    "n_workers": 1,
    "excluded_miners": ["ilp", "hybrid_ilp"]
  }'
```

## Monitor execution and fetch results

Check live status and progress:

```bash
curl -sS http://localhost:8080/optimizations/<job_id>
curl -sS http://localhost:8080/optimizations/<job_id>/progress
```

Fetch completed solutions or download the full experiment ZIP archive:

```bash
curl -sS "http://localhost:8080/experiments/<experiment_id>/solutions?scope=pareto"
curl -sS -o experiment.zip "http://localhost:8080/experiments/<experiment_id>/download"
```

## Logs

Inspect runtime logs:

```bash
docker compose logs -f prom_service
docker compose logs -f optimization_service
docker compose logs -f postgres
```

## Shutdown

Stop the stack:

```bash
docker compose down
```

Stop the stack and remove persisted volumes:

```bash
docker compose down -v
```
