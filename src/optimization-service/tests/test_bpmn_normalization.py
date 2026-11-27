"""Regression tests for unified v2 BPMN routing normalization and structural metrics."""
from collections import Counter, deque
import tempfile
import unittest
from unittest.mock import patch

import exploration_fixtures as fixtures
import test_support  # isolates the API database before importing test fixtures
from test_familiarity import QUALITY, client, original

import pm4py
from pm4py.objects.bpmn.obj import BPMN
from pm4py.objects.petri_net import semantics
from pm4py.objects.petri_net.obj import Marking, PetriNet
from pm4py.objects.petri_net.utils.petri_utils import add_arc_from_to

from api.serialization import _build_experiment_export_archive, _serialize_solution
from bpmn_normalization import normalize_converted_bpmn, structural_bpmn_metrics
from familiarity import (
    EVALUATOR_VERSION,
    LEGACY_EVALUATOR_VERSION,
    FamiliarityPipelineEvaluator,
    YinYangBPMNEvaluator,
    compute_bpmn_metrics,
)
from job_store import JobStore
from model_exploration.importing import import_export
from petri import GRAPH_FIELDS, prepare_artifact
from pipeline_space import PipelineSearchSpace
from problem import PipelineOptimizationProblem


def petri(paths, initial="start", final="end"):
    net = PetriNet()
    nodes = {}
    for path in paths:
        for index, name in enumerate(path):
            if name not in nodes:
                if index % 2:
                    node = PetriNet.Transition(name, None if name.startswith("tau") else name)
                    net.transitions.add(node)
                else:
                    node = PetriNet.Place(name)
                    net.places.add(node)
                nodes[name] = node
        for source, target in zip(path, path[1:]):
            if not any(arc.target is nodes[target] for arc in nodes[source].out_arcs):
                add_arc_from_to(nodes[source], nodes[target], net)
    return net, Marking({nodes[initial]: 1}), Marking({nodes[final]: 1})


def complete_traces(model, max_length):
    net, initial, final = model
    queue = deque([(initial, ())])
    seen = set(queue)
    accepted = set()
    while queue:
        marking, trace = queue.popleft()
        if marking == final:
            accepted.add(trace)
        for transition in semantics.enabled_transitions(net, marking):
            prefix = trace if transition.label is None else (*trace, transition.label)
            if len(prefix) <= max_length:
                successor = semantics.execute(transition, net, marking), prefix
                if successor not in seen:
                    seen.add(successor)
                    queue.append(successor)
    return accepted


