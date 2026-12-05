from __future__ import annotations

import queue
import os
import secrets
import threading
import uuid
from typing import Any, Dict, List, Tuple
import requests

from execution_control import ExecutionControl, JobCancelled
from job_store import JobStore
from java_service_client import ProMServiceClient
from model_selection import select_weighted_model
from optimization_defaults import DEFAULT_MAX_EVALUATIONS, DEFAULT_N_PARTITIONS, DEFAULT_POPULATION_SIZE, normalize_population_size
from constraints import collect_required_metrics, normalize_metric_names
from familiarity import familiarity_constraints, normalize_familiarity_mode

from .common import LOGGER, _logical_cpu_count, _normalize_log_path, _normalize_n_workers, _to_int, _utc_now_iso
from .manager_persistence import persist_completed_experiment
from .manager_runtime import cleanup_cancelled_experiment, execute_job, finalize_cancelled_job, request_java_experiment_cancel, run_job
from .manager_state import publish_event, public_job, public_progress, subscribe_events, unsubscribe_events, update_progress
from .serialization import _build_experiment_export_archive


MAX_SAFE_SEED = 2**53 - 1


class OptimizationJobManager:
    def __init__(self, default_service_url: str, db_url: str, java_service_timeout_seconds: int):
        self.default_service_url = default_service_url
        self.java_service_timeout_seconds = max(1, int(java_service_timeout_seconds))
        self.job_store = JobStore(db_url=db_url)
        self._jobs: Dict[str, Dict[str, Any]] = {}
        self._subscribers: Dict[str, List[queue.Queue]] = {}
        self._lock = threading.Lock()
        self._maximum_queued_jobs = max(1, int(os.getenv("OPT_MAX_QUEUED_JOBS", "16")))
        self._job_slots = threading.BoundedSemaphore(max(1, int(os.getenv("OPT_MAX_CONCURRENT_JOBS", "1"))))

    def submit(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        if payload is None:
            payload = {}

        execution_name = payload.get("execution_name") or f"run_{uuid.uuid4().hex}"
        raw_log_path = payload.get("log_path") or payload.get("log")
        log_path = _normalize_log_path(raw_log_path)

        service_url = payload.get("service_url") or self.default_service_url
        if not service_url:
            raise ValueError("'service_url' is required (or JAVA_SERVICE_URL env var)")

        metrics = _normalize_metric_names(payload.get("metrics") or ["fitness", "precision", "simplicity", "generalisation"])
        familiarity_mode = normalize_familiarity_mode(payload.get("familiarity_mode", "petri"))
        constraints = familiarity_constraints(payload.get("constraints"), familiarity_mode)
        observations = payload.get("observation_metrics", [])
        if not isinstance(observations, list):
            raise ValueError("observation_metrics must be a list")
        observation_metrics = normalize_metric_names(observations, allow_bpmn=True) if observations else []
        required_metrics = collect_required_metrics(metrics + observation_metrics, constraints)
        conformance_mode = payload.get("conformance_mode") or "replay-token"
        if isinstance(conformance_mode, str):
            conformance_mode = conformance_mode.strip().lower() or "replay-token"
        excluded_miners = payload.get("excluded_miners", ["ilp"])
        seed = _normalize_seed(payload.get("seed"))

        worker_mode = str(payload.get("worker_mode") or "manual").strip().lower()
        if worker_mode not in ("manual", "auto"):
            raise ValueError("worker_mode must be 'manual' or 'auto'")
        requested_n_workers = payload.get("n_workers", 1)
        auto_pool = None
        if worker_mode == "auto":
            try:
                response = requests.get(service_url.rstrip("/") + "/health", timeout=5)
                response.raise_for_status()
                auto_pool = response.json()
                if auto_pool.get("mode") != "isolated-jvm-pool-v1":
                    raise ValueError("unsupported ProM worker pool")
                requested_n_workers = int(auto_pool["workers"])
            except (requests.RequestException, ValueError, KeyError, TypeError) as error:
                raise ValueError("Automatic worker sizing requires ProM resource settings: " + str(error)) from error
        normalized_n_workers = _normalize_n_workers(requested_n_workers)
        discover_cfg = {
            "max_evaluations": int(payload.get("max_evaluations", DEFAULT_MAX_EVALUATIONS)),
            "population_size": normalize_population_size(payload.get("population_size", DEFAULT_POPULATION_SIZE)),
            "requested_population_size": payload.get("population_size", DEFAULT_POPULATION_SIZE),
            "n_partitions": payload.get("n_partitions", DEFAULT_N_PARTITIONS),
            "n_workers": normalized_n_workers,
            "requested_n_workers": _to_int(requested_n_workers, 1),
            "worker_mode": worker_mode,
            "prom_resource_settings": ({
                key: auto_pool[key] for key in (
                    "workers", "worker_heap", "adaptive_worker_heap", "effective_cpus", "effective_memory_limit_bytes",
                    "effective_evaluation_workers",
                    "sizing_profile", "sizing_profile_certified", "sizing_reason",
                    "coordinator_heap_bytes", "coordinator_native_reserve_bytes",
                    "worker_native_reserve_bytes", "other_services_reserve_bytes", "process_memory_margin_bytes",
                ) if key in auto_pool
            } if auto_pool else None),
            "seed": seed,
        }
        if normalized_n_workers != _to_int(requested_n_workers, 1):
            LOGGER.info(
                "n_workers clamped requested=%s normalized=%s logical_cpus=%s",
                requested_n_workers,
                normalized_n_workers,
                _logical_cpu_count(),
            )

        job_id = str(uuid.uuid4())
        execution_control = ExecutionControl()
        job = {
            "job_id": job_id,
            "status": "queued",
            "created_at": _utc_now_iso(),
            "started_at": None,
            "finished_at": None,
            "error": None,
            "progress": {
                "evaluations_done": 0,
                "max_evaluations": discover_cfg["max_evaluations"],
            },
            "request": {
                "execution_name": execution_name,
                "log_path": log_path,
                "service_url": service_url,
                "metrics": metrics,
                "required_metrics": required_metrics,
                "observation_metrics": observation_metrics,
                "constraints": constraints,
                "familiarity_mode": familiarity_mode,
                "conformance_mode": conformance_mode,
                "excluded_miners": excluded_miners,
                "discover": discover_cfg,
            },
            "result": None,
            "_control": execution_control,
            "_runtime_miner": None,
        }

        with self._lock:
            queued = sum(existing.get("status") == "queued" for existing in self._jobs.values())
            if queued >= self._maximum_queued_jobs:
                raise ValueError("optimization job queue is full")
            self._jobs[job_id] = job

        self._publish_event(job_id, "status_changed", {"job_id": job_id, "status": "queued"})
        self._publish_event(job_id, "progress", self._public_progress(job))

        worker = threading.Thread(target=self._run_job, args=(job_id,), daemon=True)
        worker.start()
        LOGGER.info(
            "job queued job_id=%s execution=%s log_path=%s metrics=%s max_evaluations=%s population_size=%s n_workers=%s seed=%s",
            job_id,
            execution_name,
            log_path,
            ",".join(metrics),
            discover_cfg["max_evaluations"],
            discover_cfg["population_size"],
            discover_cfg["n_workers"],
            discover_cfg["seed"],
        )
        return self._public_job(job)

    def cancel(self, job_id: str) -> Dict[str, Any]:
        with self._lock:
            job = self._jobs.get(job_id)
            if not job:
                raise KeyError(job_id)

            status = str(job.get("status") or "")
            if status in {"completed", "failed"}:
                raise RuntimeError(f"job '{job_id}' cannot be cancelled from state '{status}'")
            if status == "cancelled":
                return self._public_job(job)

            control = job["_control"]
            control.request_cancel()

            request_data = dict(job.get("request") or {})
            runtime_miner = job.get("_runtime_miner")
            if status == "queued":
                job["status"] = "cancelled"
                job["finished_at"] = _utc_now_iso()
                payload = self._public_job(job)
            else:
                job["status"] = "cancelling"
                payload = self._public_job(job)

        if status == "queued":
            self._publish_event(job_id, "status_changed", {"job_id": job_id, "status": "cancelled"})
            self._publish_event(job_id, "progress", self.get_progress(job_id))
            return payload

        if runtime_miner is not None:
            try:
                runtime_miner.request_cancel()
            except Exception:
                LOGGER.warning("job cancel local interrupt failed job_id=%s", job_id, exc_info=True)

        self._request_java_experiment_cancel(job_id, request_data)
        self._publish_event(job_id, "status_changed", {"job_id": job_id, "status": "cancelling"})
        self._publish_event(job_id, "progress", self.get_progress(job_id))
        return payload

    def _run_job(self, job_id: str) -> None:
        while not self._job_slots.acquire(timeout=0.1):
            with self._lock:
                job = self._jobs.get(job_id)
                if not job or job["_control"].is_cancel_requested():
                    return
        try:
            run_job(self, job_id)
        finally:
            self._job_slots.release()

    def _execute(self, job_id: str, config: Dict[str, Any]) -> Dict[str, Any]:
        return execute_job(self, job_id, config)

    def _request_java_experiment_cancel(self, job_id: str, request_data: Dict[str, Any]) -> None:
        request_java_experiment_cancel(self, job_id, request_data)

    def _cleanup_cancelled_experiment(self, job_id: str, request_data: Dict[str, Any]) -> None:
        cleanup_cancelled_experiment(self, job_id, request_data)

    def _finalize_cancelled_job(self, job_id: str) -> None:
        finalize_cancelled_job(self, job_id)

    def _persist_completed_experiment(self, job_id: str) -> None:
        persist_completed_experiment(self, job_id)

    def get(self, job_id: str) -> Dict[str, Any]:
        with self._lock:
            job = self._jobs.get(job_id)
            if not job:
                raise KeyError(job_id)
            return self._public_job(job)

    def get_progress(self, job_id: str) -> Dict[str, Any]:
        with self._lock:
            job = self._jobs.get(job_id)
            if not job:
                raise KeyError(job_id)
            return self._public_progress(job)

    def list_jobs(self) -> List[Dict[str, Any]]:
        with self._lock:
            items = [self._public_job(job) for job in self._jobs.values()]
        items.sort(key=lambda item: item["created_at"], reverse=True)
        return items

    def list_experiments(self) -> List[Dict[str, Any]]:
        return self.job_store.list_experiments()

    def get_experiment(self, experiment_id: str) -> Dict[str, Any]:
        return self.job_store.get_experiment(experiment_id)

    def delete_experiment(self, experiment_id: str) -> Dict[str, Any]:
        deleted = self.job_store.delete_experiment(experiment_id)
        if not deleted:
            raise KeyError(experiment_id)
        with self._lock:
            job = self._jobs.get(experiment_id)
            if job is not None and str(job.get("status") or "") not in {"queued", "running", "cancelling"}:
                self._jobs.pop(experiment_id, None)
        return {"experiment_id": experiment_id, "deleted": True}

    def get_experiment_solutions(self, experiment_id: str, scope: str) -> Dict[str, Any]:
        solutions = self.job_store.get_experiment_solutions(experiment_id=experiment_id, scope=scope)
        return {
            "experiment_id": experiment_id,
            "scope": scope,
            "count": len(solutions),
            "solutions": solutions,
        }

    def select_experiment_model(
        self,
        experiment_id: str,
        weights: Dict[str, Any] | None,
        scope: str,
    ) -> Dict[str, Any]:
        experiment = self.job_store.get_experiment(experiment_id)
        solutions = self.job_store.get_experiment_solutions(experiment_id=experiment_id, scope=scope)
        return select_weighted_model(
            experiment=experiment,
            solutions=solutions,
            raw_weights=weights,
            scope=scope,
        )

    def get_experiment_export(self, experiment_id: str) -> Tuple[bytes, str]:
        experiment = self.job_store.get_experiment(experiment_id)
        solutions = self.job_store.get_experiment_solutions(experiment_id=experiment_id, scope="all")
        snapshot_solutions = self.job_store.get_experiment_snapshot_solutions(experiment_id=experiment_id)
        return _build_experiment_export_archive(experiment, solutions, snapshot_solutions,
                                                self.job_store.get_original_artifacts(experiment_id))

    def get_solutions(self, job_id: str, scope: str) -> Dict[str, Any]:
        with self._lock:
            job = self._jobs.get(job_id)
            if not job:
                raise KeyError(job_id)
            if job["status"] != "completed":
                raise RuntimeError(f"job '{job_id}' is not completed")
            result = job["result"] or {}

        scope_key = "pareto_solutions" if scope == "pareto" else "all_solutions"
        if job.get("_result_persisted"):
            solutions = self.job_store.get_experiment_solutions(job_id, scope)
            for solution in solutions:
                solution["pipeline"] = solution.get("pipeline_full") or solution["pipeline"]
                solution["experiment_id"] = job["request"]["execution_name"]
                solution["objective_metrics"] = {
                    metric: solution.get("metrics", {}).get(metric)
                    for metric in job["request"]["metrics"]
                    if metric in solution.get("metrics", {})
                }
        else:
            solutions = list(result.get(scope_key, []))
        return {
            "job_id": job_id,
            "scope": scope,
            "count": len(solutions),
            "solutions": solutions,
        }

    def subscribe_events(self, job_id: str) -> Tuple[queue.Queue, List[Dict[str, Any]]]:
        return subscribe_events(self, job_id)

    def unsubscribe_events(self, job_id: str, listener: queue.Queue) -> None:
        unsubscribe_events(self, job_id, listener)

    def _update_progress(self, job_id: str, evaluations_done: int) -> None:
        update_progress(self, job_id, evaluations_done)

    def _publish_event(self, job_id: str, event_name: str, data: Dict[str, Any]) -> None:
        publish_event(self, job_id, event_name, data)

    @staticmethod
    def _public_job(job: Dict[str, Any]) -> Dict[str, Any]:
        return public_job(job)

    @staticmethod
    def _public_progress(job: Dict[str, Any]) -> Dict[str, Any]:
        return public_progress(job)


def _normalize_metric_names(raw_metrics: Any) -> List[str]:
    if not isinstance(raw_metrics, list):
        raise ValueError("metrics must be a list")
    cleaned = [str(item).strip() for item in raw_metrics if str(item).strip()]
    if not cleaned:
        raise ValueError("metrics must contain at least one metric")
    return normalize_metric_names(cleaned, allow_bpmn=False)


def _normalize_seed(value: Any) -> int:
    if value is None or value == "":
        return secrets.randbits(32)
    try:
        seed = int(value)
    except (TypeError, ValueError):
        raise ValueError("seed must be an integer") from None
    if seed < 0:
        raise ValueError("seed must be greater than or equal to 0")
    if seed > MAX_SAFE_SEED:
        raise ValueError(f"seed must be less than or equal to {MAX_SAFE_SEED}")
    return seed
