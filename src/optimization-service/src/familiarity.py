"""Versioned normalized BPMN evaluation; original Petri metrics remain untouched."""
from __future__ import annotations

from collections import Counter, OrderedDict
from concurrent.futures import Future
from copy import deepcopy
import hashlib
from importlib.metadata import version
import json
import math
from io import BytesIO
import threading

from bpmn_normalization import (
    normalize_converted_bpmn,
    reject_silent_routing_cycles,
    sequence_graph,
    structural_metrics_from_sequence,
)
from constraints import (
    contains_bpmn_metrics,
    normalize_constraints,
    split_required_metrics,
)
from petri import _ensure_pm4py_loaded, prepare_artifact, validate_graph
from yinyang_metrics import branch, cfc, elc_distance_identity


PM4PY_VERSION = "2.7.11.13"
EVALUATOR_VERSION = "yinyang-bpmn-appendix-v2-normalized-pm4py-2.7.11.13"
LEGACY_EVALUATOR_VERSION = "yinyang-bpmn-appendix-v1-pm4py-2.7.11.13"

YINYANG_RULE = {"any": [
    {"metric": "bpmn_elc", "operator": "<=", "value": 137.5},
    {"all": [{"metric": "bpmn_cfc_yinyang", "operator": ">", "value": 69},
             {"metric": "bpmn_flows", "operator": "<=", "value": 178}]},
]}