class RoutingNormalizationTest(unittest.TestCase):
    def test_inductive_loop_splits_mixed_place_and_preserves_bounded_language(self):
        model = petri([("start", "A", "route", "C", "end"), ("route", "B", "route")])
        legacy = compute_bpmn_metrics(*model, normalize=False)
        normalized = compute_bpmn_metrics(*model)
        self.assertEqual(LEGACY_EVALUATOR_VERSION, legacy["version"])
        self.assertEqual(32 / 6, legacy["metrics"]["elc"])
        self.assertEqual(1, legacy["metrics"]["cfc"])
        self.assertEqual(6, legacy["metrics"]["t"])
        self.assertEqual(1, legacy["metrics"]["mixed_gateways"])
        self.assertEqual("GOOD", legacy["classification"])

        self.assertEqual(EVALUATOR_VERSION, normalized["version"])
        self.assertEqual("GOOD", normalized["classification"])
        self.assertEqual({"mixed_gateways_split": 1, "trivial_gateways_removed": 0}, normalized["normalization"])
        self.assertEqual(0, normalized["metrics"]["mixed_gateways"])
        self.assertEqual(3, normalized["metrics"]["mgd"])
        self.assertEqual(3, normalized["metrics"]["agd"])
        self.assertEqual(2, normalized["metrics"]["cfc_cardoso"])
        self.assertEqual(7, normalized["metrics"]["nodes"])
        self.assertEqual(3, normalized["metrics"]["tasks"])
        self.assertEqual(7, normalized["metrics"]["t"])
        self.assertEqual(7, normalized["metrics"]["flows"])

        graph = pm4py.convert_to_bpmn(*model)
        normalize_converted_bpmn(graph)
        expected = {("A",) + ("B",) * repeats + ("C",) for repeats in range(4)}
        self.assertEqual(expected, complete_traces(model, 5))
        self.assertEqual(expected, complete_traces(pm4py.convert_to_petri_net(graph), 5))

    def test_tau_separates_heuristics_style_join_then_split(self):
        model = petri([
            ("start", "A", "merge", "tau_route", "split", "C", "end"),
            ("start", "B", "merge"), ("split", "D", "end"),
        ])
        graph = pm4py.convert_to_bpmn(*model)
        expected = {("A", "C"), ("A", "D"), ("B", "C"), ("B", "D")}
        self.assertEqual(expected, complete_traces(pm4py.convert_to_petri_net(graph), 2))
        before = structural_bpmn_metrics(graph)
        self.assertEqual(0, before["mixed_gateways"])
        self.assertEqual(4, before["gateways"])
        self.assertEqual({"mixed_gateways_split": 0, "trivial_gateways_removed": 0},
                         normalize_converted_bpmn(graph))
        self.assertEqual(before, structural_bpmn_metrics(graph))
        self.assertEqual(expected, complete_traces(pm4py.convert_to_petri_net(graph), 2))

    def test_silent_and_join_split_direction_and_concurrency(self):
        model = petri([
            ("start", "tau_fork", "a_in", "A", "a_out", "tau_mixed", "c_in", "C", "c_out", "tau_join", "end"),
            ("start", "tau_fork", "b_in", "B", "b_out", "tau_mixed", "d_in", "D", "d_out", "tau_join", "end"),
        ])
        legacy = compute_bpmn_metrics(*model, normalize=False)
        graph = pm4py.convert_to_bpmn(*model)
        self.assertEqual(1, legacy["gateway_direction_corrections"])
        self.assertEqual(1, structural_bpmn_metrics(graph)["mixed_gateways"])
        self.assertEqual(2, structural_bpmn_metrics(graph)["cfc_cardoso"])
        normalize_converted_bpmn(graph)
        direction = BPMN.Gateway.Direction
        counts = Counter(node.get_gateway_direction() for node in graph.get_nodes()
                         if isinstance(node, BPMN.ParallelGateway))
        self.assertEqual({direction.CONVERGING: 2, direction.DIVERGING: 2}, counts)
        after = structural_bpmn_metrics(graph)
        self.assertEqual(0, after["mixed_gateways"])
        self.assertEqual(0, after["split_join_violations"])
        self.assertEqual(2, after["cfc_cardoso"])
        self.assertEqual(0, after["gm"])
        expected = {("A", "B", "C", "D"), ("A", "B", "D", "C"),
                    ("B", "A", "C", "D"), ("B", "A", "D", "C")}
        self.assertEqual(expected, complete_traces(model, 4))
        self.assertEqual(expected, complete_traces(pm4py.convert_to_petri_net(graph), 4))

    def test_parallel_flows_and_gateway_self_loop_survive_rewrite(self):
        graph = BPMN()
        mixed, trivial = BPMN.ExclusiveGateway(id="mixed"), BPMN.ParallelGateway(id="trivial")
        start, task = BPMN.StartEvent(), BPMN.Task(name="A")
        for source, target in ((start, mixed), (mixed, mixed), (mixed, task), (mixed, task),
                               (mixed, trivial), (trivial, task)):
            graph.add_flow(BPMN.SequenceFlow(source, target))
        self.assertEqual({"mixed_gateways_split": 1, "trivial_gateways_removed": 1},
                         normalize_converted_bpmn(graph))
        split = next(node for node in graph.get_nodes() if node.get_id() == "mixed-split")
        self.assertEqual(Counter({task: 3, mixed: 1}),
                         Counter(flow.get_target() for flow in split.get_out_arcs()))
        self.assertEqual(len(graph.get_flows()), graph.get_graph().number_of_edges())
        self.assertEqual({flow.get_id() for flow in graph.get_flows()},
                         {data["id"] for _, _, data in graph.get_graph().edges(data=True)})
        summary = structural_bpmn_metrics(graph)
        self.assertEqual(4, summary["cfc_cardoso"])
        self.assertEqual(2, summary["gm"])
        self.assertEqual({"mixed_gateways_split": 0, "trivial_gateways_removed": 0},
                         normalize_converted_bpmn(graph))
        self.assertEqual(summary, structural_bpmn_metrics(graph))

    def test_boundary_connectors_are_retained_and_flagged(self):
        model = petri([("start", "A", "end"), ("unmarked", "B", "end")])
        result = compute_bpmn_metrics(*model)
        self.assertEqual(0, result["metrics"]["mixed_gateways"])
        self.assertEqual(1, result["metrics"]["split_join_violations"])
        self.assertEqual(0, result["normalization"]["trivial_gateways_removed"])

    def test_isolated_silent_cycle_rejected_before_pm4py_reduction(self):
        model = petri([("start", "A", "end"), ("island", "tau_island", "island")])
        with patch("pm4py.convert_to_bpmn") as convert:
            with self.assertRaisesRegex(ValueError, "isolated silent routing cycle"):
                compute_bpmn_metrics(*model)
            convert.assert_not_called()

    def test_v2_and_legacy_v1_evaluators_use_distinct_cache_keys(self):
        artifact = original()
        v2 = YinYangBPMNEvaluator(normalize=True).evaluate_artifact(artifact)
        v1 = YinYangBPMNEvaluator(normalize=False).evaluate_artifact(artifact)
        self.assertEqual(EVALUATOR_VERSION, v2["version"])
        self.assertEqual(LEGACY_EVALUATOR_VERSION, v1["version"])
        self.assertNotEqual(v1["structure_cache_key"], v2["structure_cache_key"])

    def test_explicit_bpmn_and_petri_constraints_coexist_and_survive_export_import(self):
        artifact = original()
        transport = client(artifact)
        constraints = [
            {"metric": "bpmn_nodes", "operator": "<=", "value": 4},
            {"metric": "elc", "operator": ">=", "value": 200},
        ]
        pipeline = PipelineOptimizationProblem(
            "dummy.xes", list(QUALITY), list(QUALITY),
            PipelineSearchSpace(excluded_miners=("split",)),
            FamiliarityPipelineEvaluator(transport, familiarity_mode="yinyang_bpmn"),
            familiarity_mode="yinyang_bpmn", constraints=constraints,
        )
        evaluated = pipeline.evaluate(pipeline.create_solution())
        self.assertEqual([0.0, 0.0, 0.0], evaluated.constraints[:3])
        self.assertGreater(evaluated.constraints[3], 0.0)
        self.assertEqual([-value for value in QUALITY.values()], evaluated.objectives)
        self.assertEqual(200, evaluated.attributes["metrics"]["elc"])
        self.assertEqual(4, evaluated.attributes["metrics"]["bpmn_nodes"])
        self.assertEqual(list(QUALITY) + ["elc"], transport.evaluate_pipeline.call_args.args[2])

        serialized = _serialize_solution(evaluated, {"e-1"})
        prepared = prepare_artifact(artifact)
        row = {
            **fixtures.source(1), **serialized, **{field: prepared[field] for field in GRAPH_FIELDS},
            "original_pnml": prepared["original_pnml"], "original_metadata": prepared["original_metadata"],
        }
        with tempfile.TemporaryDirectory() as directory:
            store = JobStore("sqlite:///" + directory + "/test.db")
            self.addCleanup(store.engine.dispose)
            experiment = {**fixtures.data(), "constraints": pipeline.user_constraints,
                          "optimizer_config": {"familiarity_mode": "yinyang_bpmn"}}
            store.save_completed_experiment(experiment, [row])
            experiment_id = experiment["experiment_id"]
            archive, _ = _build_experiment_export_archive(
                store.get_experiment(experiment_id), store.get_experiment_solutions(experiment_id),
                [], store.get_original_artifacts(experiment_id),
            )
            imported = import_export(store, archive)
            self.assertEqual(pipeline.user_constraints, store.get_experiment(imported)["constraints"])
            self.assertEqual(serialized["familiarity"], store.get_experiment_solutions(imported)[0]["familiarity"])


if __name__ == "__main__":
    unittest.main()
