import test_support
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
import csv
import io
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock, patch
import zipfile

import exploration_fixtures as fixtures
from familiarity import (EVALUATOR_VERSION, FamiliarityPipelineEvaluator, YINYANG_RULE,
                         YinYangBPMNEvaluator, familiarity_constraints)
from petri import GRAPH_FIELDS, prepare_artifact, _build_petri_net_from_payload, _marking_from_payload
from pipeline_space import PipelineSearchSpace
from problem import PipelineOptimizationProblem
from api.serialization import _serialize_solution, _build_experiment_export_archive
from api.manager import OptimizationJobManager
from model_exploration.importing import import_export
from job_store import JobStore
from pareto import feasible_non_dominated
from yinyang_metrics import branch


QUALITY = dict(fitness=.9, precision=.8, simplicity=.7, generalisation=.6)


def original(row=None):
    """Test fixture with actual PM4Py-readable PNML, labels and native markings."""
    import pm4py
    row = row or fixtures.source(1)
    net, places = _build_petri_net_from_payload(row['places'], row['transitions'], row['arcs'])
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / 'original.pnml'
        pm4py.write_pnml(net, _marking_from_payload(row['initial_marking'], places),
                         _marking_from_payload(row['final_marking'], places), str(path))
        pnml = path.read_text()
    return {**deepcopy(row['original_metadata']), 'pnml': pnml}


def client(artifact):
    instance = Mock()
    instance.evaluate_pipeline.return_value = test_support.evaluation_result(
        {**QUALITY, 'elc': 200., 'cfc': 2., 'transitions': 10.},
        evaluation_id=artifact['evaluation_id'], visible_transition_count=artifact['visible_transition_count'])
    instance.fetch_artifacts.return_value = [artifact]
    return instance


def problem(evaluator, events=None, mode='yinyang_bpmn'):
    return PipelineOptimizationProblem('dummy.xes', list(QUALITY), list(QUALITY),
        PipelineSearchSpace(excluded_miners=('split',)), evaluator, familiarity_mode=mode,
        on_evaluation=events.append if events is not None else None)


