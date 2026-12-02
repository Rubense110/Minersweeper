from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
import os
import queue
import threading
import unittest
from unittest.mock import Mock, patch

from sqlalchemy import func, select

import test_support  # Configure isolation before importing application modules.

from api.manager import OptimizationJobManager
from execution_control import ExecutionControl, ReproducibilityError
from api.manager_runtime import finalize_cancelled_job, request_java_experiment_cancel, run_job
from api.manager_state import publish_event, subscribe_events, unsubscribe_events, update_progress
from exploration_fixtures import source
from job_store import Experiment, ModelArtifact, PopulationSnapshot, SnapshotSolution, Solution


class _FakeManager:
    def __init__(self):
        self._lock = threading.Lock()
        self._jobs = {}
        self._subscribers = {}
        self.default_service_url = "http://java-service"
        self.java_service_timeout_seconds = 123
        self.job_store = Mock()


class ManagerStateTest(unittest.TestCase):
    def test_update_progress_is_monotonic(self):
        manager = _FakeManager()
        manager._jobs["job-1"] = {
            "job_id": "job-1",
            "status": "running",
            "progress": {"evaluations_done": 7, "max_evaluations": 10},
        }

        update_progress(manager, "job-1", 5)

        self.assertEqual(7, manager._jobs["job-1"]["progress"]["evaluations_done"])

    def test_update_progress_caps_at_max_evaluations(self):
        manager = _FakeManager()
        manager._jobs["job-1"] = {
            "job_id": "job-1",
            "status": "running",
            "progress": {"evaluations_done": 7, "max_evaluations": 10},
        }

        update_progress(manager, "job-1", 99)

        self.assertEqual(10, manager._jobs["job-1"]["progress"]["evaluations_done"])

    def test_subscribers_receive_monotonic_progress_from_concurrent_workers(self):
        manager = _FakeManager()
        job_id = "job-1"
        manager._jobs[job_id] = {"job_id": job_id, "status": "running", "progress": {"max_evaluations": 2}}
        first_released_lock = threading.Event()
        second_published = threading.Event()
        lock = manager._lock
        main_thread = threading.current_thread()
        listener = queue.Queue()

        class InterleavedLock:
            def __enter__(self):
                lock.acquire()

            def __exit__(self, *_exception):
                lock.release()
                if threading.current_thread() is not main_thread and not first_released_lock.is_set():
                    # The older update must yield immediately after releasing its first lock.
                    first_released_lock.set()
                    if not second_published.wait(5):
                        raise TimeoutError("second update did not publish")

        manager._lock = InterleavedLock()
        manager._subscribers[job_id] = [listener]
        with ThreadPoolExecutor(1) as workers:
            first = workers.submit(update_progress, manager, job_id, 1)
            try:
                self.assertTrue(first_released_lock.wait(5))
                update_progress(manager, job_id, 2)
            finally:
                second_published.set()
            first.result(timeout=5)

        observed = [listener.get_nowait()["data"]["evaluations_done"] for _ in range(2)]
        self.assertEqual([1, 2], observed)

    def test_subscribe_events_includes_result_ready_for_completed_job(self):
        manager = _FakeManager()
        manager._jobs["job-1"] = {
            "job_id": "job-1",
            "status": "completed",
            "progress": {"evaluations_done": 10, "max_evaluations": 10},
            "result": {
                "execution_name": "exp-1",
                "counts": {"pareto_solutions": 2},
                "pareto_evaluation_ids": ["ev-1", "ev-2"],
            },
        }

        listener, initial = subscribe_events(manager, "job-1")

        self.assertEqual(3, len(initial))
        self.assertEqual("result_ready", initial[-1]["event"])
        self.assertIs(listener, manager._subscribers["job-1"][0])

    def test_unsubscribe_events_removes_empty_subscriber_bucket(self):
        manager = _FakeManager()
        manager._jobs["job-1"] = {"job_id": "job-1", "status": "queued", "progress": {"evaluations_done": 0, "max_evaluations": 1}}

        listener, _initial = subscribe_events(manager, "job-1")
        unsubscribe_events(manager, "job-1", listener)

        self.assertNotIn("job-1", manager._subscribers)

    def test_publish_event_replaces_oldest_item_when_queue_is_full(self):
        manager = _FakeManager()
        listener = queue.Queue(maxsize=1)
        listener.put_nowait({"event": "old", "data": {"job_id": "job-1"}})
        manager._subscribers["job-1"] = [listener]

        publish_event(manager, "job-1", "progress", {"job_id": "job-1", "status": "running"})

        delivered = listener.get_nowait()
        self.assertEqual("progress", delivered["event"])
        self.assertEqual("running", delivered["data"]["status"])


