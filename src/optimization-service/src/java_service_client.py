"""HTTP client for the Java ProM service."""

from __future__ import annotations

import json
import logging
import os
import time
import threading
import uuid
from typing import Any, Dict, List, Optional, Sequence

import requests

from execution_control import JobCancelled, EvaluationTerminationUnconfirmed, ReproducibilityError, EvaluationInfrastructureError


LOGGER = logging.getLogger("optimization_service.jobs")


class ProMServiceClient:
    def __init__(
        self,
        base_url: str,
        endpoint: str = "/pipeline",
        timeout_seconds: int = 660,
        experiment_id: Optional[str] = None,
        conformance_mode: Optional[str] = None,
        excluded_miners: Optional[Sequence[str]] = None,
        artifacts_bulk_endpoint: str = "/artifacts/bulk",
        cleanup_endpoint_template: str = "/experiments/{experiment_id}/cleanup",
        cancel_endpoint_template: str = "/experiments/{experiment_id}/cancel",
        cancel_evaluation_endpoint_template: str = "/experiments/{experiment_id}/evaluations/{request_id}/cancel",
        log_sha256: Optional[str] = None,
        worker_heap_mib: Optional[int] = None,
    ):
        self._transport = threading.local()
        self._sessions_lock = threading.Lock()
        self._sessions: List[requests.Session] = []
        self.base_url = base_url.rstrip("/")
        self.endpoint = endpoint
        self.timeout_seconds = timeout_seconds
        self._pipeline_slots = None
        self._execution_control = None
        self.experiment_id = experiment_id
        self.log_sha256 = log_sha256
        self.worker_heap_mib = worker_heap_mib
        self.conformance_mode = (conformance_mode or "replay-token").strip() or "replay-token"
        self.excluded_miners = tuple(excluded_miners or ())
        self.artifacts_bulk_endpoint = artifacts_bulk_endpoint
        self.cleanup_endpoint_template = cleanup_endpoint_template
        self.cancel_endpoint_template = cancel_endpoint_template
        self.cancel_evaluation_endpoint_template = cancel_evaluation_endpoint_template

    def _session(self):
        # Each worker issues one request at a time. Never share mutable session
        # state across threads or carry response cookies to the next dispatch.
        transport = self._transport
        session = getattr(transport, "session", None)
        if session is None:
            with self._sessions_lock:
                transport = self._transport
                session = getattr(transport, "session", None)
                if session is None:
                    session = requests.Session()
                    transport.session = session
                    self._sessions.append(session)
        session.cookies.clear()
        return session

    def close(self) -> None:
        with self._sessions_lock:
            sessions = list(self._sessions)
            self._sessions.clear()
            self._transport = threading.local()
        first_error: Optional[Exception] = None
        for session in sessions:
            try:
                session.close()
            except Exception as error:
                if first_error is None:
                    first_error = error
        if first_error is not None:
            raise first_error

    def __enter__(self) -> ProMServiceClient:
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.close()

    def configure_pool(self, execution_control=None) -> dict:
        """Negotiate transport budget and backpressure once before an app job starts."""
        self._execution_control = execution_control
        try:
            response = requests.get(self.base_url + "/health", timeout=min(self.timeout_seconds, 10))
            response.raise_for_status()
            limits = response.json()
            if limits.get("mode") != "isolated-jvm-pool-v1":
                raise ValueError("Unsupported ProM worker protocol")
            if self.log_sha256 is not None and limits.get("verifies_log_sha256") is not True:
                raise ValueError("ProM cannot verify the XES digest for this job")
            workers = int(limits["workers"])
            full_heap_workers = int(limits.get("full_heap_workers", workers))
            packed_heap_mib = limits.get("packed_worker_heap_mib")
            transport = float(limits["http_timeout_seconds"])
            if (
                not 1 <= workers <= 32
                or not 1 <= full_heap_workers <= 32
                or (packed_heap_mib is not None and int(packed_heap_mib) < 1)
                or not 0 < transport <= 86400
            ):
                raise ValueError("Invalid isolated worker limits")
            packed_eligible = (
                limits.get("packed_xes_enabled") is True
                and self.conformance_mode == "replay-token"
                and self.worker_heap_mib is not None
                and packed_heap_mib is not None
                and self.worker_heap_mib <= int(packed_heap_mib)
            )
            self._pipeline_slots = threading.BoundedSemaphore(
                workers if packed_eligible else min(workers, full_heap_workers)
            )
            self.timeout_seconds = max(self.timeout_seconds, transport)
            return {key: limits[key] for key in (
                "mode", "workers", "http_timeout_seconds", "evaluation_timeout_seconds", "worker_heap",
                "full_heap_workers", "packed_xes_enabled", "packed_worker_heap_mib",
                "cancellation_grace_seconds", "worker_processors", "effective_cpus",
                "effective_memory_limit_bytes", "sizing_profile", "sizing_profile_certified",
                "sizing_reason", "coordinator_heap_bytes", "coordinator_native_reserve_bytes",
                "worker_native_reserve_bytes", "other_services_reserve_bytes", "process_memory_margin_bytes",
            ) if key in limits}
        except (requests.RequestException, ValueError, KeyError, TypeError) as error:
            raise EvaluationInfrastructureError("Cannot negotiate available ProM worker capacity: " + str(error)) from error

    @staticmethod
    def _to_service_metric(metric_name: str) -> str:
        if metric_name is None:
            return ""
        return str(metric_name).strip()

    @staticmethod
    def _extract_metric(metrics_payload: Dict[str, Any], metric_name: str) -> float:
        key = ProMServiceClient._to_service_metric(metric_name)
        if key in metrics_payload:
            return float(metrics_payload[key])
        raise KeyError(f"Metric '{metric_name}' not found in service response")

    def _resolve_experiment_id(self, experiment_id: Optional[str]) -> str:
        resolved = experiment_id or self.experiment_id
        if not resolved:
            raise ValueError("experiment_id is required for Java service calls")
        return resolved

    def evaluate_pipeline(self, log_path, pipeline, metrics, experiment_id=None):
        if self._pipeline_slots is None:
            return self._evaluate_pipeline(log_path, pipeline, metrics, experiment_id)
        while not self._pipeline_slots.acquire(timeout=0.1):
            if self._execution_control is not None:
                self._execution_control.raise_if_cancel_requested()
        try:
            if self._execution_control is not None:
                self._execution_control.raise_if_cancel_requested()
            return self._evaluate_pipeline(log_path, pipeline, metrics, experiment_id)
        finally:
            self._pipeline_slots.release()

    def _evaluate_pipeline(
        self,
        log_path: str,
        pipeline: Dict[str, Any],
        metrics: List[str],
        experiment_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        resolved_experiment_id = self._resolve_experiment_id(experiment_id)
        service_metrics = [self._to_service_metric(metric) for metric in metrics]
        request_id = uuid.uuid4().hex
        payload = {
            "experiment_id": resolved_experiment_id,
            "request_id": request_id,
            "log_path": log_path,
            "pipeline": pipeline,
            "metrics": service_metrics,
        }
        if self.conformance_mode:
            payload["conformance_mode"] = self.conformance_mode
        if self.log_sha256 is not None:
            payload["log_sha256"] = self.log_sha256
        if self.worker_heap_mib is not None:
            payload["worker_heap_mib"] = self.worker_heap_mib
        if self.excluded_miners:
            payload["excluded_miners"] = list(self.excluded_miners)

        if LOGGER.isEnabledFor(logging.INFO):
            pipeline_text = json.dumps(pipeline or {}, ensure_ascii=True, separators=(",", ":"), sort_keys=True)
            LOGGER.info(
                "evaluation dispatch experiment_id=%s log_path=%s metrics=%s pipeline=%s",
                resolved_experiment_id,
                log_path,
                ",".join(service_metrics),
                pipeline_text,
            )

        try:
            response = self._session().post(
                f"{self.base_url}{self.endpoint}",
                json=payload,
                timeout=self.timeout_seconds,
            )
        except (requests.Timeout, requests.ConnectionError):
            self._request_evaluation_cancel(resolved_experiment_id, request_id)
            raise
        self._raise_for_status_with_details(response)
        body = response.json()

        metrics_payload = body["metrics"]
        metrics_status = body.get("metrics_status") or "computed"
        if metrics_status == "skipped_infeasible":
            if body.get("is_feasible") is not False or metrics_payload:
                raise ValueError("invalid skipped metrics response")
            extracted_metrics = {}
        else:
            extracted_metrics = {metric: self._extract_metric(metrics_payload, metric) for metric in metrics}
        return {
            "metrics": extracted_metrics,
            "metrics_status": metrics_status,
            "evaluation_policy_version": body.get("evaluation_policy_version"),
            "model_semantic_sha256": body.get("model_semantic_sha256"),
            "evaluation_environment": body.get("evaluation_environment"),
            "discovery_metadata": body.get("discovery_metadata"),
            "experiment_id": body.get("experiment_id", resolved_experiment_id),
            "evaluation_id": body.get("evaluation_id"),
            "fingerprint": body.get("fingerprint"),
            "model_schema_version": body.get("model_schema_version"),
            "visible_transition_count": body.get("visible_transition_count"),
            "is_feasible": body.get("is_feasible"),
            "constraint_violations": body.get("constraint_violations"),
        }

    def fetch_artifacts(
        self,
        evaluation_ids: List[str],
        include_pnml: bool = True,
        experiment_id: Optional[str] = None,
    ) -> List[Dict[str, Any]]:
        resolved_experiment_id = self._resolve_experiment_id(experiment_id)
        if len(evaluation_ids) > 16:
            return [artifact for offset in range(0, len(evaluation_ids), 16)
                    for artifact in self.fetch_artifacts(evaluation_ids[offset:offset + 16], include_pnml, resolved_experiment_id)]
        payload = {
            "experiment_id": resolved_experiment_id,
            "evaluation_ids": evaluation_ids,
            "include_pnml": include_pnml,
        }
        response = self._session().post(
            f"{self.base_url}{self.artifacts_bulk_endpoint}",
            json=payload,
            timeout=self.timeout_seconds,
        )
        self._raise_for_status_with_details(response)
        body = response.json()
        artifacts = body.get("artifacts", [])
        if not isinstance(artifacts, list):
            raise ValueError("Invalid artifacts response format")
        return artifacts

    def _post_experiment_action(
        self, endpoint: str, experiment_id: Optional[str], *, evaluation=False, request_id=None
    ) -> Dict[str, Any]:
        resolved_experiment_id = self._resolve_experiment_id(experiment_id)
        identifiers = {"experiment_id": resolved_experiment_id}
        if evaluation:
            identifiers["request_id"] = str(request_id)
        endpoint = endpoint.format(**identifiers)
        timeout = min(float(self.timeout_seconds), 10.0) if evaluation else self.timeout_seconds
        response = self._session().post(f"{self.base_url}{endpoint}", timeout=timeout)
        self._raise_for_status_with_details(response)
        return response.json()

    def cleanup_experiment(self, experiment_id: Optional[str] = None) -> Dict[str, Any]:
        return self._post_experiment_action(self.cleanup_endpoint_template, experiment_id)

    def cancel_experiment(self, experiment_id: Optional[str] = None) -> Dict[str, Any]:
        return self._post_experiment_action(self.cancel_endpoint_template, experiment_id)

    def cancel_evaluation(self, request_id: str, experiment_id: Optional[str] = None) -> Dict[str, Any]:
        return self._post_experiment_action(
            self.cancel_evaluation_endpoint_template, experiment_id, evaluation=True, request_id=request_id,
        )

    def _request_evaluation_cancel(self, experiment_id: str, request_id: str) -> None:
        grace = max(0.0, float(os.getenv("JAVA_CANCEL_GRACE_SECONDS", "30")))
        deadline = time.monotonic() + grace
        try:
            cancelled = self.cancel_evaluation(request_id=request_id, experiment_id=experiment_id)
            if (cancelled.get("experiment_id") == experiment_id
                and cancelled.get("request_id") == request_id
                and cancelled.get("termination_confirmed") is True):
                return
            endpoint = self.cancel_evaluation_endpoint_template.format(
                experiment_id=experiment_id, request_id=request_id
            ).removesuffix("/cancel") + "/status"
            while time.monotonic() < deadline:
                response = requests.get(
                    f"{self.base_url}{endpoint}", timeout=max(0.01, min(2.0, deadline - time.monotonic()))
                )
                self._raise_for_status_with_details(response)
                body = response.json()
                if (body.get("experiment_id") == experiment_id and body.get("request_id") == request_id
                    and body.get("termination_confirmed") is True):
                    return
                time.sleep(min(0.1, max(0.0, deadline - time.monotonic())))
        except Exception as error:
            raise EvaluationTerminationUnconfirmed(
                f"Cannot confirm termination of Java evaluation {request_id}: {error}"
            ) from error
        raise EvaluationTerminationUnconfirmed(
            f"Java evaluation {request_id} did not confirm termination within {grace:g}s"
        )

    @staticmethod
    def _raise_for_status_with_details(response: requests.Response) -> None:
        try:
            response.raise_for_status()
            return
        except requests.HTTPError as error:
            details = ""
            try:
                payload = response.json()
                if isinstance(payload, dict):
                    code = payload.get("error")
                    message = payload.get("message")
                    if code in {"evaluation_infrastructure_unavailable", "evaluation_capacity_unavailable"}:
                        raise EvaluationInfrastructureError(message or code)
                    if str(code).startswith("REPRODUCIBILITY_"):
                        raise ReproducibilityError(message or code)
                    if response.status_code == 409 and code == "experiment_cancelled":
                        raise JobCancelled(message or "job cancelled")
                    if code or message:
                        details = f"{code}: {message}".strip()
                elif payload is not None:
                    details = str(payload)
            except (JobCancelled, ReproducibilityError, EvaluationInfrastructureError):
                raise
            except Exception:
                text = (response.text or "").strip()
                if text:
                    details = text
            if details:
                raise requests.HTTPError(f"{error} - {details}", response=response) from error
            raise
