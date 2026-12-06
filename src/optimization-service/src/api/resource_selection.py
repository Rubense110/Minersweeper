"""Conservative, uncalibrated resource estimates for token-replay jobs."""

import re
from typing import Any

from preprocessing_constraints import XesProfile

MIB = 1024 ** 2


def automatic_worker_limit(available_workers: int, effective_cpus: int | None) -> int:
    if not effective_cpus:
        return available_workers
    return min(available_workers, max(1, effective_cpus // 2))


def select_worker_resources(
    discover: dict[str, Any], xes: XesProfile | None, conformance_mode: str | None,
) -> dict[str, Any]:
    pool = discover["prom_resource_settings"]
    worker_limit = automatic_worker_limit(discover["n_workers"], pool.get("effective_cpus"))
    max_parallel = min(worker_limit, discover["max_evaluations"])
    # A null population is derived from the reference directions by NSGA-III.
    population_size = discover["population_size"]
    if population_size is not None:
        max_parallel = min(max_parallel, population_size)
    workers = max(1, max_parallel)
    choice = {
        "workers": workers,
        "worker_heap_mib": None,
        "pool_heap": pool.get("worker_heap"),
        "policy": "token-replay-estimate-v1",
        "certified": False,
        "reason": "The ProM pool uses a fixed heap",
    }
    if pool.get("adaptive_worker_heap") is not True:
        return choice
    if xes is None or xes.event_count == 0 or conformance_mode != "replay-token":
        choice["reason"] = "No token replay estimate available. Using the full heap of the configured pool."
        return choice

    # Account for the in-memory XES and discovery/replay allocations. These
    # coefficients define a starting estimate and are not upper bounds.
    structural_bytes = 2048 * xes.event_count + 512 * xes.trace_count
    estimated_bytes = 256 * MIB + max(5 * xes.size_bytes, structural_bytes)
    quantum = 256 * MIB
    heap_mib = max(512, ((estimated_bytes + quantum - 1) // quantum) * 256)
    # Java's advertised auto heap uses whole MiB.
    match = re.fullmatch(r"(\d+)m", pool.get("worker_heap", ""))
    if match is None:
        raise ValueError("ProM did not advertise a valid adaptive worker heap limit")
    heap_limit = int(match[1])
    if heap_mib > heap_limit:
        raise ValueError(
            f"Automatic sizing estimates {heap_mib} MiB per worker for this XES, "
            f"but the ProM pool can provide {heap_limit} MiB per worker. "
            "Choose a deployment with a larger memory budget or configure a manual profile."
        )
    choice.update(
        worker_heap_mib=heap_mib,
        reason="Heap estimated from XES bytes, events and traces. Parallelism is limited by the pool and job.",
    )
    return choice
