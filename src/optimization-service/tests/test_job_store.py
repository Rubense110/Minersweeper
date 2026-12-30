import os
from contextlib import ExitStack
import tempfile
import unittest
import math
from datetime import datetime, timezone

import test_support  # Configure isolation before importing application modules.

from job_store import JobStore, PopulationSnapshot, SnapshotSolution, Solution


def _experiment_data(experiment_id, **overrides):
    return {
        "experiment_id": experiment_id, "experiment_name": experiment_id,
        "start_at": datetime.now(timezone.utc), "end_at": datetime.now(timezone.utc),
        "max_evals": 1, "pop_size": 1,
        "miners": ["inductive"], "preprocessing": ["matrix_filter"],
        "log_path": "/data/logs/log.xes", "metrics": ["fitness"], "workers": 1,
        **overrides,
    }


def _solution(**overrides):
    return {
        "variables": [0.1], "objectives": [-0.9], "metrics": {"fitness": 0.9},
        "pipeline": {"miner": {"variant": "Inductive Miner (IM)", "parameters": {}}},
        "is_pareto": True, "places": [], "transitions": [], "arcs": [],
        **overrides,
    }


class JobStoreRuntimeTest(unittest.TestCase):
    def test_experiment_counts_are_batched_and_include_empty_experiments(self):
        from sqlalchemy import event

        store = JobStore("sqlite://")
        self.addCleanup(store.engine.dispose)
        for i in range(4):
            store.save_completed_experiment(_experiment_data(str(i)), [_solution() for _ in range(i)])
        statements = []
        event.listen(store.engine, "before_cursor_execute", lambda *args: statements.append(args[2]))
        rows = store.list_experiments()
        self.assertEqual(2, len(statements))
        self.assertEqual(4, len(rows))
        for row in rows:
            count = int(row["experiment_id"])
            self.assertEqual({"all_solutions": count, "pareto_solutions": count}, row["counts"])

    def test_reopening_current_database_keeps_v3_inline_models_and_snapshots(self):
        from exploration_fixtures import source
        original = source(1, weight=2)
        fields = ("places", "transitions", "arcs", "initial_marking", "final_marking", "final_markings",
                  "metrics", "model_schema_version", "visible_transition_count", "is_feasible", "constraint_violations")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as cleanup:
            url = f"sqlite:///{directory}/inline.db"
            store = JobStore(url)
            cleanup.callback(store.engine.dispose)
            store.save_completed_experiment(_experiment_data("inline"), [])
            values = {key: original[key] for key in fields}
            values.update(variables=[], objectives=[-0.9], pipeline={}, is_pareto=True, evaluation_id="e-1")
            with store._session_factory() as session:
                parent = PopulationSnapshot(experiment_id="inline", snapshot_index=1, evaluations_done=1)
                session.add(parent)
                session.flush()
                session.add(Solution(experiment_id="inline", **values))
                session.add(SnapshotSolution(experiment_id="inline", snapshot_id=parent.snapshot_id,
                                            snapshot_index=1, evaluations_done=1, member_index=1, **values))
                session.commit()
            store.engine.dispose()
            reopened = JobStore(url)
            cleanup.callback(reopened.engine.dispose)
            for row in reopened.get_experiment_solutions("inline") + reopened.get_experiment_snapshot_solutions("inline"):
                with self.subTest(member=row.get("snapshot_solution_id", "final")):
                    for field in fields:
                        self.assertEqual(original[field], row[field], field)
                    self.assertFalse(row["original_pnml_available"])

    def test_save_completed_experiment_persists_runtime_ms(self):
        with tempfile.TemporaryDirectory() as tmp_dir, ExitStack() as cleanup:
            db_path = os.path.join(tmp_dir, "runtime.db")
            store = JobStore(db_url=f"sqlite:///{db_path}")
            cleanup.callback(store.engine.dispose)

            experiment_data = _experiment_data(
                "exp-1",
                max_evals=10,
                pop_size=5,
                seed=123456789,
                actual_evaluations=10,
                conformance_mode="replay-token",
                log_sha256="a" * 64,
                optimizer_source_sha256="b" * 64,
                prom_revision="prom-test-revision",
                quality_policy_version="quality-v3",
                optimizer_config={"n_partitions": 2, "reference_direction_count": 10},
            )
            solutions = [
                _solution(
                    metrics={"fitness": 0.9, "places": 8.0},
                    pipeline_full={"miner": {"key": "inductive", "variant": "Inductive Miner (IM)", "parameters": {}}},
                    evaluation_id="eval-final",
                    fingerprint="fp-final",
                    evaluation_status="feasible",
                    logical_attempt_id=7,
                    constraints=[0.0],
                    evaluation_policy_version="minersweeper-evaluation-v1",
                    model_semantic_sha256="d" * 64,
                    discovery_metadata={"policy_version": "minersweeper-split-v2", "route": "standard"},
                    runtime_ms=245,
                )
            ]

            store.save_completed_experiment(experiment_data, solutions)

            with store._session_factory() as session:
                persisted = session.query(Solution).one()
                self.assertEqual(245, persisted.runtime_ms)
                self.assertEqual({"fitness": 0.9, "places": 8.0}, persisted.metrics)

            experiment = store.get_experiment("exp-1")
            self.assertEqual(123456789, experiment["seed"])
            saved = store.get_experiment_solutions("exp-1", scope="all")[0]
            self.assertEqual(7, saved["logical_attempt_id"])
            self.assertEqual([0.0], saved["constraints"])
            self.assertEqual("minersweeper-evaluation-v1", saved["evaluation_policy_version"])
            self.assertEqual("d" * 64, saved["model_semantic_sha256"])
            self.assertEqual(solutions[0]["discovery_metadata"], saved["discovery_metadata"])

            with store._session_factory() as session:
                session.add_all(
                    [
                        Solution(
                            experiment_id="exp-1",
                            variables=[],
                            objectives=[-0.8],
                            metrics={"fitness": 0.8},
                            pipeline={},
                            is_pareto=True,
                            places=[],
                            transitions=[],
                            arcs=[],
                            is_feasible=True,
                        ),
                        Solution(
                            experiment_id="exp-1",
                            variables=[],
                            objectives=[-1.0],
                            metrics={"fitness": 1.0},
                            pipeline={},
                            is_pareto=True,
                            places=[],
                            transitions=[],
                            arcs=[],
                            is_feasible=False,
                        ),
                    ]
                )
                session.commit()

            pareto_solutions = store.get_experiment_solutions("exp-1", scope="pareto")
            self.assertEqual([None, True], [item["is_feasible"] for item in pareto_solutions])
            self.assertEqual(2, store.get_experiment("exp-1")["counts"]["pareto_solutions"])

            with store._session_factory() as session:
                for failure in ({"evaluation_error": "invalid metric"}, {"evaluation_error": ""}, {"evaluation_status": "error"}):
                    session.add(Solution(
                        experiment_id="exp-1", variables=[], objectives=[-1.0], metrics={"fitness": 1.0},
                        pipeline={}, is_pareto=True, places=[], transitions=[], arcs=[], is_feasible=True,
                        **failure,
                    ))
                session.commit()
            all_solutions = store.get_experiment_solutions("exp-1", scope="all")
            self.assertEqual(6, len(all_solutions))
            errors = [item for item in all_solutions if item["evaluation_error"] is not None or item["evaluation_status"] == "error"]
            self.assertEqual(3, len(errors))
            self.assertTrue(all(item["is_pareto"] is False for item in errors))
            self.assertEqual(2, len(store.get_experiment_solutions("exp-1", scope="pareto")))
            self.assertEqual(2, store.get_experiment("exp-1")["counts"]["pareto_solutions"])
            self.assertEqual(2, store.list_experiments()[0]["counts"]["pareto_solutions"])

    def test_snapshot_serialization_excludes_historical_errors_from_pareto(self):
        for failure in ({"evaluation_error": "invalid metric"}, {"evaluation_error": ""}, {"evaluation_status": "error"}):
            with self.subTest(failure=failure):
                solution = SnapshotSolution(
                    snapshot_solution_id=1, snapshot_index=0, evaluations_done=1,
                    member_index=0, is_pareto=True, is_feasible=True, **failure,
                )
                self.assertFalse(JobStore._serialize_snapshot_solution(solution)["is_pareto"])

    def test_save_completed_experiment_sanitizes_non_finite_json_values(self):
        with tempfile.TemporaryDirectory() as tmp_dir, ExitStack() as cleanup:
            db_path = os.path.join(tmp_dir, "nan.db")
            store = JobStore(db_url=f"sqlite:///{db_path}")
            cleanup.callback(store.engine.dispose)

            experiment_data = _experiment_data("exp-nan", metrics=["fitness", "precision"])
            solutions = [
                _solution(
                    objectives=[-0.5, float("nan")],
                    metrics={"fitness": 0.5, "precision": float("nan")},
                    runtime_ms=100,
                )
            ]

            store.save_completed_experiment(experiment_data, solutions)

            with store._session_factory() as session:
                persisted = session.query(Solution).one()
                self.assertTrue(all(math.isfinite(float(value)) for value in persisted.objectives))
                self.assertEqual(persisted.objectives, [-0.5, 0.0])
                self.assertEqual(persisted.metrics, {"fitness": 0.5, "precision": 0.0})

    def test_save_completed_experiment_persists_snapshot_solutions(self):
        with tempfile.TemporaryDirectory() as tmp_dir, ExitStack() as cleanup:
            db_path = os.path.join(tmp_dir, "snapshots.db")
            store = JobStore(db_url=f"sqlite:///{db_path}")
            cleanup.callback(store.engine.dispose)

            experiment_data = _experiment_data(
                "exp-snap",
                max_evals=10,
                pop_size=5,
                actual_evaluations=10,
                conformance_mode="replay-token",
                log_sha256="a" * 64,
                optimizer_source_sha256="b" * 64,
                prom_revision="prom-test-revision",
                quality_policy_version="quality-v3",
                optimizer_config={"n_partitions": 2, "reference_direction_count": 10},
            )
            solutions = [
                _solution(
                    pipeline_full={"miner": {"key": "inductive", "variant": "Inductive Miner (IM)", "parameters": {}}},
                    evaluation_id="eval-final",
                    fingerprint="fp-final",
                    evaluation_status="feasible",
                    runtime_ms=245,
                )
            ]
            snapshot_solutions = [
                _solution(
                    snapshot_index=1,
                    evaluations_done=5,
                    member_index=1,
                    objectives=[-0.8],
                    metrics={"fitness": 0.8, "places": 9.0},
                    pipeline_full={"miner": {"key": "inductive", "variant": "Inductive Miner (IM)", "parameters": {}}},
                    evaluation_id="eval-snapshot",
                    logical_attempt_id=4,
                    constraints=[0.0],
                    evaluation_policy_version="minersweeper-evaluation-v1",
                    model_semantic_sha256="e" * 64,
                    discovery_metadata={"policy_version": "minersweeper-split-v2", "route": "standard"},
                    fingerprint="fp-snapshot",
                    evaluation_status="feasible",
                    runtime_ms=200,
                    places=[{"id": "p1"}],
                    transitions=[{"id": "t1", "is_invisible": False}],
                    arcs=[{"source": "p1", "target": "t1"}],
                    visible_transition_count=1,
                    is_feasible=True,
                    constraint_violations=[],
                    model_schema_version=3,
                    initial_marking=[{"place_id": "p1", "tokens": 1}],
                    final_marking=[{"place_id": "p2", "tokens": 2}],
                    final_markings=[[{"place_id": "p2", "tokens": 1}]],
                ),
                _solution(
                    snapshot_index=1,
                    evaluations_done=5,
                    member_index=2,
                    variables=[0.2],
                    objectives=[-0.7],
                    metrics={"fitness": 0.7, "places": 14.0},
                    runtime_ms=210,
                    is_pareto=False,
                    initial_marking=[],
                    final_markings=[],
                ),
            ]

            snapshot_stats = [{
                "snapshot_index": 1,
                "evaluations_done": 5,
                "attempts_since_previous": 5,
                "cache_hits_since_previous": 2,
                "errors_since_previous": 1,
                "unique_pipelines_since_previous": 3,
            }]
            store.save_completed_experiment(experiment_data, solutions, snapshot_solutions, snapshot_stats)

            with store._session_factory() as session:
                persisted = session.query(SnapshotSolution).order_by(SnapshotSolution.member_index.asc()).all()
                self.assertEqual(2, len(persisted))
                self.assertEqual(1, persisted[0].snapshot_index)
                self.assertEqual(5, persisted[0].evaluations_done)
                self.assertEqual(1, persisted[0].member_index)
                self.assertEqual([{"id": "p1"}], persisted[0].model.payload["places"])
                self.assertEqual([{"place_id": "p1", "tokens": 1}], persisted[0].model.payload["initial_marking"])
                self.assertEqual([{"place_id": "p2", "tokens": 2}], persisted[0].model.payload["final_marking"])
                self.assertEqual([[{"place_id": "p2", "tokens": 1}]], persisted[0].model.payload["final_markings"])
                self.assertEqual(3, persisted[0].model_schema_version)
                self.assertEqual(1, persisted[0].visible_transition_count)
                self.assertTrue(persisted[0].is_feasible)
                self.assertEqual([], persisted[0].constraint_violations)
                self.assertFalse(persisted[1].is_pareto)
                parent = session.query(PopulationSnapshot).one()
                self.assertEqual(parent.snapshot_id, persisted[0].snapshot_id)
                self.assertEqual(5, parent.attempts_since_previous)
                self.assertEqual(2, parent.cache_hits_since_previous)

            exported = store.get_experiment_snapshot_solutions("exp-snap")
            self.assertEqual(2, len(exported))
            self.assertEqual(1, exported[0]["snapshot_index"])
            self.assertEqual(2, exported[1]["member_index"])
            self.assertEqual([{"place_id": "p1", "tokens": 1}], exported[0]["initial_marking"])
            self.assertEqual([{"place_id": "p2", "tokens": 2}], exported[0]["final_marking"])
            self.assertTrue(exported[0]["is_feasible"])
            self.assertEqual([[{"place_id": "p2", "tokens": 1}]], exported[0]["final_markings"])
            self.assertEqual("eval-snapshot", exported[0]["evaluation_id"])
            self.assertEqual(4, exported[0]["logical_attempt_id"])
            self.assertEqual([0.0], exported[0]["constraints"])
            self.assertEqual("e" * 64, exported[0]["model_semantic_sha256"])
            self.assertEqual(snapshot_solutions[0]["discovery_metadata"], exported[0]["discovery_metadata"])
            self.assertEqual("inductive", exported[0]["pipeline_full"]["miner"]["key"])
            experiment = store.get_experiment("exp-snap")
            self.assertEqual("replay-token", experiment["conformance_mode"])
            self.assertEqual(10, experiment["actual_evaluations"])
            self.assertEqual(2, experiment["optimizer_config"]["n_partitions"])
            self.assertEqual(2, experiment["population_snapshots"][0]["cache_hits_since_previous"])
            self.assertEqual("eval-final", store.get_experiment_solutions("exp-snap")[0]["evaluation_id"])

    def test_failed_replacement_restores_previous_population_snapshots_and_originals(self):
        with tempfile.TemporaryDirectory() as directory:
            self._assert_failed_replacement_rolls_back("sqlite:///" + directory + "/rollback.db")

    @unittest.skipUnless(os.getenv("TEST_POSTGRES_URL"), "TEST_POSTGRES_URL is required")
    def test_postgres_failed_replacement_restores_previous_population_snapshots_and_originals(self):
        with test_support.postgres_test_url() as url:
            self._assert_failed_replacement_rolls_back(url)

    def _assert_failed_replacement_rolls_back(self, url):
        from exploration_fixtures import data, source

        store = JobStore(url)
        try:
            old = source(1)
            store.save_completed_experiment(data(), [old], [dict(old, snapshot_index=1, member_index=1)])

            def read_result():
                return (
                    store.get_experiment("original-exp"),
                    store.get_experiment_solutions("original-exp"),
                    store.get_experiment_snapshot_solutions("original-exp"),
                    store.get_original_artifacts("original-exp"),
                )

            before = read_result()
            # 64 members force an intermediate SQL flush before the conflicting model.
            replacements = [source(i, ("new", "population")) for i in range(1, 65)]
            conflict = dict(replacements[0], arcs=[])
            with self.assertRaisesRegex(ValueError, "conflicting graphs"):
                store.save_completed_experiment(data(), replacements + [conflict])
            self.assertEqual(before, read_result())
            with store._session_factory() as session:
                self.assertEqual(1, session.query(Solution).count())
                self.assertEqual(1, session.query(SnapshotSolution).count())
        finally:
            store.engine.dispose()


if __name__ == "__main__":
    unittest.main()
