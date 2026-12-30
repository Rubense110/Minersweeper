from __future__ import annotations

from typing import Any
import os

from flask import Blueprint, jsonify
import requests

from .common import _list_logs_in_root, _normalize_n_workers
from .resource_selection import automatic_worker_limit


bp = Blueprint("optimization_system", __name__)


@bp.get("/health")
def health() -> Any:
    return jsonify({"status": "ok"})


@bp.get("/logs")
def list_logs() -> Any:
    return jsonify({"logs": _list_logs_in_root()})


@bp.get("/resources")
def resource_settings() -> Any:
    """Return the mining service's effective worker and memory budget."""
    base_url = (os.getenv("JAVA_SERVICE_URL") or "").rstrip("/")
    if not base_url:
        return jsonify({"status": "unavailable", "reason": "JAVA_SERVICE_URL is not configured"}), 503
    try:
        response = requests.get(base_url + "/health", timeout=5)
        response.raise_for_status()
        payload = response.json()
        if payload.get("mode") != "isolated-jvm-pool-v1":
            raise ValueError("unsupported ProM worker pool")
        payload.setdefault("packed_xes_enabled", False)
        available_workers = _normalize_n_workers(int(payload["workers"]))
        payload["effective_evaluation_workers"] = available_workers
        payload["automatic_evaluation_workers"] = automatic_worker_limit(
            available_workers, payload.get("effective_cpus"),
        )
        return jsonify(payload)
    except (requests.RequestException, ValueError, TypeError) as error:
        return jsonify({"status": "unavailable", "reason": str(error)}), 503
