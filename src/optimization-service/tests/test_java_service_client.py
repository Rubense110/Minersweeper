import unittest
from unittest.mock import Mock, patch

import requests

import test_support  # Configure isolation before importing application modules.

from java_service_client import ProMServiceClient
from execution_control import EvaluationInfrastructureError, JobCancelled


class ProMServiceClientTest(unittest.TestCase):
    def setUp(self):
        self.post = self.enterContext(patch("java_service_client.requests.Session.post"))
        self.response = self.post.return_value
        self.response.raise_for_status.return_value = None
        self.client = ProMServiceClient("http://service", experiment_id="exp-1")

    @patch("java_service_client.requests.get")
    def test_rejects_invalid_pool_limits(self, health):
        for key, value in (
            ("workers", 0), ("workers", 33),
            ("full_heap_workers", 0), ("full_heap_workers", 33),
            ("packed_worker_heap_mib", 0),
        ):
            with self.subTest(key=key, value=value):
                health.return_value.json.return_value = {
                    "mode": "isolated-jvm-pool-v1", "workers": 2, "http_timeout_seconds": 60,
                    key: value,
                }
                with self.assertRaises(EvaluationInfrastructureError):
                    self.client.configure_pool()

    @patch("java_service_client.requests.get")
    def test_dispatch_respects_heap_capacity(self, health):
        from concurrent.futures import ThreadPoolExecutor
        import threading

        legacy = {"mode": "isolated-jvm-pool-v1", "workers": 2, "http_timeout_seconds": 60}
        packed = dict(legacy, full_heap_workers=1, packed_xes_enabled=True, packed_worker_heap_mib=1536)
        for limits, mode, heap, capacity in (
            (packed, "replay-token", None, 1),
            (packed, "alignment", 512, 1),
            (packed, "replay-token", 2048, 1),
            (packed, "replay-token", 512, 2),
            (packed, "replay-token", 1536, 2),
            (dict(packed, packed_xes_enabled=False), "replay-token", 512, 1),
            (legacy, "replay-token", None, 2),
        ):
            with self.subTest(mode=mode, heap=heap, limits=limits):
                health.return_value.json.return_value = limits
                client = ProMServiceClient("http://service", conformance_mode=mode, worker_heap_mib=heap)
                self.assertEqual(client.configure_pool(), limits)
                entered = threading.Event()
                release = threading.Event()

                def dispatch(*args):
                    entered.set()
                    self.assertTrue(release.wait(5))

                client._evaluate_pipeline = Mock(side_effect=dispatch)
                with ThreadPoolExecutor(2) as pool:
                    first = pool.submit(client.evaluate_pipeline, "log", {}, [])
                    try:
                        self.assertTrue(entered.wait(5))
                        # Observe the second acquisition while the first dispatch holds its slot.
                        attempted = threading.Event()
                        acquire = client._pipeline_slots.acquire

                        def observe(**kwargs):
                            acquired = acquire(**kwargs)
                            if not acquired:
                                attempted.set()
                            return acquired

                        client._pipeline_slots.acquire = observe
                        entered.clear()
                        second = pool.submit(client.evaluate_pipeline, "log", {}, [])
                        self.assertTrue((entered if capacity == 2 else attempted).wait(5))
                        self.assertEqual(client._evaluate_pipeline.call_count, capacity)
                    finally:
                        release.set()
                    first.result()
                    second.result()
                    self.assertEqual(client._evaluate_pipeline.call_count, 2)

    def test_session_reuse_is_worker_local_and_drops_cookies(self):
        from concurrent.futures import ThreadPoolExecutor

        first = self.client._session()
        first.cookies.set("old", "session")
        self.assertIs(first, self.client._session())
        self.assertFalse(first.cookies)
        with ThreadPoolExecutor(1) as pool:
            self.assertIsNot(first, pool.submit(self.client._session).result())

    def test_close_closes_all_thread_local_sessions_and_is_idempotent_and_reusable(self):
        from concurrent.futures import ThreadPoolExecutor
        import threading

        closed = []
        original_close = requests.Session.close

        def record_close(session):
            closed.append(session)
            return original_close(session)

        with patch.object(requests.Session, "close", autospec=True, side_effect=record_close):
            main_session = self.client._session()
            barrier = threading.Barrier(3)

            def acquire_worker_session():
                session = self.client._session()
                barrier.wait(timeout=5)
                return session

            with ThreadPoolExecutor(max_workers=3) as pool:
                futures = [pool.submit(acquire_worker_session) for _ in range(3)]
                worker_sessions = [future.result() for future in futures]

                all_sessions = [main_session, *worker_sessions]
                self.assertEqual(4, len(set(all_sessions)))

                self.client.close()
                self.assertEqual(set(all_sessions), set(closed))
                self.assertEqual(4, len(closed))

                self.client.close()
                self.assertEqual(4, len(closed))

                fresh_main = self.client._session()
                self.assertNotIn(fresh_main, all_sessions)
                self.response.json.return_value = {"metrics": {"fitness": 1.0}}
                result = self._evaluate(["fitness"])
                self.assertEqual(1.0, result["metrics"]["fitness"])

                fresh_worker = pool.submit(self.client._session).result()
                self.assertNotIn(fresh_worker, all_sessions)
                self.assertIsNot(fresh_main, fresh_worker)

            self.client.close()
            self.assertEqual(6, len(closed))
            self.assertIn(fresh_main, closed)
            self.assertIn(fresh_worker, closed)

    def test_context_manager_closes_tracked_sessions_on_exit(self):
        closed = []
        original_close = requests.Session.close

        def record_close(session):
            closed.append(session)
            return original_close(session)

        with patch.object(requests.Session, "close", autospec=True, side_effect=record_close):
            with ProMServiceClient("http://service", experiment_id="exp-1") as client:
                session = client._session()
            self.assertEqual([session], closed)

    def _evaluate(self, metrics):
        return self.client.evaluate_pipeline("dummy.xes", {"miner": {}, "preprocessing": {}}, metrics)

    def test_evaluate_pipeline_reads_metrics_field(self):
        self.response.json.return_value = {
            "experiment_id": "exp-1",
            "evaluation_id": "eval-1",
            "fingerprint": "fp-1",
            "discovery_metadata": {"policy_version": "minersweeper-split-v1", "route": "safe-dfg"},
            "model_schema_version": 3,
            "visible_transition_count": 0,
            "is_feasible": False,
            "constraint_violations": ["NO_VISIBLE_TRANSITIONS"],
            "metrics": {
                "fitness": 0.9,
                "precision": 0.8,
                "simplicity": 0.7,
                "generalisation": 0.6,
            }
        }

        self.client = ProMServiceClient(
            base_url="http://service",
            experiment_id="exp-1",
            excluded_miners=("split", "ilp"),
        )
        result = self._evaluate(["fitness", "precision", "simplicity", "generalisation"])

        self.assertEqual(result["metrics"]["fitness"], 0.9)
        self.assertEqual(result["metrics"]["generalisation"], 0.6)
        self.assertEqual(result["evaluation_id"], "eval-1")
        self.assertEqual(result["fingerprint"], "fp-1")
        self.assertEqual(result["discovery_metadata"],
                         {"policy_version": "minersweeper-split-v1", "route": "safe-dfg"})
        self.assertEqual(3, result["model_schema_version"])
        self.assertEqual(0, result["visible_transition_count"])
        self.assertFalse(result["is_feasible"])
        self.assertEqual(["NO_VISIBLE_TRANSITIONS"], result["constraint_violations"])
        self.post.assert_called_once()
        sent_metrics = self.post.call_args.kwargs["json"]["metrics"]
        self.assertEqual(
            sent_metrics,
            ["fitness", "precision", "simplicity", "generalisation"],
        )
        self.assertEqual(self.post.call_args.kwargs["json"]["excluded_miners"], ["split", "ilp"])

    def test_evaluate_pipeline_rejects_flat_metrics_response(self):
        self.response.json.return_value = {"fitness": 0.1}
        with self.assertRaises(KeyError):
            self._evaluate(["fitness"])

    def test_missing_metric_raises(self):
        self.response.json.return_value = {"metrics": {"fitness": 0.9}}

        with self.assertRaises(KeyError):
            self._evaluate(["fitness", "precision"])

    def test_new_structural_metrics_are_passthrough(self):
        self.response.json.return_value = {
            "metrics": {
                "places": 12.0,
                "transitions": 9.0,
                "arcs": 24.0,
                "t_edges": 24.0,
                "cycl_complx": 5.0,
                "cfc": 7.0,
                "elc": 13.5,
                "ratio": 1.3333333333,
                "joins": 2.0,
                "splits": 3.0,
            }
        }

        requested = [
            "places",
            "transitions",
            "arcs",
            "t_edges",
            "cycl_complx",
            "cfc",
            "elc",
            "ratio",
            "joins",
            "splits",
        ]
        result = self._evaluate(requested)
        self.assertEqual(result["metrics"]["places"], 12.0)
        self.assertEqual(result["metrics"]["cycl_complx"], 5.0)
        self.assertEqual(result["metrics"]["cfc"], 7.0)
        self.assertEqual(result["metrics"]["elc"], 13.5)
        self.assertEqual(
            self.post.call_args.kwargs["json"]["metrics"],
            requested,
        )

    def test_http_error_includes_service_payload_details(self):
        self.response.raise_for_status.side_effect = requests.HTTPError("400 Client Error")
        self.response.json.return_value = {
            "error": "invalid_request",
            "message": "unsupported metric: foo",
        }

        with self.assertRaises(requests.HTTPError) as ctx:
            self._evaluate(["fitness", "foo"])
        self.assertIn("invalid_request: unsupported metric: foo", str(ctx.exception))

    def test_fetch_artifacts_returns_list(self):
        self.response.json.return_value = {
            "experiment_id": "exp-1",
            "artifacts": [
                {"evaluation_id": "e-1", "pnml": "<pnml/>"},
                {"evaluation_id": "e-2", "pnml": "<pnml/>"},
            ],
        }

        artifacts = self.client.fetch_artifacts(["e-1", "e-2"], include_pnml=True)
        self.assertEqual(len(artifacts), 2)
        self.assertEqual(artifacts[0]["evaluation_id"], "e-1")

    @patch("java_service_client.uuid.uuid4")
    def test_evaluate_pipeline_sends_request_id(self, mock_uuid):
        mock_uuid.return_value.hex = "req-1"
        self.response.json.return_value = {"metrics": {"fitness": 1.0}, "evaluation_id": "eval-1"}

        self._evaluate(["fitness"])

        self.assertEqual("req-1", self.post.call_args.kwargs["json"]["request_id"])

    @patch("java_service_client.uuid.uuid4")
    def test_evaluate_pipeline_cancels_request_on_timeout(self, mock_uuid):
        mock_uuid.return_value.hex = "req-timeout"
        timeout = requests.Timeout("slow")
        cancel_response = Mock()
        cancel_response.json.return_value = {
            "experiment_id": "exp-1",
            "request_id": "req-timeout",
            "cancel_requested": True,
            "termination_confirmed": True,
        }
        cancel_response.raise_for_status.return_value = None
        self.post.side_effect = [timeout, cancel_response]

        with self.assertRaises(requests.Timeout):
            self._evaluate(["fitness"])

        self.assertEqual(2, self.post.call_count)
        self.assertEqual("http://service/experiments/exp-1/evaluations/req-timeout/cancel", self.post.call_args_list[1].args[0])

    def test_experiment_actions_forward_the_response_and_use_their_endpoint_and_timeout(self):
        for method, args, endpoint, timeout in (
            ("cleanup_experiment", (), "cleanup", 660),
            ("cancel_experiment", (), "cancel", 660),
            ("cancel_evaluation", ("req-1",), "evaluations/req-1/cancel", 10),
        ):
            with self.subTest(method=method):
                self.post.reset_mock()
                payload = {"experiment_id": "exp-1", "deleted": True} if method == "cleanup_experiment" else {
                    "experiment_id": "exp-1", "cancel_requested": True,
                }
                self.response.json.return_value = payload
                self.assertEqual(payload, getattr(self.client, method)(*args))
                self.post.assert_called_once_with(f"http://service/experiments/exp-1/{endpoint}", timeout=timeout)

    def test_cancelled_experiment_raises_job_cancelled(self):
        self.response.status_code = 409
        self.response.raise_for_status.side_effect = requests.HTTPError("409 Client Error")
        self.response.json.return_value = {
            "error": "experiment_cancelled",
            "message": "experiment 'exp-1' cancelled",
        }

        with self.assertRaises(JobCancelled):
            self._evaluate(["fitness"])

    def test_missing_experiment_id_raises(self):
        self.client = ProMServiceClient(base_url="http://service")
        with self.assertRaises(ValueError):
            self._evaluate(["fitness"])

    def test_artifact_batches_preserve_order_and_forward_options(self):
        def respond(_url, *, json, timeout):
            response = Mock()
            response.json.return_value = {"artifacts": [{"evaluation_id": eid} for eid in json["evaluation_ids"]]}
            return response
        self.post.side_effect = respond
        self.client = ProMServiceClient("http://service", experiment_id="exp")
        for count, sizes in ((16, [16]), (17, [16, 1]), (49, [16, 16, 16, 1])):
            with self.subTest(count=count):
                self.post.reset_mock()
                ids = [str(i) for i in range(count)]
                artifacts = self.client.fetch_artifacts(ids, include_pnml=False, experiment_id="override")
                self.assertEqual(ids, [a["evaluation_id"] for a in artifacts])
                self.assertEqual(sizes, [len(c.kwargs["json"]["evaluation_ids"]) for c in self.post.call_args_list])
                for call in self.post.call_args_list:
                    self.assertEqual("override", call.kwargs["json"]["experiment_id"])
                    self.assertFalse(call.kwargs["json"]["include_pnml"])

    def test_artifact_batch_failure_is_not_returned_as_partial_success(self):
        first = Mock()
        first.json.return_value = {"artifacts": [{"evaluation_id": "first"}]}
        self.client = ProMServiceClient("http://service", experiment_id="exp")
        for error in (requests.ConnectionError("disconnected"), ValueError("invalid JSON")):
            with self.subTest(error=type(error).__name__):
                self.post.side_effect = [first, error]
                with self.assertRaises(type(error)):
                    self.client.fetch_artifacts([str(i) for i in range(33)])
        self.post.side_effect = None
        self.post.return_value.json.return_value = {"artifacts": {"wrong": "shape"}}
        with self.assertRaisesRegex(ValueError, "format"):
            self.client.fetch_artifacts(["a"])


if __name__ == "__main__":
    unittest.main()