LEGACY_YINYANG_RULE = {"any": [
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


def needs_bpmn_evaluation(familiarity_mode, required_metrics):
    return (
        normalize_familiarity_mode(familiarity_mode) == "yinyang_bpmn"
        or contains_bpmn_metrics(required_metrics)
    )


def compute_bpmn_metrics(net, initial, final, *, normalize=True, compute_elc=True):
    """Pure conversion/math kernel, supporting normalized v2 (default) and legacy v1 replay.

    Input compatibility is enforced by YinYangBPMNEvaluator before this kernel.
    No claim of general behavioral equivalence follows from a successful call.
    """
    _ensure_pm4py_loaded()
    import pm4py
    from pm4py.objects.bpmn.obj import BPMN

    if pm4py.__version__ != PM4PY_VERSION:
        raise ValueError(f"Yin Yang requires PM4Py {PM4PY_VERSION}")
    if normalize:
        reject_silent_routing_cycles(net, initial, final)
    graph = pm4py.convert_to_bpmn(net, initial, final)

    expected = Counter(t.label for t in net.transitions if t.label is not None)
    actual_before = Counter(n.get_name() for n in graph.get_nodes() if isinstance(n, BPMN.Task))
    if expected != actual_before:
        raise ValueError("BPMN conversion changed visible labels or their multiplicities")

    normalization_stats = None
    corrections = 0
    if normalize:
        normalization_stats = normalize_converted_bpmn(graph)
        actual_after = Counter(n.get_name() for n in graph.get_nodes() if isinstance(n, BPMN.Task))
        if expected != actual_after:
            raise ValueError("BPMN normalization changed visible labels or their multiplicities")

    sequence = sequence_graph(graph)
    nodes, ids, edges, incoming, outgoing, gateways = sequence

    if not normalize:
        for n in gateways:
            ni, no = incoming[ids[n]], outgoing[ids[n]]
            direction = n.get_gateway_direction()
            if ((direction == BPMN.Gateway.Direction.CONVERGING and (ni <= 1 or no > 1))
                    or (direction == BPMN.Gateway.Direction.DIVERGING and (no <= 1 or ni > 1))):
                # Attribute only: never change topology/types/outdegrees or metric rules.
                n.set_gateway_direction(BPMN.Gateway.Direction.UNSPECIFIED)
                corrections += 1

    complexity = cfc([(type(n).__name__, outgoing[ids[n]]) for n in gateways])
    structural = structural_metrics_from_sequence(*sequence)
    elc_fraction = None
    elc_float = None
    if compute_elc:
        elc_fraction, _, _ = elc_distance_identity(range(len(nodes)), edges)
        elc_float = float(elc_fraction)

    metrics = {
        **structural,
        "cfc": complexity,
        "cfc_yinyang": complexity,
        "t": len(edges),
        "flows": len(edges),
    }
    if elc_float is not None:
        metrics["elc"] = elc_float

    if not all(math.isfinite(float(v)) for v in metrics.values()):
        raise ValueError("Non-finite BPMN metrics")

    rule_branch = branch(elc_fraction, complexity, len(edges)) if elc_fraction is not None else None
    result = dict(
        mode="yinyang_bpmn",
        version=EVALUATOR_VERSION if normalize else LEGACY_EVALUATOR_VERSION,
        status="computed",
        metrics=metrics,
        classification=("BAD" if rule_branch == "neither" else "GOOD") if rule_branch is not None else None,
        branch=rule_branch,
        gateway_direction_corrections=corrections,
    )
    if normalization_stats is not None:
        result["normalization"] = normalization_stats
    return result


class YinYangBPMNEvaluator:
    """Per-job bounded single-flight cache, retaining only small numeric results."""

    def __init__(self, cache_size=512, *, normalize=True):
        if version("pm4py") != PM4PY_VERSION:
            raise ValueError(f"Yin Yang requires PM4Py {PM4PY_VERSION}")
        if cache_size < 1:
            raise ValueError("cache_size must be positive")
        self.cache_size = cache_size
        self.normalize = bool(normalize)
        self._cache = OrderedDict()
        self._inflight = {}
        self._lock = threading.Lock()

    @property
    def evaluator_version(self):
        return EVALUATOR_VERSION if self.normalize else LEGACY_EVALUATOR_VERSION

    def evaluate_artifact(self, artifact, *, compute_elc=True):
        prepared = prepare_artifact(artifact)
        validate_graph(prepared)
        if len(prepared["final_markings"]) != 1:
            raise ValueError("Yin Yang BPMN cannot represent multiple alternative final markings")
        if any(a["weight"] != 1 for a in prepared["arcs"]):
            raise ValueError("Yin Yang BPMN cannot preserve weighted Petri arcs")
        if sum(e["tokens"] for e in prepared["initial_marking"]) != 1:
            raise ValueError("Yin Yang BPMN requires exactly one initial token")
        if sum(e["tokens"] for e in prepared["final_marking"]) != 1:
            raise ValueError("Yin Yang BPMN requires exactly one final token in a single place")
        # Hash native structure/semantics, never BPMN UUIDs, metrics, or log fitness.
        canonical = {
            "places": sorted(p["id"] for p in prepared["places"]),
            "transitions": sorted((t["id"], t["label"], t["invisible"]) for t in prepared["transitions"]),
            "arcs": sorted((a["source"], a["target"], a["weight"]) for a in prepared["arcs"]),
            "initial": sorted((m["place_id"], m["tokens"]) for m in prepared["initial_marking"]),
            "final": sorted((m["place_id"], m["tokens"]) for m in prepared["final_marking"]),
            "version": self.evaluator_version,
            "compute_elc": bool(compute_elc),
        }
        key = hashlib.sha256(json.dumps(canonical, sort_keys=True).encode()).hexdigest()
        # Bind validation to both the prepared semantics and exact bytes.
        # A structure hit alone cannot authorize a different PNML document.
        pnml = prepared["original_pnml"].encode("utf-8")
        digest = hashlib.sha256(pnml).digest()
        with self._lock:
            cached = self._cache.get(key)
            if cached and digest == cached[0]:
                self._cache.move_to_end(key)
                return deepcopy(cached[1])
        net, initial, final = self._read_original(pnml, prepared)
        with self._lock:
            if key in self._cache:
                self._cache.move_to_end(key)
                result = self._cache[key][1]
                self._cache[key] = (digest, result)
                return deepcopy(result)
            future = self._inflight.get(key)
            owner = future is None
            if owner:
                future = self._inflight[key] = Future()
        if not owner:
            return deepcopy(future.result())
        try:
            result = self._compute(net, initial, final, normalize=self.normalize, compute_elc=compute_elc)
            result["structure_cache_key"] = key
            with self._lock:
                self._cache[key] = (digest, result)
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
    def _read_original(pnml, prepared):
        _ensure_pm4py_loaded()
        from lxml import etree, objectify
        from pm4py.objects.petri_net.importer.variants.pnml import import_net_from_xml_object
        from pm4py.util.constants import DEFAULT_ENCODING

        # Mirror the pinned PM4Py file importer, including its encoding override.
        parser = etree.XMLParser(remove_comments=True, encoding=DEFAULT_ENCODING)
        root = objectify.parse(BytesIO(pnml), parser=parser).getroot()
        net, initial, final = import_net_from_xml_object(
            root, parameters={"auto_guess_final_marking": False, "encoding": DEFAULT_ENCODING}
        )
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
    """Enrich the existing Java response with normalized BPMN metrics without shadowing Petri metrics."""

    def __init__(self, client, *, familiarity_mode="yinyang_bpmn", compute_elc=True):
        self.client = client
        self.familiarity_mode = normalize_familiarity_mode(familiarity_mode)
        self.compute_elc = bool(compute_elc) or self.familiarity_mode == "yinyang_bpmn"
        self.bpmn = YinYangBPMNEvaluator(normalize=True)

    def __call__(self, log, pipeline, metrics):
        petri_metrics, bpmn_requested = split_required_metrics(metrics)
        payload = dict(self.client.evaluate_pipeline(log, pipeline, petri_metrics))
        want_elc = self.compute_elc or ("bpmn_elc" in bpmn_requested)
        try:
            evaluation_id = payload.get("evaluation_id")
            if not evaluation_id:
                raise ValueError("BPMN evaluation requires the original evaluation artifact")
            artifacts = self.client.fetch_artifacts([evaluation_id], include_pnml=True)
            artifact = next((a for a in artifacts if a.get("evaluation_id") == evaluation_id), None)
            if artifact is None:
                raise ValueError("Original PNML artifact is unavailable")
            bpmn_result = self.bpmn.evaluate_artifact(artifact, compute_elc=want_elc)
            payload["bpmn_evaluation"] = bpmn_result
            if self.familiarity_mode == "yinyang_bpmn":
                payload["familiarity"] = bpmn_result
        except Exception as error:
            prefix = "Yin Yang BPMN" if self.familiarity_mode == "yinyang_bpmn" else "BPMN"
            message = f"{prefix} evaluation failed: {error}"
            failed = dict(
                mode=self.familiarity_mode,
                version=self.bpmn.evaluator_version,
                status="error",
                classification=None,
                error=message,
            )
            payload["bpmn_evaluation"] = failed
            if self.familiarity_mode == "yinyang_bpmn":
                payload["familiarity"] = failed
            payload["evaluation_error"] = message
        return payload
