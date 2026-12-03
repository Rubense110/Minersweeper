from __future__ import annotations

from typing import Any
import os

from flask import Blueprint, jsonify
import requests

from .common import _list_logs_in_root, _logical_cpu_count, _to_int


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
        payload["effective_evaluation_workers"] = min(
            int(payload["workers"]), max(1, _to_int(os.getenv("OPT_MAX_EVALUATION_WORKERS"), 4)),
            _logical_cpu_count(),
        )
        return jsonify(payload)
    except (requests.RequestException, ValueError, TypeError) as error:
        return jsonify({"status": "unavailable", "reason": str(error)}), 503