class FamiliarityTest(unittest.TestCase):
    def test_real_conversion_constraints_keep_quality_and_historical_metrics(self):
        artifact = original()
        transport = client(artifact)
        events = []
        p = problem(FamiliarityPipelineEvaluator(transport), events)
        first = p.evaluate(p.create_solution())
        self.assertEqual([-v for v in QUALITY.values()], first.objectives)
        self.assertEqual([0.], first.constraints[:1])
        self.assertGreater(first.constraints[1], 0)
        self.assertEqual('GOOD', first.attributes['familiarity']['classification'])
        self.assertEqual(3, first.attributes['familiarity']['metrics']['t'])
        self.assertEqual(200., first.attributes['metrics']['elc'])
        self.assertEqual(3, first.attributes['metrics']['bpmn_t'])
        self.assertEqual([first], feasible_non_dominated([first]))
        self.assertEqual(EVALUATOR_VERSION, events[0]['familiarity']['version'])
        second = p.evaluate(deepcopy(first))
        self.assertEqual(first.attributes['familiarity'], second.attributes['familiarity'])
        second.attributes['familiarity']['metrics']['t'] = -1
        third = p.evaluate(deepcopy(first))
        self.assertEqual(3, third.attributes['familiarity']['metrics']['t'])
        transport.evaluate_pipeline.assert_called_once()
        self.assertEqual(list(QUALITY), transport.evaluate_pipeline.call_args.args[2])
        self.assertEqual(2, p.number_of_constraints())
        self.assertEqual(list(QUALITY) + ['bpmn_elc', 'bpmn_cfc_yinyang', 'bpmn_flows'], p.required_metrics)

    def test_petri_constraints_are_not_shadowed_by_yinyang_bpmn(self):
        artifact = original()
        transport = client(artifact)
        constraints = [
            {'metric': 'elc', 'operator': '>=', 'value': 200},
            {'metric': 'transitions', 'operator': '>=', 'value': 10},
        ]
        p = PipelineOptimizationProblem(
            'dummy.xes', list(QUALITY), list(QUALITY),
            PipelineSearchSpace(excluded_miners=('split',)),
            FamiliarityPipelineEvaluator(transport),
            familiarity_mode='yinyang_bpmn',
            constraints=constraints,
        )
        result = p.evaluate(p.create_solution())
        self.assertEqual(4, p.number_of_constraints())
        self.assertEqual(0., result.constraints[0])
        self.assertEqual(0., result.constraints[1])
        self.assertEqual(0., result.constraints[2])
        self.assertGreater(result.constraints[3], 0)
        self.assertEqual(200., result.attributes['metrics']['elc'])
        self.assertEqual(10., result.attributes['metrics']['transitions'])
        self.assertLess(result.attributes['metrics']['bpmn_elc'], 10.)
        self.assertEqual(3, result.attributes['metrics']['bpmn_flows'])
        self.assertEqual(list(QUALITY) + ['elc', 'transitions'], transport.evaluate_pipeline.call_args.args[2])

    def test_explicit_bpmn_constraints_and_observations_work_in_petri_mode(self):
        artifact = original()
        transport = client(artifact)
        constraints = [
            {'metric': 'bpmn_nodes', 'operator': '<=', 'value': 4},
            {'metric': 'bpmn_mgd', 'operator': '<=', 'value': 5},
        ]
        p = PipelineOptimizationProblem(
            'dummy.xes', list(QUALITY), list(QUALITY),
            PipelineSearchSpace(excluded_miners=('split',)),
            FamiliarityPipelineEvaluator(transport, familiarity_mode='petri', compute_elc=False),
            familiarity_mode='petri',
            constraints=constraints,
        )
        result = p.evaluate(p.create_solution())
        self.assertEqual([0., 0., 5.], result.constraints)
        self.assertEqual(4, result.attributes['metrics']['bpmn_nodes'])
        self.assertEqual(0, result.attributes['metrics']['bpmn_mgd'])
        self.assertNotIn('familiarity', result.attributes)
        self.assertNotIn('bpmn_elc', result.attributes['metrics'])
        self.assertEqual(list(QUALITY), transport.evaluate_pipeline.call_args.args[2])
        with patch('api.manager.threading.Thread'), tempfile.TemporaryDirectory() as directory:
            manager = OptimizationJobManager('http://unused', 'sqlite:///' + directory + '/test.db', 10)
            self.addCleanup(manager.job_store.engine.dispose)
            job = manager.submit({
                'log_path': 'dummy.xes',
                'familiarity_mode': 'petri',
                'constraints': constraints,
                'observation_metrics': ['bpmn_nodes', 'bpmn_mgd'],
            })
            self.assertEqual(constraints, job['request']['constraints'])
            self.assertEqual(['bpmn_nodes', 'bpmn_mgd'], job['request']['observation_metrics'])
            with self.assertRaisesRegex(ValueError, 'unsupported metric: bpmn_nodes'):
                manager.submit({'log_path': 'dummy.xes', 'metrics': ['fitness', 'bpmn_nodes']})

    def test_bad_is_a_numeric_constraint_not_a_technical_error(self):
        evaluate = FamiliarityPipelineEvaluator(client(original()))
        with patch.object(evaluate.bpmn, 'evaluate_artifact', return_value=dict(
                mode='yinyang_bpmn', version=EVALUATOR_VERSION, status='computed',
                classification='BAD', metrics={'elc': 151., 'cfc': 0., 't': 200}, branch='neither')):
            p = problem(evaluate)
            result = p.evaluate(p.create_solution())
        self.assertTrue(result.attributes['is_feasible'])
        self.assertNotIn('evaluation_error', result.attributes)
        self.assertEqual(0., result.constraints[0])
        self.assertAlmostEqual((137.5-151)/137.5, result.constraints[1])
        self.assertEqual([], feasible_non_dominated([result]))
        self.assertEqual('BAD', result.attributes['familiarity']['classification'])

    def test_conversion_error_never_becomes_bad_or_loses_native_artifact(self):
        transport = client(original())
        evaluate = FamiliarityPipelineEvaluator(transport)
        with patch.object(evaluate.bpmn, 'evaluate_artifact', side_effect=ValueError('conversion failed')):
            p = problem(evaluate)
            result = p.evaluate(p.create_solution())
        self.assertTrue(result.attributes['is_feasible'])
        self.assertEqual('e-1', result.attributes['evaluation_id'])
        self.assertEqual([-1., 0.], result.constraints)
        self.assertEqual('error', result.attributes['familiarity']['status'])
        self.assertIsNone(result.attributes['familiarity']['classification'])
        self.assertIn('conversion failed', result.attributes['evaluation_error'])
        self.assertEqual([], feasible_non_dominated([result]))
        self.assertFalse(p.evaluation_cache)

    def test_all_threshold_boundaries_reach_the_existing_or_margins(self):
        for e, c, t, good in [(137.5, 0, 999, True), (137.50001, 69, 178, False),
                               (200, 70, 178, True), (200, 70, 179, False)]:
            with self.subTest(elc=e, cfc=c, t=t):
                evaluate = FamiliarityPipelineEvaluator(client(original()))
                result = dict(mode='yinyang_bpmn', version=EVALUATOR_VERSION, status='computed',
                              classification='GOOD' if good else 'BAD', metrics={'elc':e,'cfc':c,'t':t},
                              branch=branch(e,c,t))
                with patch.object(evaluate.bpmn, 'evaluate_artifact', return_value=result):
                    p = problem(evaluate)
                    evaluated = p.evaluate(p.create_solution())
                self.assertEqual(good, evaluated.constraints[1] >= 0)
                self.assertEqual([-v for v in QUALITY.values()], evaluated.objectives)

    def test_native_invalid_can_be_familiar_without_becoming_eligible(self):
        artifact = original()
        artifact.update(is_feasible=False, constraint_violations=['FINAL_NOT_REACHABLE'])
        transport = client(artifact)
        transport.evaluate_pipeline.return_value.update(metrics={}, metrics_status='skipped_infeasible',
            is_feasible=False, constraint_violations=['FINAL_NOT_REACHABLE'])
        p = problem(FamiliarityPipelineEvaluator(transport))
        result = p.evaluate(p.create_solution())
        self.assertFalse(result.attributes['is_feasible'])
        self.assertEqual('GOOD', result.attributes['familiarity']['classification'])
        self.assertEqual(-1., result.constraints[0])
        self.assertGreater(result.constraints[1], 0)
        self.assertNotIn('evaluation_error', result.attributes)
        self.assertEqual([], feasible_non_dominated([result]))

    def test_cached_validation_binds_pnml_bytes_and_semantics(self):
        evaluator = YinYangBPMNEvaluator()
        artifact = original()
        first = evaluator.evaluate_artifact(artifact)
        with patch.object(evaluator, "_read_original", wraps=evaluator._read_original) as parse:
            self.assertEqual(first, evaluator.evaluate_artifact(deepcopy(artifact)))
            parse.assert_not_called()
            other = original(fixtures.source(1, labels=("X", "B")))
            for changed in (dict(artifact, pnml=other["pnml"]), dict(artifact, transitions=other["transitions"])):
                with self.assertRaisesRegex(ValueError, "visible labels"):
                    evaluator.evaluate_artifact(changed)
            self.assertEqual(2, parse.call_count)
            self.assertEqual(first, evaluator.evaluate_artifact(dict(artifact, pnml=artifact["pnml"] + " ")))
            self.assertEqual(3, parse.call_count)

    def test_cache_key_includes_evaluator_version_and_version_is_pinned(self):
        with patch('familiarity.version', return_value='0'):
            with self.assertRaisesRegex(ValueError, '2.7.11.13'):
                YinYangBPMNEvaluator()
        artifact = original()
        evaluator = YinYangBPMNEvaluator()
        first = evaluator.evaluate_artifact(artifact)
        with patch('familiarity.EVALUATOR_VERSION', 'next-policy'):
            second = evaluator.evaluate_artifact(artifact)
        self.assertNotEqual(first['structure_cache_key'], second['structure_cache_key'])

    def test_missing_artifact_and_marking_mismatch_are_technical_errors(self):
        artifact = original()
        for artifacts in ([], [{**artifact, 'initial_marking': [{'place_id':'p1', 'tokens':1}]}]):
            with self.subTest(artifacts=bool(artifacts)):
                transport = client(artifact)
                transport.fetch_artifacts.return_value = artifacts
                result = FamiliarityPipelineEvaluator(transport)('log', {}, list(QUALITY))
                self.assertEqual('error', result['familiarity']['status'])
                self.assertIsNone(result['familiarity']['classification'])

    def test_incompatible_inputs_are_rejected_before_conversion(self):
        weighted = original(fixtures.source(1, weight=2))
        repeated_initial = original()
        repeated_initial['initial_marking'][0]['tokens'] = 2
        repeated_final = original(fixtures.source(1, finals=[[{'place_id':'p2','tokens':2}]]))
        multi_place_final = original(fixtures.source(1, finals=[[{'place_id':'p1','tokens':1}, {'place_id':'p2','tokens':1}]]))
        multiple = original(fixtures.source(1, finals=[[{'place_id':'p2','tokens':1}], [{'place_id':'p1','tokens':1}]]))
        evaluator = YinYangBPMNEvaluator()
        for artifact in [weighted, repeated_initial, repeated_final, multi_place_final, multiple]:
            with self.subTest(markings=artifact['final_markings']), patch.object(evaluator, '_compute') as compute:
                with self.assertRaises(ValueError):
                    evaluator.evaluate_artifact(artifact)
                compute.assert_not_called()

    def test_structure_cache_is_single_flight_isolated_and_bounded(self):
        artifact = original()
        evaluator = YinYangBPMNEvaluator(cache_size=1)
        barrier = threading.Barrier(4)
        real = evaluator._compute
        def compute(*args, **kwargs):
            time.sleep(.02)
            return real(*args, **kwargs)
        def run(_):
            barrier.wait()
            return evaluator.evaluate_artifact(deepcopy(artifact))
        with patch.object(evaluator, '_compute', side_effect=compute) as called, ThreadPoolExecutor(4) as pool:
            results = list(pool.map(run, range(4)))
        self.assertEqual(1, called.call_count)
        self.assertTrue(all(r == results[0] for r in results))
        results[0]['metrics']['t'] = -1
        self.assertEqual(3, evaluator.evaluate_artifact(artifact)['metrics']['t'])
        original_key = results[1]['structure_cache_key']
        different = original(fixtures.source(2, labels=('A','C')))
        self.assertNotEqual(original_key, evaluator.evaluate_artifact(different)['structure_cache_key'])
        self.assertEqual(1, len(evaluator._cache))
        with patch.object(evaluator, '_compute', side_effect=ValueError('retry')):
            for _ in range(2):
                with self.assertRaisesRegex(ValueError, 'retry'):
                    evaluator.evaluate_artifact(artifact)
        self.assertFalse(evaluator._inflight)

    def test_api_adds_fixed_rule_once_and_legacy_is_unchanged(self):
        self.assertEqual([YINYANG_RULE], familiarity_constraints([YINYANG_RULE], 'yinyang_bpmn'))
        with patch('api.manager.threading.Thread'), tempfile.TemporaryDirectory() as directory:
            manager = OptimizationJobManager('http://unused', 'sqlite:///' + directory + '/test.db', 10)
            self.addCleanup(manager.job_store.engine.dispose)
            job = manager.submit({'log_path':'dummy.xes', 'familiarity_mode':'yinyang_bpmn'})
            self.assertEqual([YINYANG_RULE], job['request']['constraints'])
            self.assertEqual('yinyang_bpmn', job['request']['familiarity_mode'])
            legacy = manager.submit({'log_path':'dummy.xes'})
            self.assertEqual([], legacy['request']['constraints'])
            self.assertEqual('petri', legacy['request']['familiarity_mode'])
            with self.assertRaisesRegex(ValueError, 'familiarity_mode'):
                manager.submit({'log_path':'dummy.xes', 'familiarity_mode':'invalid'})
        p = problem(client(original()).evaluate_pipeline, mode='petri')
        self.assertEqual(1, p.number_of_constraints())

    def test_database_snapshot_and_export_import_preserve_familiarity(self):
        artifact = original()
        p = problem(FamiliarityPipelineEvaluator(client(artifact)))
        result = p.evaluate(p.create_solution())
        serialized = _serialize_solution(result, {'e-1'})
        prepared = prepare_artifact(artifact)
        row = {**fixtures.source(1), **serialized, **{k:prepared[k] for k in GRAPH_FIELDS}, 'original_pnml':artifact['pnml'],
               'original_metadata':{k:v for k,v in artifact.items() if k != 'pnml'}}
        with tempfile.TemporaryDirectory() as directory:
            store = JobStore('sqlite:///' + directory + '/db.sqlite')
            self.addCleanup(store.engine.dispose)
            store.save_completed_experiment(fixtures.data(), [row],
                [{**row, 'snapshot_index':1, 'member_index':1, 'evaluations_done':2}])
            saved = store.get_experiment_solutions('original-exp')
            snapshots = store.get_experiment_snapshot_solutions('original-exp')
            self.assertEqual(serialized['familiarity'], saved[0]['familiarity'])
            self.assertEqual(serialized['familiarity'], snapshots[0]['familiarity'])
            archive, _ = _build_experiment_export_archive(store.get_experiment('original-exp'), saved,
                snapshots, store.get_original_artifacts('original-exp'))
            with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
                for name in ['solutions.csv','snapshot_solutions.csv']:
                    exported = next(csv.DictReader(io.StringIO(zipped.read(name).decode())))
                    self.assertEqual(serialized['familiarity'], json.loads(exported['familiarity']))
            imported = import_export(store, archive)
            self.assertEqual(serialized['familiarity'], store.get_experiment_solutions(imported)[0]['familiarity'])


if __name__ == '__main__':
    unittest.main()