class ManagerRuntimeTest(unittest.TestCase):
    @unittest.skipUnless(os.getenv("TEST_POSTGRES_URL"), "TEST_POSTGRES_URL is required")
    def test_postgres_cancellation_after_persistence_deletes_committed_result(self):
        solution = source(1)
        artifact = {**solution["original_metadata"], "pnml": solution["original_pnml"]}
        result = {
            "execution_name": "cancel-after-persistence",
            "all_solutions": [solution],
            "population_snapshots": [{"snapshot_index": 1, "evaluations_done": 1, "solutions": [solution]}],
        }
        tables = (Experiment, Solution, PopulationSnapshot, SnapshotSolution, ModelArtifact)

        with test_support.postgres_test_url() as url, ExitStack() as cleanup:
            manager = OptimizationJobManager("http://unused.test", url, 30)
            cleanup.callback(manager.job_store.engine.dispose)
            # Keep this connection checked out so persistence must use another one.
            observer = cleanup.enter_context(manager.job_store.engine.connect())

            def row_counts():
                return {
                    table.__tablename__: observer.scalar(select(func.count()).select_from(table))
                    for table in tables
                }

            with patch("api.manager.threading.Thread"):
                job_id = manager.submit({
                    "execution_name": result["execution_name"], "log_path": "log.xes", "max_evaluations": 1,
                })["job_id"]
            listener, initial_events = manager.subscribe_events(job_id)
            cleanup.callback(manager.unsubscribe_events, job_id, listener)

            persist = manager._persist_completed_experiment
            delete = manager.job_store.delete_experiment
            committed = {}

            def cancel_after_persistence(persisted_job_id):
                persist(persisted_job_id)
                with observer.begin():
                    committed["counts"] = row_counts()
                    committed["pnml"] = observer.scalar(select(ModelArtifact.payload))["original_pnml"]
                committed["cancel_status"] = manager.cancel(persisted_job_id)["status"]

            def observe_before_delete(persisted_job_id):
                committed["status_before_delete"] = manager.get(persisted_job_id)["status"]
                with observer.begin():
                    committed["counts_before_delete"] = row_counts()
                return delete(persisted_job_id)

            with patch("api.manager_runtime.execute_job", return_value=result), patch(
                "api.manager_runtime.ProMServiceClient"
            ), patch("api.manager_persistence.ProMServiceClient") as client, patch.object(
                manager, "_persist_completed_experiment", side_effect=cancel_after_persistence
            ), patch.object(
                manager.job_store, "delete_experiment", side_effect=observe_before_delete
            ):
                client.return_value.fetch_artifacts.return_value = [artifact]
                run_job(manager, job_id)

            job = manager.get(job_id)
            self.assertIsNone(job["error"])
            self.assertEqual({table.__tablename__: 1 for table in tables}, committed["counts"])
            self.assertEqual(solution["original_pnml"], committed["pnml"])
            self.assertEqual("cancelling", committed["cancel_status"])
            self.assertEqual(committed["counts"], committed.get("counts_before_delete"))
            self.assertEqual("cancelling", committed.get("status_before_delete"))
            self.assertEqual("cancelled", job["status"])
            self.assertIsNotNone(job["finished_at"])
            self.assertNotIn("result_summary", job)

            events = list(initial_events)
            while not listener.empty():
                events.append(listener.get_nowait())
            self.assertIn({"event": "status_changed", "data": {"job_id": job_id, "status": "cancelled"}}, events)
            self.assertNotIn("result_ready", [event["event"] for event in events])

            with observer.begin():
                self.assertEqual({table.__tablename__: 0 for table in tables}, row_counts())

    def test_reproducibility_cutoff_fails_job_and_cancels_remaining_remote_evaluations(self):
        manager = _FakeManager()
        manager._jobs["job-1"] = {
            "job_id": "job-1", "status": "queued", "_control": ExecutionControl(),
            "request": {"execution_name": "exp-1", "service_url": "http://service"},
        }
        with patch("api.manager_runtime.execute_job", side_effect=ReproducibilityError("REPRODUCIBILITY_TIME_LIMIT")), \
             patch("api.manager_runtime.request_java_experiment_cancel") as cancel, \
             patch("api.manager_runtime.publish_event"):
            run_job(manager, "job-1")
        self.assertEqual("failed", manager._jobs["job-1"]["status"])
        self.assertEqual("ReproducibilityError", manager._jobs["job-1"]["error"]["type"])
        cancel.assert_called_once()

    def test_finalize_cancelled_job_resets_job_and_publishes_events(self):
        manager = _FakeManager()
        manager._jobs["job-1"] = {
            "job_id": "job-1",
            "status": "cancelling",
            "finished_at": None,
            "result": {"execution_name": "exp-1"},
            "error": {"message": "boom"},
            "request": {"execution_name": "exp-1", "service_url": "http://java-service"},
            "progress": {"evaluations_done": 3, "max_evaluations": 10},
            "_runtime_miner": object(),
            "_control": ExecutionControl(),
        }

        with patch("api.manager_runtime.cleanup_cancelled_experiment") as cleanup_mock, patch(
            "api.manager_runtime.publish_event"
        ) as publish_mock:
            finalize_cancelled_job(manager, "job-1")

        job = manager._jobs["job-1"]
        self.assertEqual("cancelled", job["status"])
        self.assertIsNone(job["_runtime_miner"])
        self.assertIsNone(job["result"])
        self.assertIsNone(job["error"])
        self.assertIsNotNone(job["finished_at"])
        manager.job_store.delete_experiment.assert_called_once_with("job-1")
        cleanup_mock.assert_called_once()
        self.assertEqual(2, publish_mock.call_count)

    def test_database_cleanup_failure_does_not_confirm_cancellation(self):
        manager = _FakeManager()
        job_id = "job-1"
        manager._jobs[job_id] = {"job_id": job_id, "status": "cancelling", "result": {"all_solutions": [1]}}
        listener, _ = subscribe_events(manager, job_id)
        manager.job_store.delete_experiment.side_effect = RuntimeError("delete failed")
        with patch("api.manager_runtime.cleanup_cancelled_experiment") as cleanup, \
             self.assertLogs("optimization_service.jobs", level="ERROR"):
            finalize_cancelled_job(manager, job_id)

        self.assertEqual("failed", manager._jobs[job_id]["status"])
        self.assertEqual("delete failed", manager._jobs[job_id]["error"]["message"])
        self.assertIsNone(manager._jobs[job_id]["result"])
        cleanup.assert_called_once_with(manager, job_id, {})
        self.assertEqual("error", listener.get_nowait()["event"])
        self.assertEqual({"event": "status_changed", "data": {"job_id": job_id, "status": "failed"}},
                         listener.get_nowait())
        self.assertTrue(listener.empty())

    def test_request_java_experiment_cancel_calls_service_when_context_is_complete(self):
        manager = _FakeManager()

        with patch("api.manager_runtime.ProMServiceClient") as client_cls:
            client = client_cls.return_value
            request_java_experiment_cancel(
                manager,
                "job-1",
                {"execution_name": "exp-1", "service_url": "http://remote-service"},
            )

        client_cls.assert_called_once_with(
            base_url="http://remote-service",
            experiment_id="job-1",
            timeout_seconds=123,
        )
        client.cancel_experiment.assert_called_once_with(experiment_id="job-1")

    def test_request_java_experiment_cancel_ignores_missing_service_url(self):
        manager = _FakeManager()
        manager.default_service_url = ""

        with patch("api.manager_runtime.ProMServiceClient") as client_cls:
            request_java_experiment_cancel(manager, "job-1", {})

        client_cls.assert_not_called()


if __name__ == "__main__":
    unittest.main()
