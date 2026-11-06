"""Versioned Yin Yang BPMN evaluation; original Petri metrics remain untouched."""
from __future__ import annotations

from collections import Counter, OrderedDict
from concurrent.futures import Future
from copy import deepcopy
import hashlib
from importlib.metadata import version
import json
import math
from pathlib import Path
import tempfile
import threading

from constraints import normalize_constraints
from petri import prepare_artifact, validate_graph, _ensure_pm4py_loaded
from yinyang_metrics import branch, cfc, elc_distance_identity

PM4PY_VERSION = "2.7.11.13"
EVALUATOR_VERSION = "yinyang-bpmn-appendix-v1-pm4py-2.7.11.13"
YINYANG_RULE = {"any": [
    {"metric": "elc", "operator": "<=", "value": 137.5},
    {"all": [{"metric": "cfc", "operator": ">", "value": 69},
             {"metric": "transitions", "operator": "<=", "value": 178}]},
]}


def normalize_familiarity_mode(mode="petri"):
    if mode not in ("petri", "yinyang_bpmn"):
        raise ValueError("familiarity_mode must be petri or yinyang_bpmn")
    return mode


def familiarity_constraints(constraints, mode):
    rules = normalize_constraints(constraints)
    if normalize_familiarity_mode(mode) == "yinyang_bpmn":
        rules = normalize_constraints([*rules, deepcopy(YINYANG_RULE)])
    return rules


def compute_bpmn_metrics(net, initial, final):
    """Pure conversion/math kernel, also used to reproduce the frozen study.

    Input compatibility is enforced by YinYangBPMNEvaluator before this kernel.
    No claim of general behavioral equivalence follows from a successful call.
    """
    _ensure_pm4py_loaded()
    import pm4py
    from pm4py.objects.bpmn.obj import BPMN

    if pm4py.__version__ != PM4PY_VERSION:
        raise ValueError(f"Yin Yang requires PM4Py {PM4PY_VERSION}")
    graph = pm4py.convert_to_bpmn(net, initial, final)
    nodes = list(graph.get_nodes())
    ids = {node: i for i, node in enumerate(nodes)}
    flows = [f for f in graph.get_flows() if isinstance(f, BPMN.SequenceFlow)]
    edges = [(ids[f.get_source()], ids[f.get_target()]) for f in flows]
    outgoing = Counter(a for a, _ in edges)
    incoming = Counter(b for _, b in edges)
    gateways = [n for n in nodes if isinstance(n, BPMN.Gateway)]
    corrections = 0
    for n in gateways:
        ni, no = incoming[ids[n]], outgoing[ids[n]]
        direction = n.get_gateway_direction()
        if ((direction == BPMN.Gateway.Direction.CONVERGING and (ni <= 1 or no > 1))
                or (direction == BPMN.Gateway.Direction.DIVERGING and (no <= 1 or ni > 1))):
            # Attribute only: never change topology/types/outdegrees or metric rules.
            n.set_gateway_direction(BPMN.Gateway.Direction.UNSPECIFIED)
            corrections += 1
    expected = Counter(t.label for t in net.transitions if t.label is not None)
    actual = Counter(n.get_name() for n in nodes if isinstance(n, BPMN.Task))
    if expected != actual:
        raise ValueError("BPMN conversion changed visible labels or their multiplicities")
    value, _, _ = elc_distance_identity(list(range(len(nodes))), edges)
    complexity = cfc([(type(n).__name__, outgoing[ids[n]]) for n in gateways])
    if not all(math.isfinite(float(v)) for v in (value, complexity, len(edges))):
        raise ValueError("Non-finite Yin Yang BPMN metrics")
    rule_branch = branch(value, complexity, len(edges))
    return dict(mode="yinyang_bpmn", version=EVALUATOR_VERSION, status="computed",
                metrics={"elc": float(value), "cfc": complexity, "t": len(edges)},
                classification="BAD" if rule_branch == "neither" else "GOOD",
                branch=rule_branch, gateway_direction_corrections=corrections)


