import unittest
from unittest.mock import Mock, patch

import requests


import test_support  # Configure isolation before importing application modules.

from java_service_client import ProMServiceClient
from execution_control import JobCancelled


class ProMServiceClientTest(unittest.TestCase):
    @patch("java_service_client.requests.post")
    def test_evaluate_pipeline_reads_metrics_field(self, mock_post):
        response = Mock()
        response.json.return_value = {
            "experiment_id": "exp-1",
            "evaluation_id": "eval-1",
            "fingerprint": "fp-1",
            "discovery_metadata": {"policy_version": "minersweeper-split-v1", "route": "safe-dfg"},
            "model_schema_version": 2,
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
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(
            base_url="http://service",
            experiment_id="exp-1",
            excluded_miners=("split", "ilp"),
        )
        result = client.evaluate_pipeline(
            log_path="dummy.xes",
            pipeline={"miner": {}, "preprocessing": {}},
            metrics=["fitness", "precision", "simplicity", "generalisation"],
        )

        self.assertEqual(result["metrics"]["fitness"], 0.9)
        self.assertEqual(result["metrics"]["generalisation"], 0.6)
        self.assertEqual(result["evaluation_id"], "eval-1")
        self.assertEqual(result["fingerprint"], "fp-1")
        self.assertEqual(result["discovery_metadata"],
                         {"policy_version": "minersweeper-split-v1", "route": "safe-dfg"})
        self.assertEqual(2, result["model_schema_version"])
        self.assertEqual(0, result["visible_transition_count"])
        self.assertFalse(result["is_feasible"])
        self.assertEqual(["NO_VISIBLE_TRANSITIONS"], result["constraint_violations"])
        mock_post.assert_called_once()
        sent_metrics = mock_post.call_args.kwargs["json"]["metrics"]
        self.assertEqual(
            sent_metrics,
            ["fitness", "precision", "simplicity", "generalisation"],
        )
        self.assertEqual(mock_post.call_args.kwargs["json"]["excluded_miners"], ["split", "ilp"])

    @patch("java_service_client.requests.post")
    def test_evaluate_pipeline_works_with_flat_body(self, mock_post):
        response = Mock()
        response.json.return_value = {
            "fitness": 0.1,
            "precision": 0.2,
            "simplicity": 0.3,
            "generalisation": 0.4,
        }
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        result = client.evaluate_pipeline(
            log_path="dummy.xes",
            pipeline={"miner": {}, "preprocessing": {}},
            metrics=["fitness", "precision", "simplicity", "generalisation"],
        )
        self.assertEqual(result["metrics"]["generalisation"], 0.4)
        sent_metrics = mock_post.call_args.kwargs["json"]["metrics"]
        self.assertEqual(
            sent_metrics,
            ["fitness", "precision", "simplicity", "generalisation"],
        )

    @patch("java_service_client.requests.post")
    def test_missing_metric_raises(self, mock_post):
        response = Mock()
        response.json.return_value = {"metrics": {"fitness": 0.9}}
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        with self.assertRaises(KeyError):
            client.evaluate_pipeline(
                log_path="dummy.xes",
                pipeline={"miner": {}, "preprocessing": {}},
                metrics=["fitness", "precision"],
            )

    @patch("java_service_client.requests.post")
    def test_new_structural_metrics_are_passthrough(self, mock_post):
        response = Mock()
        response.json.return_value = {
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
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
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
        result = client.evaluate_pipeline(
            log_path="dummy.xes",
            pipeline={"miner": {}, "preprocessing": {}},
            metrics=requested,
        )
        self.assertEqual(result["metrics"]["places"], 12.0)
        self.assertEqual(result["metrics"]["cycl_complx"], 5.0)
        self.assertEqual(result["metrics"]["cfc"], 7.0)
        self.assertEqual(result["metrics"]["elc"], 13.5)
        self.assertEqual(
            mock_post.call_args.kwargs["json"]["metrics"],
            requested,
        )

    @patch("java_service_client.requests.post")
    def test_http_error_includes_service_payload_details(self, mock_post):
        response = Mock()
        response.raise_for_status.side_effect = requests.HTTPError("400 Client Error")
        response.json.return_value = {
            "error": "invalid_request",
            "message": "unsupported metric: foo",
        }
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        with self.assertRaises(requests.HTTPError) as ctx:
            client.evaluate_pipeline(
                log_path="dummy.xes",
                pipeline={"miner": {}, "preprocessing": {}},
                metrics=["fitness", "foo"],
            )
        self.assertIn("invalid_request: unsupported metric: foo", str(ctx.exception))

    @patch("java_service_client.requests.post")
    def test_fetch_artifacts_returns_list(self, mock_post):
        response = Mock()
        response.json.return_value = {
            "experiment_id": "exp-1",
            "artifacts": [
                {"evaluation_id": "e-1", "pnml": "<pnml/>"},
                {"evaluation_id": "e-2", "pnml": "<pnml/>"},
            ],
        }
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        artifacts = client.fetch_artifacts(["e-1", "e-2"], include_pnml=True)
        self.assertEqual(len(artifacts), 2)
        self.assertEqual(artifacts[0]["evaluation_id"], "e-1")


    @patch("java_service_client.uuid.uuid4")
    @patch("java_service_client.requests.post")
    def test_evaluate_pipeline_sends_request_id(self, mock_post, mock_uuid):
        mock_uuid.return_value.hex = "req-1"
        response = Mock()
        response.json.return_value = {"metrics": {"fitness": 1.0}, "evaluation_id": "eval-1"}
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        client.evaluate_pipeline("dummy.xes", {"miner": {}, "preprocessing": {}}, ["fitness"])

        self.assertEqual("req-1", mock_post.call_args.kwargs["json"]["request_id"])

    @patch("java_service_client.uuid.uuid4")
    @patch("java_service_client.requests.post")
    def test_evaluate_pipeline_cancels_request_on_timeout(self, mock_post, mock_uuid):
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
        mock_post.side_effect = [timeout, cancel_response]

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        with self.assertRaises(requests.Timeout):
            client.evaluate_pipeline("dummy.xes", {"miner": {}, "preprocessing": {}}, ["fitness"])

        self.assertEqual(2, mock_post.call_count)
        self.assertEqual("http://service/experiments/exp-1/evaluations/req-timeout/cancel", mock_post.call_args_list[1].args[0])

    @patch("java_service_client.requests.post")
    def test_cleanup_experiment_returns_json(self, mock_post):
        response = Mock()
        response.json.return_value = {"experiment_id": "exp-1", "deleted": True}
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        result = client.cleanup_experiment()
        self.assertEqual(result["experiment_id"], "exp-1")

    @patch("java_service_client.requests.post")
    def test_cancel_experiment_returns_json(self, mock_post):
        response = Mock()
        response.json.return_value = {"experiment_id": "exp-1", "cancel_requested": True}
        response.raise_for_status.return_value = None
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        result = client.cancel_experiment()
        self.assertEqual(result["experiment_id"], "exp-1")

    @patch("java_service_client.requests.post")
    def test_cancelled_experiment_raises_job_cancelled(self, mock_post):
        response = Mock()
        response.status_code = 409
        response.raise_for_status.side_effect = requests.HTTPError("409 Client Error")
        response.json.return_value = {
            "error": "experiment_cancelled",
            "message": "experiment 'exp-1' cancelled",
        }
        mock_post.return_value = response

        client = ProMServiceClient(base_url="http://service", experiment_id="exp-1")
        with self.assertRaises(JobCancelled):
            client.evaluate_pipeline(
                log_path="dummy.xes",
                pipeline={"miner": {}, "preprocessing": {}},
                metrics=["fitness"],
            )

    def test_missing_experiment_id_raises(self):
        client = ProMServiceClient(base_url="http://service")
        with self.assertRaises(ValueError):
            client.evaluate_pipeline(
                log_path="dummy.xes",
                pipeline={"miner": {}, "preprocessing": {}},
                metrics=["fitness"],
            )

    @patch("java_service_client.requests.post")
    def test_artifact_batches_preserve_order_and_forward_options(self, post):
        def respond(_url, *, json, timeout):
            response = Mock()
            response.json.return_value = {"artifacts": [{"evaluation_id": eid} for eid in json["evaluation_ids"]]}
            return response
        post.side_effect = respond
        client = ProMServiceClient("http://service", experiment_id="exp")
        for count, sizes in ((16, [16]), (17, [16, 1]), (49, [16, 16, 16, 1])):
            with self.subTest(count=count):
                post.reset_mock()
                ids = [str(i) for i in range(count)]
                artifacts = client.fetch_artifacts(ids, include_pnml=False, experiment_id="override")
                self.assertEqual(ids, [a["evaluation_id"] for a in artifacts])
                self.assertEqual(sizes, [len(c.kwargs["json"]["evaluation_ids"]) for c in post.call_args_list])
                for call in post.call_args_list:
                    self.assertEqual("override", call.kwargs["json"]["experiment_id"])
                    self.assertFalse(call.kwargs["json"]["include_pnml"])

    @patch("java_service_client.requests.post")
    def test_artifact_batch_failure_is_not_returned_as_partial_success(self, post):
        first = Mock()
        first.json.return_value = {"artifacts": [{"evaluation_id": "first"}]}
        client = ProMServiceClient("http://service", experiment_id="exp")
        for error in (requests.ConnectionError("disconnected"), ValueError("invalid JSON")):
            with self.subTest(error=type(error).__name__):
                post.side_effect = [first, error]
                with self.assertRaises(type(error)):
                    client.fetch_artifacts([str(i) for i in range(33)])
        post.side_effect = None
        post.return_value.json.return_value = {"artifacts": {"wrong": "shape"}}
        with self.assertRaisesRegex(ValueError, "format"):
            client.fetch_artifacts(["a"])



if __name__ == "__main__":
    unittest.main()
