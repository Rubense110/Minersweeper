---
layout: default
title: Minersweeper Manual
---

# Minersweeper Manual

Minersweeper is a platform for process mining pipeline optimization using NSGA-III and real evaluation in ProM.

This manual supports the SoftwareX publication and provides a stable reference for installation, Docker execution, API usage, reproducibility, and troubleshooting.

## Contents

- [Installation](installation.md)
- [Running with Docker](docker-usage.md)
- [API Reference](api.md)
- [Reproducibility Notes](reproduction.md)
- [Troubleshooting](troubleshooting.md)

## Repository overview

The project is organized into three services under `src/`:

- `prom_service` (`src/mining-service`): runs isolated ProM worker JVMs to preprocess logs, discover Petri nets, compute conformance and structural metrics, and store semantic/PNML artifacts.
- `optimization_service` (`src/optimization-service`): runs seeded NSGA-III optimization, evaluates optional BPMN familiarity and user constraints, persists experiments in PostgreSQL, supports structural model exploration, and exposes the HTTP API and OpenAPI docs.
- `frontend_service` (`src/frontend-service`): provides the React web UI for configuring runs, monitoring live progress, comparing Pareto fronts, selecting weighted models, and exploring Petri/BPMN variations.

The runtime stack also includes PostgreSQL 16 for persistence.

## Recommended reading order

1. [Installation](installation.md)
2. [Running with Docker](docker-usage.md)
3. [API Reference](api.md)
4. [Reproducibility Notes](reproduction.md)
5. [Troubleshooting](troubleshooting.md)
