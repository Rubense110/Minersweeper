---
layout: default
title: API Reference
---

# API Reference

Both backend services serve live OpenAPI 3 schemas and interactive documentation at `/openapi.json` and `/docs`.

## `optimization_service`

Base URL:

```text
http://localhost:8080
```

### System & documentation endpoints

- `GET /health`
- `GET /logs`
- `GET /resources` (effective ProM worker capacity and heap budget)
- `GET /openapi.json`
- `GET /docs`

### Optimization job endpoints

- `GET /optimizations`
- `POST /optimizations`
- `GET /optimizations/:job_id`
- `GET /optimizations/:job_id/progress`
- `GET /optimizations/:job_id/events` (SSE stream)
- `GET /optimizations/:job_id/solutions?scope=pareto|all`
- `POST /optimizations/:job_id/cancel`

### Persisted experiment endpoints

- `GET /experiments`
- `GET /experiments/:experiment_id`
- `DELETE /experiments/:experiment_id`
- `GET /experiments/:experiment_id/solutions?scope=pareto|all`
- `POST /experiments/:experiment_id/select-model` (ASF weighted model selection)
- `GET /experiments/:experiment_id/download` (ZIP archive with metadata, solutions, snapshots, and PNMLs)

### Rendering & structural model exploration endpoints

- `POST /petri/render?format=svg|png`
- `POST /bpmn/render?format=svg|png`
- `POST /experiments/:experiment_id/explorations`
- `POST /explorations/import`
- `GET /explorations/:exploration_id`
- `POST /explorations/:exploration_id/cancel`
- `GET /explorations/:exploration_id/views/:kind`
- `GET /explorations/:exploration_id/models/:model_id`
- `GET /explorations/:exploration_id/models/:model_id/pnml`

### SSE events

The optimization event stream (`GET /optimizations/:job_id/events`) emits:

- `status_changed`
- `progress`
- `result_ready`
- `error`

## `prom_service`

Base URL:

```text
http://localhost:7070
```

### Endpoints

- `GET /health`
- `GET /openapi.json`
- `GET /docs`
- `POST /pipeline`
- `POST /artifacts/bulk`
- `POST /experiments/:experimentId/cancel`
- `GET /experiments/:experimentId/evaluations/:requestId/status`
- `POST /experiments/:experimentId/evaluations/:requestId/cancel`
- `POST /experiments/:experimentId/cleanup`

## Metrics and conformance mode

`POST /pipeline` and `POST /optimizations` accept:

- `conformance_mode`: `replay-token` (default) or `alignment` (backward-compatible `replay` is accepted and normalized)
- Canonical Petri net objectives:
  - `fitness`
  - `precision`
  - `simplicity`
  - `generalisation`
- Optional structural & BPMN metrics (available for user constraints and Yin Yang BPMN familiarity evaluation):
  - Petri structural/quality metrics (e.g. `places`, `transitions`, `arcs`, `cfc`, `elc`)
  - Normalized BPMN metrics (`bpmn_*`, e.g. `bpmn_elc`, `bpmn_cfc_yinyang`, `bpmn_flows`)

Backward-compatible metric aliases are normalized internally:

- `precision_alignment` -> `precision`
- `simplicity_structural` -> `simplicity`
- `generalization` / `generalization_alignment` -> `generalisation`

## Example `POST /pipeline` request

```json
{
  "experiment_id": "run_001",
  "log_path": "/data/logs/BPI_Challenge_2013_open_problems.xes",
  "conformance_mode": "replay-token",
  "pipeline": {
    "preprocessing": {
      "key": "variant_filter",
      "variant": "Variant Log Filter",
      "parameters": { "keep_threshold_vf": 45 }
    },
    "miner": {
      "key": "inductive",
      "family": "inductive",
      "variant": "Inductive Miner (IM)",
      "parameters": { "is_debug": false, "use_multithreading": false }
    }
  },
  "metrics": ["fitness", "precision", "simplicity", "generalisation"]
}
```
