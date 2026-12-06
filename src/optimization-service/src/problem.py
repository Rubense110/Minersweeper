"""jMetalPy problem definition for pipeline optimization."""

from __future__ import annotations

import json
import math
import random
import threading
import time
from copy import deepcopy
from typing import Any, Callable, Dict, List, Sequence

from execution_control import JobCancelled, EvaluationTerminationUnconfirmed, ReproducibilityError, EvaluationInfrastructureError, ExecutionControl
from jmetal.core.problem import FloatProblem
from jmetal.core.solution import FloatSolution
from model_quality import validate_v3_feasibility
from constraints import collect_required_metrics, evaluate_constraints
from familiarity import familiarity_constraints, needs_bpmn_evaluation, normalize_familiarity_mode

from pipeline_space import PipelineSearchSpace
from preprocessing_constraints import repair_pipeline_preprocessing


class PipelineOptimizationProblem(FloatProblem):
    """
    jMetalPy float problem where each solution decodes into:
    preprocessing + miner + active parameters.
    """

    _EVALUATION_ATTRIBUTE_KEYS = (
        "pipeline",
        "metrics",
        "metrics_status",
        "objective_metrics",
        "runtime_ms",
        "evaluation_error",
        "evaluation_id",
        "experiment_id",
        "fingerprint",
        "model_schema_version",
        "is_feasible",
        "constraint_violations",
        "visible_transition_count",
        "is_pareto",
        "evaluation_policy_version",
        "model_semantic_sha256",
        "evaluation_environment",
        "discovery_metadata",
        "familiarity",
    )

    def __init__(
        self,
        log_path: str,
        metrics_list: List[str],
        required_metrics: List[str],
        search_space: PipelineSearchSpace,
        evaluator: Callable[[str, Dict[str, Any], List[str]], Dict[str, Any]],
        maximize_metrics: Sequence[bool] | None = None,
        use_cache: bool = True,
        on_evaluation: Callable[[Dict[str, Any]], None] | None = None,
        rng: random.Random | None = None,
        execution_control: ExecutionControl | None = None,
        constraints: List[Dict[str, Any]] | None = None,
        familiarity_mode: str = "petri",
    ):
        super().__init__()
        if not metrics_list:
            raise ValueError("metrics_list cannot be empty")

        self.log_path = log_path
        self.metrics_list = metrics_list
        self.familiarity_mode = normalize_familiarity_mode(familiarity_mode)
        self.user_constraints = familiarity_constraints(constraints, self.familiarity_mode)
        self.required_metrics = collect_required_metrics(required_metrics or metrics_list, self.user_constraints)
        self.needs_bpmn = needs_bpmn_evaluation(self.familiarity_mode, self.required_metrics)
        self.search_space = search_space
        self.evaluator = evaluator
        self.execution_control = execution_control
        self.use_cache = use_cache
        self.evaluation_cache: Dict[str, Dict[str, Any]] = {}
        self._cache_inflight: Dict[str, threading.Event] = {}
        self._cache_lock = threading.Lock()
        self.on_evaluation = on_evaluation
        self.rng = rng or random.Random()
        self._evaluations_done = 0
        self._eval_lock = threading.Lock()

        self.maximize_metrics = list(maximize_metrics) if maximize_metrics is not None else [True] * len(metrics_list)
        if len(self.maximize_metrics) != len(metrics_list):
            raise ValueError("maximize_metrics must match metrics_list length")

        self.lower_bound = self.search_space.lower_bounds()
        self.upper_bound = self.search_space.upper_bounds()
        self.obj_directions = [self.MINIMIZE] * len(metrics_list)
        self.obj_labels = metrics_list

    def create_solution(self) -> FloatSolution:
        solution = FloatSolution(
            self.lower_bound,
            self.upper_bound,
            self.number_of_objectives(),
            self.number_of_constraints(),
        )
        solution.variables = [
            self.rng.uniform(self.lower_bound[index], self.upper_bound[index])
            for index in range(self.number_of_variables())
        ]
        return solution

    def evaluate(self, solution: FloatSolution) -> FloatSolution:
        self._clear_evaluation_state(solution)
        solution.objectives = [0.0] * self.number_of_objectives()
        solution.constraints = [0.0] * self.number_of_constraints()
        self.raise_if_cancel_requested()

        decoded_pipeline = self.search_space.decode(solution.variables)
        if self.search_space.xes_profile is None:
            decoded_pipeline = repair_pipeline_preprocessing(self.log_path, decoded_pipeline)
        if not self.use_cache:
            return self._evaluate_uncached(solution, decoded_pipeline, None)

        # Only the effective request is relevant: inactive genes and selector
        # values that decode to the same option must share an evaluation.
        cache_key = json.dumps(
            decoded_pipeline,
            sort_keys=True,
            separators=(",", ":"),
            ensure_ascii=True,
            allow_nan=False,
        )
        while True:
            with self._cache_lock:
                cached = self.evaluation_cache.get(cache_key)
                if cached is not None:
                    break
                inflight = self._cache_inflight.get(cache_key)
                if inflight is None:
                    inflight = threading.Event()
                    self._cache_inflight[cache_key] = inflight
                    break
            # Do not hold the lock during a ProM call, or while waiting for one.
            inflight.wait(timeout=0.1)
            self.raise_if_cancel_requested()

        if cached is not None:
            solution.objectives = list(cached["objectives"])
            solution.constraints = list(cached["constraints"])
            solution.attributes["pipeline"] = deepcopy(cached["pipeline"])
            solution.attributes["metrics"] = dict(cached["metrics"])
            solution.attributes["metrics_status"] = cached.get("metrics_status", "computed")
            solution.attributes["objective_metrics"] = dict(cached["objective_metrics"])
            if cached.get("runtime_ms") is not None:
                solution.attributes["runtime_ms"] = cached["runtime_ms"]
            for key in ("evaluation_error", "evaluation_id", "experiment_id", "fingerprint"):
                if cached.get(key):
                    solution.attributes[key] = cached[key]
            if cached.get("model_schema_version") is not None:
                solution.attributes["model_schema_version"] = cached["model_schema_version"]
            if cached.get("is_feasible") is not None:
                solution.attributes["is_feasible"] = cached["is_feasible"]
                solution.attributes["constraint_violations"] = list(cached["constraint_violations"])
                solution.attributes["visible_transition_count"] = cached["visible_transition_count"]
            for key in ("evaluation_policy_version", "model_semantic_sha256", "evaluation_environment", "discovery_metadata", "familiarity"):
                if cached.get(key) is not None:
                    solution.attributes[key] = deepcopy(cached[key])
            self._notify_evaluation(solution, cached, cache_hit=True)
            return solution

        try:
            return self._evaluate_uncached(solution, decoded_pipeline, cache_key)
        finally:
            with self._cache_lock:
                self._cache_inflight.pop(cache_key).set()

    def _evaluate_uncached(
        self,
        solution: FloatSolution,
        decoded_pipeline: Dict[str, Any],
        cache_key: str | None,
    ) -> FloatSolution:
        eval_started_ns = time.perf_counter_ns()
        metrics_status = "computed"
        evaluation_payload = {}
        try:
            evaluation_payload = self.evaluator(self.log_path, decoded_pipeline, self.required_metrics)
            self.raise_if_cancel_requested()
            runtime_ms = int((time.perf_counter_ns() - eval_started_ns) / 1_000_000)
            metric_values = evaluation_payload.get("metrics")
            metrics_status = evaluation_payload.get("metrics_status", "computed")
            evaluation_id = evaluation_payload.get("evaluation_id")
            experiment_id = evaluation_payload.get("experiment_id")
            fingerprint = evaluation_payload.get("fingerprint")
            model_schema_version = evaluation_payload.get("model_schema_version")
            payload_runtime_ms = evaluation_payload.get("runtime_ms")
            if payload_runtime_ms is not None:
                try:
                    runtime_ms = int(payload_runtime_ms)
                except (TypeError, ValueError):
                    pass
            visible_transition_count = evaluation_payload.get("visible_transition_count")
            is_feasible = evaluation_payload.get("is_feasible")
            constraint_violations = evaluation_payload.get("constraint_violations")
            evaluation_error = evaluation_payload.get("evaluation_error") or None
        except (EvaluationTerminationUnconfirmed, ReproducibilityError, EvaluationInfrastructureError) as error:
            if self.execution_control is not None:
                self.execution_control.request_failure(error)
            raise
        except JobCancelled:
            raise
        except Exception as error:  # noqa: BLE001 - We must keep optimization running.
            runtime_ms = int((time.perf_counter_ns() - eval_started_ns) / 1_000_000)
            metric_values = {
                metric_name: (0.0 if maximize else 1.0)
                for metric_name, maximize in zip(self.metrics_list, self.maximize_metrics)
            }
            evaluation_id = None
            experiment_id = None
            fingerprint = None
            model_schema_version = None
            evaluation_error = str(error) or type(error).__name__
            visible_transition_count = None
            is_feasible = None
            constraint_violations = None

        if evaluation_error is None and (type(model_schema_version) is not int or model_schema_version != 3):
            raise ValueError(f"unsupported model_schema_version: {model_schema_version}")
        if not isinstance(metric_values, dict):
            raise ValueError("evaluator returned an invalid metrics payload")
        metric_values = dict(metric_values)
        familiarity = evaluation_payload.get("familiarity")
        bpmn_evaluation = evaluation_payload.get("bpmn_evaluation") or familiarity
        if self.needs_bpmn:
            if not isinstance(bpmn_evaluation, dict) or bpmn_evaluation.get("status") != "computed":
                label = "Yin Yang BPMN" if self.familiarity_mode == "yinyang_bpmn" else "BPMN"
                evaluation_error = evaluation_error or f"Missing or failed {label} evaluation"
            else:
                bpmn_metrics = bpmn_evaluation.get("metrics") or {}
                metric_values.update({f"bpmn_{k}": v for k, v in bpmn_metrics.items()})
                if "cfc" in bpmn_metrics and "cfc_yinyang" not in bpmn_metrics:
                    metric_values["bpmn_cfc_yinyang"] = bpmn_metrics["cfc"]
                if "t" in bpmn_metrics and "flows" not in bpmn_metrics:
                    metric_values["bpmn_flows"] = bpmn_metrics["t"]

        objectives: List[float] = []
        objective_metrics: Dict[str, float] = {}
        for metric_name, maximize in zip(self.metrics_list, self.maximize_metrics):
            fallback = 0.0 if maximize else 1.0
            skipped = metrics_status == "skipped_infeasible"
            if skipped and is_feasible is not False:
                raise ValueError("Only infeasible models can skip metrics")
            raw_value = fallback if skipped else metric_values.get(metric_name)
            try:
                value = float(raw_value)
            except (TypeError, ValueError):
                value = fallback
                if evaluation_error is None:
                    evaluation_error = f"invalid metric value for '{metric_name}': {raw_value!r}"
            else:
                if not math.isfinite(value):
                    value = fallback
                    if evaluation_error is None:
                        evaluation_error = f"non-finite metric value for '{metric_name}': {raw_value!r}"
            if not skipped:
                metric_values[metric_name] = value
            objective_metrics[metric_name] = value
            objectives.append(-value if maximize else value)

        if evaluation_error is None and isinstance(evaluation_payload, dict):
            if metrics_status != 'skipped_infeasible':
                for metric_name in self.required_metrics:
                    try:
                        valid = math.isfinite(float(metric_values.get(metric_name)))
                    except (ValueError, TypeError, OverflowError):
                        valid = False
                    if not valid:
                        evaluation_error = f"missing or non-finite required metric '{metric_name}'"
                        break
        if isinstance(evaluation_payload, dict):
            for key in ("evaluation_policy_version", "model_semantic_sha256", "evaluation_environment", "discovery_metadata", "familiarity"):
                if evaluation_payload.get(key) is not None:
                    solution.attributes[key] = evaluation_payload[key]
        solution.objectives = objectives
        solution.attributes["pipeline"] = decoded_pipeline
        solution.attributes["metrics"] = metric_values
        solution.attributes["metrics_status"] = metrics_status
        solution.attributes["objective_metrics"] = objective_metrics
        solution.attributes["runtime_ms"] = runtime_ms
        if model_schema_version is not None:
            solution.attributes["model_schema_version"] = model_schema_version
            if not isinstance(is_feasible, bool):
                raise ValueError("versioned evaluator response is missing feasibility metadata")

        if isinstance(is_feasible, bool):
            validate_v3_feasibility(visible_transition_count, is_feasible, constraint_violations)
            solution.constraints[0] = 0.0 if is_feasible else -1.0
            solution.attributes["is_feasible"] = is_feasible
            solution.attributes["constraint_violations"] = constraint_violations
            solution.attributes["visible_transition_count"] = visible_transition_count
        else:
            solution.constraints[0] = 0.0
        if evaluation_error is not None:
            # A technical failure cannot compete as an unconstrained candidate,
            # even if the returned net passed the model-quality checks.
            solution.constraints[0] = -1.0
            solution.attributes["evaluation_error"] = evaluation_error
        if self.needs_bpmn and evaluation_error is not None:
            # Technical failure is excluded by constraint[0], not classified BAD.
            solution.constraints[1:] = [0.0] * len(self.user_constraints)
        else:
            solution.constraints[1:] = evaluate_constraints(
                metric_values if evaluation_error is None and
                (self.needs_bpmn or metrics_status != "skipped_infeasible") else {},
                self.user_constraints,
            )
        if evaluation_id:
            solution.attributes["evaluation_id"] = evaluation_id
        if experiment_id:
            solution.attributes["experiment_id"] = experiment_id
        if fingerprint:
            solution.attributes["fingerprint"] = fingerprint
        result = {
            "objectives": objectives,
            "evaluation_policy_version": solution.attributes.get("evaluation_policy_version"),
            "model_semantic_sha256": solution.attributes.get("model_semantic_sha256"),
            "evaluation_environment": solution.attributes.get("evaluation_environment"),
            "discovery_metadata": solution.attributes.get("discovery_metadata"),
            "familiarity": deepcopy(solution.attributes.get("familiarity")),
            "constraints": list(solution.constraints),
            "pipeline": decoded_pipeline,
            "metrics": metric_values,
            "metrics_status": metrics_status,
            "objective_metrics": objective_metrics,
            "runtime_ms": runtime_ms,
            "evaluation_id": evaluation_id,
            "experiment_id": experiment_id,
            "fingerprint": fingerprint,
            "model_schema_version": solution.attributes.get("model_schema_version"),
            "evaluation_error": evaluation_error,
            "is_feasible": solution.attributes.get("is_feasible"),
            "constraint_violations": list(solution.attributes.get("constraint_violations", [])),
            "visible_transition_count": solution.attributes.get("visible_transition_count"),
        }
        if cache_key is not None and evaluation_error is None:
            # Cached graphs and metric dictionaries keep their existing copy policy;
            # the live event still refers to the freshly evaluated objects.
            cached_result = {
                **result, "pipeline": deepcopy(decoded_pipeline),
                "metrics": dict(metric_values), "objective_metrics": dict(objective_metrics),
                "familiarity": deepcopy(result.get("familiarity")),
            }
            with self._cache_lock:
                self.evaluation_cache[cache_key] = cached_result
        self._notify_evaluation(solution, result, cache_hit=False)
        return solution

    def raise_if_cancel_requested(self) -> None:
        if self.execution_control is not None:
            self.execution_control.raise_if_cancel_requested()
        if hasattr(self.evaluator, "raise_if_cancel_requested"):
            self.evaluator.raise_if_cancel_requested()

    @classmethod
    def reevaluated_attributes(cls) -> tuple[str, ...]:
        return cls._EVALUATION_ATTRIBUTE_KEYS

    @classmethod
    def _clear_evaluation_state(cls, solution: FloatSolution) -> None:
        attributes = getattr(solution, "attributes", None)
        if attributes is None:
            return
        for key in cls.reevaluated_attributes():
            attributes.pop(key, None)

    def _notify_evaluation(self, solution: FloatSolution, result: Dict[str, Any], *, cache_hit: bool) -> None:
        if self.on_evaluation is None:
            return
        with self._eval_lock:
            self._evaluations_done += 1
            done = self._evaluations_done
        with self._cache_lock:
            solution_cache_size = len(self.evaluation_cache)
        try:
            self.on_evaluation(
                {
                    "evaluations_done": done,
                    "logical_attempt_id": solution.attributes.get("logical_attempt_id"),
                    "evaluation_policy_version": result.get("evaluation_policy_version"),
                    "model_semantic_sha256": result.get("model_semantic_sha256"),
                    "evaluation_environment": result.get("evaluation_environment"),
                    "discovery_metadata": result.get("discovery_metadata"),
                    "familiarity": result.get("familiarity"),
                    "cache_hit": cache_hit,
                    "has_error": bool(result.get("evaluation_error")),
                    "evaluation_error": result.get("evaluation_error"),
                    "pipeline": result.get("pipeline") or {},
                    "metrics": result.get("metrics") or {},
                    "runtime_ms": 0 if cache_hit else result.get("runtime_ms"),
                    "cached_runtime_ms": result.get("runtime_ms") if cache_hit else None,
                    "evaluation_id": result.get("evaluation_id"),
                    "experiment_id": result.get("experiment_id"),
                    "fingerprint": result.get("fingerprint"),
                    "solution_cache_size": solution_cache_size,
                    "constraints": list(solution.constraints or []),
                    "optimization_feasible": all(value >= 0 for value in (solution.constraints or [])),
                }
            )
        except Exception:
            # Progress callback must never break optimization.
            pass

    def number_of_objectives(self) -> int:
        return len(self.metrics_list)

    def number_of_constraints(self) -> int:
        return 1 + len(self.user_constraints)

    def name(self) -> str:
        return "Pipeline Optimization Problem"
