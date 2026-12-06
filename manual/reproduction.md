---
layout: default
title: Reproducibility Notes
---

# Reproducibility Notes

## Scope

This repository supports the SoftwareX publication with an executable, seeded, and inspectable implementation of the Minersweeper platform.

## Reproducibility guarantees & assumptions

The expected execution model relies on:

- Dockerized execution through `docker compose`
- Bundled ProM Lite artifacts under `tools/prom-lite-1.4-all-platforms/`
- Vendored deterministic Split Miner overrides (`minersweeper-split-v2`) verified on the classpath
- Local XES event logs stored under `event_logs/` (with SHA-256 provenance verification between `optimization_service` and `prom_service`)
- Explicit integer seeds recorded in experiment metadata (`request.discover.seed`)
- Default token-replay conformance (`replay-token`) unless `alignment` is explicitly selected
- Exact Petri net semantic preservation (`places`, `transitions`, `arcs`, weights, `M0`, `final_markings`, canonical digest, and explicit `invisible` flag) without inventing markings or repairing topology

## Published images

The repository defines and publishes three Docker Hub images on merges from `develop` to `main`:

- `rubjimjim/minersweeper-mining`
- `rubjimjim/minersweeper-optimization`
- `rubjimjim/minersweeper-frontend`

## Reference execution flow

1. Ensure the ProM bundle (`tools/prom-lite-1.4-all-platforms/`) and XES event logs (`event_logs/`) are in place.
2. Generate the Split Miner slim JAR with `./tools/build_splitminer_slim.sh`.
3. Configure `.env` if needed and start the stack with `docker compose up --build -d`.
4. Submit an optimization job (with an explicit `seed` for repeatable runs) via the API or frontend.
5. Inspect Pareto fronts, weighted ASF selections, structural model explorations, and export the self-contained ZIP archive (`GET /experiments/:experiment_id/download`).

## Persistence

Completed experiments are stored in PostgreSQL 16 by `optimization_service`, including:

- experiment metadata, seed, provenance digests, and worker resource configuration
- evaluated solutions, Pareto membership, feasibility status, and population snapshots
- semantic Petri net JSON and original PNML artifacts for export and structural exploration

## Automated verification

CI validates all three services on every push to `develop`:

- Python unit, PostgreSQL 16, and mutation oracle tests (`src/optimization-service/tests/`)
- Java unit and isolated worker pool tests (`src/mining-service/src/test/`)
- Frontend unit tests, Playwright Chromium workflow tests, and production Vite build (`src/frontend-service/`)
- Full `docker compose build` verification
