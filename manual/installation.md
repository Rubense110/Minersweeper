---
layout: default
title: Installation
---

# Installation

## Prerequisites

To run Minersweeper with Docker, you need:

- Docker
- Docker Compose
- `tools/prom-lite-1.4-all-platforms/` (bundled in the repository)
- XES event logs placed in `event_logs/` at the repository root

## Repository layout required for execution

The runtime stack expects the following paths at the repository root:

- `tools/prom-lite-1.4-all-platforms/`
- `event_logs/`
- `docker-compose.yml`
- `.env` (optional; copied from `.env.example` to tune JVM memory and worker limits)

## First-time setup

1. Copy `.env.example` to `.env` and adjust `PROM_SERVICE_MEM_LIMIT`, `PROM_WORKER_COUNT`, and `PROM_WORKER_XMX` for your host RAM if needed:

```bash
cp .env.example .env
```

2. Generate the Split Miner slim JAR (only needed once unless the ProM bundle is replaced or cleaned):

```bash
./tools/build_splitminer_slim.sh
```

## Optional local development setup

For running or testing individual services outside Docker:

- **Mining service (`src/mining-service`)**:
  - Java 8+ and Maven 3.9+
  - Run `./tools/install_prom_jars.sh` to install ProM Lite JARs into `~/.m2/repository`
- **Optimization service (`src/optimization-service`)**:
  - Python 3.12 recommended
  - Graphviz installed (required for SVG/PNG Petri net and BPMN rendering)
  - Dependencies from `src/optimization-service/requirements.txt` (or `requirements-test.txt` for tests)
- **Frontend service (`src/frontend-service`)**:
  - Node.js 20 recommended
  - Dependencies installed via `npm install` in `src/frontend-service`