class YinYangBPMNEvaluator:
    """Per-job bounded single-flight cache, retaining only small numeric results."""
    def __init__(self, cache_size=512):
        if version("pm4py") != PM4PY_VERSION:
            raise ValueError(f"Yin Yang requires PM4Py {PM4PY_VERSION}")
        if cache_size < 1:
            raise ValueError("cache_size must be positive")
        self.cache_size = cache_size
        self._cache = OrderedDict()
        self._inflight = {}
        self._lock = threading.Lock()

    def evaluate_artifact(self, artifact):
        prepared = prepare_artifact(artifact)
        validate_graph(prepared)
        if len(prepared["final_markings"]) != 1:
            raise ValueError("Yin Yang BPMN cannot represent multiple alternative final markings")
        if any(a["weight"] != 1 for a in prepared["arcs"]):
            raise ValueError("Yin Yang BPMN cannot preserve weighted Petri arcs")
        if sum(e["tokens"] for e in prepared["initial_marking"]) != 1:
            raise ValueError("Yin Yang BPMN requires exactly one initial token")
        if not prepared["final_marking"] or any(e["tokens"] != 1 for e in prepared["final_marking"]):
            raise ValueError("Yin Yang BPMN cannot preserve empty or repeated-token final markings")
        # Validate the actual bytes even on a cache hit: metadata alone is not
        # proof that the PNML parser preserved labels, edges and markings.
        net, initial, final = self._read_original(artifact, prepared)
        # Hash native structure/semantics, never BPMN UUIDs, metrics, or log fitness.
        canonical = {
            "places": sorted(p["id"] for p in prepared["places"]),
            "transitions": sorted((t["id"], t["label"], t["invisible"]) for t in prepared["transitions"]),
            "arcs": sorted((a["source"], a["target"], a["weight"]) for a in prepared["arcs"]),
            "initial": sorted((m["place_id"], m["tokens"]) for m in prepared["initial_marking"]),
            "final": sorted((m["place_id"], m["tokens"]) for m in prepared["final_marking"]),
            "version": EVALUATOR_VERSION,
        }
        key = hashlib.sha256(json.dumps(canonical, sort_keys=True).encode()).hexdigest()
        with self._lock:
            if key in self._cache:
                self._cache.move_to_end(key)
                return deepcopy(self._cache[key])
            future = self._inflight.get(key)
            owner = future is None
            if owner:
                future = self._inflight[key] = Future()
        if not owner:
            return deepcopy(future.result())
        try:
            result = self._compute(net, initial, final)
            result["structure_cache_key"] = key
            with self._lock:
                self._cache[key] = deepcopy(result)
                if len(self._cache) > self.cache_size:
                    self._cache.popitem(last=False)
            future.set_result(result)
            return deepcopy(result)
        except Exception as error:
            future.set_exception(error)
            raise
        finally:
            with self._lock:
                self._inflight.pop(key, None)

    @staticmethod
    def _read_original(artifact, prepared):
        _ensure_pm4py_loaded()
        import pm4py
        with tempfile.TemporaryDirectory(prefix="minersweeper-yinyang-") as directory:
            path = Path(directory) / "original.pnml"
            path.write_text(artifact["pnml"], encoding="utf-8")
            net, initial, final = pm4py.read_pnml(str(path), auto_guess_final_marking=False)
        for marking, field in [(initial, "initial_marking"), (final, "final_marking")]:
            if {p.name: count for p, count in marking.items()} != {e["place_id"]: e["tokens"] for e in prepared[field]}:
                raise ValueError("PM4Py did not preserve original markings")
        if {p.name for p in net.places} != {p["id"] for p in prepared["places"]}:
            raise ValueError("PM4Py did not preserve native places")
        if {t.name: (t.label is None, t.label) for t in net.transitions} != {
                t["id"]: (t["invisible"], None if t["invisible"] else t["label"])
                for t in prepared["transitions"]}:
            raise ValueError("PM4Py did not preserve native visible labels/invisibility")
        if Counter((a.source.name, a.target.name, a.weight) for a in net.arcs) != Counter((a["source"], a["target"], a["weight"]) for a in prepared["arcs"]):
            raise ValueError("PM4Py did not preserve native arcs")
        return net, initial, final

    _compute = staticmethod(compute_bpmn_metrics)


class FamiliarityPipelineEvaluator:
    """Enrich the existing Java response without losing native IDs/validity on errors."""
    def __init__(self, client):
        self.client = client
        self.bpmn = YinYangBPMNEvaluator()

    def __call__(self, log, pipeline, metrics):
        payload = dict(self.client.evaluate_pipeline(log, pipeline, metrics))
        try:
            evaluation_id = payload.get("evaluation_id")
            if not evaluation_id:
                raise ValueError("Yin Yang BPMN requires the original evaluation artifact")
            artifacts = self.client.fetch_artifacts([evaluation_id], include_pnml=True)
            artifact = next((a for a in artifacts if a.get("evaluation_id") == evaluation_id), None)
            if artifact is None:
                raise ValueError("Original PNML artifact is unavailable")
            payload["familiarity"] = self.bpmn.evaluate_artifact(artifact)
        except Exception as error:
            message = f"Yin Yang BPMN evaluation failed: {error}"
            payload["familiarity"] = dict(mode="yinyang_bpmn", version=EVALUATOR_VERSION,
                                           status="error", classification=None, error=message)
            payload["evaluation_error"] = message
        return payload
