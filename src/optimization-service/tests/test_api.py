import os
import queue
import unittest
from unittest import mock

import test_support  # Configure isolation before importing application modules.

import api
from api.manager import MAX_SAFE_SEED, _normalize_seed, OptimizationJobManager
from api.resource_selection import select_worker_resources
from preprocessing_constraints import XesProfile
from api.serialization import _non_dominated_evaluation_ids
from jmetal.core.solution import FloatSolution


class PopulationNormalizationTest(unittest.TestCase):
    def test_queued_job_records_effective_and_requested_population(self):
        with mock.patch('api.manager.JobStore'), mock.patch('api.manager.threading.Thread'):
            manager = OptimizationJobManager('http://java-service', 'unused', 30)
            for requested, effective in ((1,2), (5,6), (6,6), (None,None)):
                with self.subTest(requested=requested):
                    job = manager.submit({'log_path':'dummy.xes', 'population_size':requested})
                    config = job['request']['discover']
                    self.assertEqual(requested, config['requested_population_size'])
                    self.assertEqual(effective, config['population_size'])


class SeedNormalizationTest(unittest.TestCase):
    def test_normalize_seed_accepts_non_negative_integer(self):
        self.assertEqual(123, _normalize_seed("123"))

    def test_normalize_seed_generates_value_when_missing(self):
        with mock.patch("api.manager.secrets.randbits", return_value=987654321):
            self.assertEqual(987654321, _normalize_seed(None))

    def test_normalize_seed_rejects_invalid_values(self):
        with self.assertRaises(ValueError):
            _normalize_seed(-1)
        with self.assertRaises(ValueError):
            _normalize_seed("abc")
        with self.assertRaises(ValueError):
            _normalize_seed(MAX_SAFE_SEED + 1)


class OptimizationApiTest(unittest.TestCase):
    @staticmethod
    def _solution(evaluation_id, objectives, constraint, is_feasible):
        solution = FloatSolution([0.0], [1.0], len(objectives), 1)
        solution.objectives = list(objectives)
        solution.constraints = [constraint]
        solution.attributes.update(
            {
                "evaluation_id": evaluation_id,
                "is_feasible": is_feasible,
                "metrics": {"fitness": -objectives[0]},
            }
        )
        return solution

    def setUp(self):
        self.original_manager = api.get_manager()
        self.manager = mock.create_autospec(OptimizationJobManager, instance=True)
        api.set_manager(self.manager)
        self.client = api.app.test_client()

    def tearDown(self):
        api.set_manager(self.original_manager)

    def test_health(self):
        response = self.client.get("/health")
        self.assertEqual(200, response.status_code)
        self.assertEqual({"status": "ok"}, response.get_json())

    def test_resources_returns_effective_prom_budget(self):
        payload = {"mode": "isolated-jvm-pool-v1", "workers": 3, "worker_heap": "1g",
                   "effective_cpus": 4,
                   "sizing_profile": "theoretical-conservative-v1", "sizing_profile_certified": False}
        response = mock.Mock()
        response.json.return_value = payload.copy()
        response.raise_for_status.return_value = None
        with mock.patch.dict(os.environ, {"JAVA_SERVICE_URL": "http://prom:7070", "OPT_MAX_EVALUATION_WORKERS": "4"}), \
             mock.patch("api.common._logical_cpu_count", return_value=8), \
             mock.patch("api.system_routes.requests.get", return_value=response) as get:
            result = self.client.get("/resources")
        self.assertEqual(200, result.status_code)
        expected = dict(payload, packed_xes_enabled=False, effective_evaluation_workers=3,
                        automatic_evaluation_workers=2, automatic_full_heap_evaluation_workers=2)
        self.assertEqual(expected, result.get_json())
        get.assert_called_once_with("http://prom:7070/health", timeout=5)

    def test_packed_resources_match_automatic_replay_admission(self):
        for gib, workers in ((6, 2), (10, 4)):
            response = mock.Mock()
            response.json.return_value = {
                "mode": "isolated-jvm-pool-v1", "workers": workers, "full_heap_workers": workers // 2,
                "worker_heap": "4096m" if gib == 6 else "3584m", "packed_worker_heap_mib": 1536,
                "effective_cpus": 8, "effective_memory_limit_bytes": gib * 1024**3,
                "packed_xes_enabled": True, "adaptive_worker_heap": True,
            }
            with mock.patch.dict(os.environ, {"JAVA_SERVICE_URL": "http://prom", "OPT_MAX_EVALUATION_WORKERS": "4"}), \
                 mock.patch("api.common._logical_cpu_count", return_value=8), \
                 mock.patch("api.system_routes.requests.get", return_value=response):
                pool = self.client.get("/resources").get_json()
                alignment = self.client.get("/resources?conformance_mode=alignment").get_json()
                self.assertEqual(workers // 2, pool["automatic_full_heap_evaluation_workers"])
                self.assertEqual(workers // 2, alignment["automatic_evaluation_workers"])
                self.assertEqual(workers, alignment["effective_evaluation_workers"])
            discover = {"prom_resource_settings": pool, "n_workers": pool["effective_evaluation_workers"],
                        "max_evaluations": 64, "population_size": 16}
            profile = XesProfile("x", 10, 553 * 1024**2, 1_202_267, 31_509)
            choice = select_worker_resources(discover, profile, "replay-token")
            self.assertEqual(workers, pool["automatic_evaluation_workers"])
            self.assertEqual(pool["automatic_evaluation_workers"], choice["workers"])
            self.assertEqual(1536, choice["worker_heap_mib"])
            self.assertEqual(alignment["automatic_evaluation_workers"],
                             select_worker_resources(discover, profile, "alignment")["workers"])
            larger = XesProfile("x", 10, 800 * 1024**2, 1_202_267, 31_509)
            self.assertEqual(pool["automatic_full_heap_evaluation_workers"],
                             select_worker_resources(discover, larger, "replay-token")["workers"])

    def test_auto_worker_request_uses_prom_capacity_and_records_profile(self):
        limits = {"mode": "isolated-jvm-pool-v1", "workers": 3, "worker_heap": "768m",
                  "effective_evaluation_workers": 3, "packed_xes_enabled": True, "full_heap_workers": 1,
                  "effective_cpus": 4, "effective_memory_limit_bytes": 6 * 1024**3,
                  "sizing_profile": "theoretical-conservative-v1", "sizing_profile_certified": False,
                  "sizing_reason": "memory limit", "coordinator_heap_bytes": 256 * 1024**2,
                  "coordinator_native_reserve_bytes": 512 * 1024**2,
                  "worker_native_reserve_bytes": 1024**3, "process_memory_margin_bytes": 256 * 1024**2}
        response = mock.Mock()
        response.json.return_value = limits
        response.raise_for_status.return_value = None
        with mock.patch("api.manager.JobStore"), mock.patch("api.manager.threading.Thread"), \
             mock.patch("api.common._logical_cpu_count", return_value=4), \
             mock.patch("api.manager.requests.get", return_value=response):
            manager = OptimizationJobManager("http://prom:7070", "unused", 30)
            job = manager.submit({
                "log_path": "dummy.xes", "worker_mode": "auto", "n_workers": 1,
                "conformance_mode": "  RePLAY-TOKEN  ",
            })
        self.assertEqual("replay-token", job["request"]["conformance_mode"])
        discover = job["request"]["discover"]
        self.assertEqual(3, discover["requested_n_workers"])
        self.assertEqual("auto", discover["worker_mode"])
        self.assertEqual(3, discover["n_workers"])
        self.assertTrue(discover["prom_resource_settings"]["packed_xes_enabled"])
        self.assertEqual(1, discover["prom_resource_settings"]["full_heap_workers"])
        self.assertEqual("theoretical-conservative-v1", discover["prom_resource_settings"]["sizing_profile"])

    def test_openapi_spec(self):
        response = self.client.get("/openapi.json")
        self.assertEqual(200, response.status_code)
        body = response.get_json()
        self.assertEqual("3.1.0", body["openapi"])
        self.assertIn("/optimizations", body["paths"])
        self.assertEqual("Minersweeper Optimization API", body["info"]["title"])

    def test_swagger_ui(self):
        response = self.client.get("/docs")
        self.assertEqual(200, response.status_code)
        self.assertEqual("text/html", response.mimetype)
        payload = response.get_data(as_text=True)
        self.assertIn("SwaggerUIBundle", payload)
        self.assertIn("/openapi.json", payload)

    def test_list_jobs(self):
        self.manager.list_jobs.return_value = [{"job_id": "j1", "status": "completed"}]
        response = self.client.get("/optimizations")
        self.assertEqual(200, response.status_code)
        body = response.get_json()
        self.assertIn("jobs", body)
        self.assertEqual("j1", body["jobs"][0]["job_id"])

    def test_create_job_ok(self):
        self.manager.submit.return_value = {"job_id": "created", "status": "queued"}
        response = self.client.post(
            "/optimizations",
            json={
                "execution_name": "run_1",
                "log_path": "/data/log.xes",
                "metrics": ["fitness"],
                "seed": 12345,
            },
        )
        self.assertEqual(202, response.status_code)
        body = response.get_json()
        self.assertEqual("created", body["job_id"])
        self.assertEqual("queued", body["status"])
        self.assertEqual(["fitness"], self.manager.submit.call_args.args[0]["metrics"])
        self.assertEqual(12345, self.manager.submit.call_args.args[0]["seed"])

    def test_create_job_validation_error(self):
        self.manager.submit.side_effect = ValueError("bad payload")
        response = self.client.post("/optimizations", json={"raise": "value"})
        self.assertEqual(400, response.status_code)
        self.assertEqual("invalid_request", response.get_json()["error"])
        self.manager.submit.assert_called_once_with({"raise": "value"})

    def test_get_job_not_found(self):
        self.manager.get.side_effect = KeyError("missing")
        response = self.client.get("/optimizations/missing")
        self.assertEqual(404, response.status_code)
        self.assertEqual("not_found", response.get_json()["error"])
        self.manager.get.assert_called_once_with("missing")

    def test_cancel_job(self):
        self.manager.cancel.return_value = {"job_id": "job-1", "status": "cancelling"}
        response = self.client.post("/optimizations/job-1/cancel")
        self.assertEqual(202, response.status_code)
        body = response.get_json()
        self.assertEqual("job-1", body["job_id"])
        self.assertEqual("cancelling", body["status"])
        self.assertEqual("job-1", self.manager.cancel.call_args.args[0])

    def test_cancel_job_not_found(self):
        self.manager.cancel.side_effect = KeyError("missing")
        response = self.client.post("/optimizations/missing/cancel")
        self.assertEqual(404, response.status_code)
        self.assertEqual("not_found", response.get_json()["error"])
        self.manager.cancel.assert_called_once_with("missing")

    def test_cancel_job_invalid_state(self):
        self.manager.cancel.side_effect = RuntimeError("job 'done' cannot be cancelled from state 'completed'")
        response = self.client.post("/optimizations/done/cancel")
        self.assertEqual(409, response.status_code)
        self.assertEqual("invalid_state", response.get_json()["error"])
        self.manager.cancel.assert_called_once_with("done")

    def test_get_solutions(self):
        self.manager.get_solutions.return_value = {
            "job_id": "job-1", "scope": "pareto", "count": 1, "solutions": [{"is_pareto": True}],
        }
        response = self.client.get("/optimizations/job-1/solutions?scope=pareto")
        self.assertEqual(200, response.status_code)
        body = response.get_json()
        self.assertEqual("pareto", body["scope"])
        self.assertEqual(1, body["count"])
        self.manager.get_solutions.assert_called_once_with("job-1", "pareto")

    def test_serialize_solution_includes_evaluation_error(self):
        class Sol:
            objectives = [0.1]
            variables = [0.2]
            attributes = {
                "evaluation_id": None,
                "pipeline": {"miner": {"key": "heuristics"}},
                "metrics": {"fitness": 0.0},
                "runtime_ms": 321,
                "evaluation_error": "HTTPError: 500 Server Error",
            }

        payload = api._serialize_solution(Sol(), pareto_ids=set())
        self.assertEqual("HTTPError: 500 Server Error", payload["evaluation_error"])
        self.assertEqual(321, payload["runtime_ms"])

    def test_snapshot_pareto_uses_constraints_and_objectives(self):
        first = self._solution("first", [-0.9, -0.2], 0.0, True)
        second = self._solution("second", [-0.5, -0.5], 0.0, True)
        third = self._solution("third", [-0.2, -0.9], 0.0, True)
        dominated = [
            self._solution(f"dominated-{index}", [-0.1, -0.1], 0.0, True)
            for index in range(6)
        ]
        infeasible = self._solution("infeasible", [-1.0, -1.0], -1.0, False)
        solutions = [first, second, third, *dominated, infeasible]

        pareto_ids = _non_dominated_evaluation_ids(solutions)
        serialized = [api._serialize_solution(solution, pareto_ids) for solution in solutions]

        self.assertEqual({"first", "second", "third"}, pareto_ids)
        self.assertEqual(
            {"first", "second", "third"},
            {item["evaluation_id"] for item in serialized if item["is_pareto"]},
        )
        infeasible_payload = next(item for item in serialized if item["evaluation_id"] == "infeasible")
        self.assertFalse(infeasible_payload["is_pareto"])
        self.assertEqual({"fitness": 1.0}, infeasible_payload["metrics"])

    def test_serialization_never_marks_an_infeasible_solution_as_pareto(self):
        solution = self._solution("infeasible", [-1.0], -1.0, False)

        payload = api._serialize_solution(solution, pareto_ids={"infeasible"})

        self.assertFalse(payload["is_pareto"])

    def test_count_failed_solutions_uses_observed_error_count(self):
        all_solutions = [
            {"evaluation_id": "ok-1"},
            {"evaluation_id": "ok-2"},
        ]

        failed = api._count_failed_solutions(all_solutions, observed_error_count=3)

        self.assertEqual(3, failed)

    def test_count_failed_solutions_uses_serialized_errors_when_higher(self):
        all_solutions = [
            {"evaluation_id": "ok-1"},
            {"evaluation_id": "bad-1", "evaluation_error": "HTTP 500"},
            {"evaluation_id": "bad-2", "evaluation_error": "timeout"},
        ]

        failed = api._count_failed_solutions(all_solutions, observed_error_count=1)

        self.assertEqual(2, failed)

    def test_get_solutions_invalid_scope(self):
        response = self.client.get("/optimizations/job-1/solutions?scope=bad")
        self.assertEqual(400, response.status_code)
        self.assertEqual("invalid_request", response.get_json()["error"])

    def test_get_solutions_invalid_state(self):
        self.manager.get_solutions.side_effect = RuntimeError("job not completed")
        response = self.client.get("/optimizations/pending/solutions")
        self.assertEqual(409, response.status_code)
        self.assertEqual("invalid_state", response.get_json()["error"])
        self.manager.get_solutions.assert_called_once_with("pending", "pareto")

    def test_select_experiment_model(self):
        self.manager.select_experiment_model.return_value = {
            "experiment_id": "exp-1", "selected_solution_id": 7,
        }
        response = self.client.post(
            "/experiments/exp-1/select-model",
            json={"scope": "pareto", "weights": {"fitness": 80, "precision": 20}},
        )

        self.assertEqual(200, response.status_code)
        body = response.get_json()
        self.assertEqual("exp-1", body["experiment_id"])
        self.assertEqual(7, body["selected_solution_id"])
        self.assertEqual(
            {
                "experiment_id": "exp-1",
                "weights": {"fitness": 80, "precision": 20},
                "scope": "pareto",
            },
            self.manager.select_experiment_model.call_args.kwargs,
        )


    def test_download_experiment_data(self):
        self.manager.get_experiment_export.return_value = (b"zip-data", "experiment_exp-1_run.zip")
        response = self.client.get("/experiments/exp-1/download")

        self.assertEqual(200, response.status_code)
        self.assertEqual("application/zip", response.mimetype)
        self.assertEqual(b"zip-data", response.data)
        self.assertIn("attachment; filename=", response.headers["Content-Disposition"])
        self.manager.get_experiment_export.assert_called_once_with("exp-1")

    def test_download_experiment_data_not_found(self):
        self.manager.get_experiment_export.side_effect = KeyError("missing")
        response = self.client.get("/experiments/missing/download")

        self.assertEqual(404, response.status_code)
        self.assertEqual("not_found", response.get_json()["error"])
        self.manager.get_experiment_export.assert_called_once_with("missing")

    def test_delete_experiment(self):
        self.manager.delete_experiment.return_value = {"experiment_id": "exp-1", "deleted": True}
        response = self.client.delete("/experiments/exp-1")

        self.assertEqual(200, response.status_code)
        self.assertEqual({"experiment_id": "exp-1", "deleted": True}, response.get_json())
        self.assertEqual("exp-1", self.manager.delete_experiment.call_args.args[0])

    def test_delete_experiment_not_found(self):
        self.manager.delete_experiment.side_effect = KeyError("missing")
        response = self.client.delete("/experiments/missing")

        self.assertEqual(404, response.status_code)
        self.assertEqual("not_found", response.get_json()["error"])
        self.manager.delete_experiment.assert_called_once_with("missing")

    def test_get_progress(self):
        self.manager.get_progress.return_value = {
            "job_id": "job-1", "status": "running", "evaluations_done": 7,
            "max_evaluations": 50, "percentage": 14.0,
        }
        response = self.client.get("/optimizations/job-1/progress")
        self.assertEqual(200, response.status_code)
        body = response.get_json()
        self.assertEqual(7, body["evaluations_done"])
        self.assertEqual(50, body["max_evaluations"])
        self.manager.get_progress.assert_called_once_with("job-1")

    def test_get_progress_not_found(self):
        self.manager.get_progress.side_effect = KeyError("missing")
        response = self.client.get("/optimizations/missing/progress")
        self.assertEqual(404, response.status_code)
        self.assertEqual("not_found", response.get_json()["error"])
        self.manager.get_progress.assert_called_once_with("missing")

    def test_render_petri_image_svg(self):
        with mock.patch("api.petri_routes._render_petri_image_bytes", return_value=(b"<svg/>", "image/svg+xml")) as patched:
            response = self.client.post(
                "/petri/render?format=svg",
                json={
                    "places": [{"id": "p1"}],
                    "transitions": [{"id": "t1"}],
                    "arcs": [{"source": "p1", "target": "t1"}],
                },
            )

        self.assertEqual(200, response.status_code)
        self.assertEqual("image/svg+xml", response.mimetype)
        self.assertEqual(b"<svg/>", response.data)
        patched.assert_called_once()

    def test_render_petri_image_invalid_request(self):
        with mock.patch("api.petri_routes._render_petri_image_bytes", side_effect=ValueError("bad graph")):
            response = self.client.post("/petri/render", json={"places": []})

        self.assertEqual(400, response.status_code)
        body = response.get_json()
        self.assertEqual("invalid_request", body["error"])
        self.assertEqual("bad graph", body["message"])

    def test_stream_events(self):
        self.manager.subscribe_events.return_value = (queue.Queue(), [
            {"event": "status_changed", "data": {"job_id": "job-1", "status": "completed"}},
            {"event": "progress", "data": {"job_id": "job-1", "status": "running",
                                             "evaluations_done": 7, "max_evaluations": 50, "percentage": 14.0}},
        ])
        response = self.client.get("/optimizations/job-1/events")
        self.assertEqual(200, response.status_code)
        self.assertEqual("text/event-stream; charset=utf-8", response.content_type)
        payload = response.get_data(as_text=True)
        self.assertIn("event: status_changed", payload)
        self.assertIn("\"status\": \"completed\"", payload)
        self.manager.subscribe_events.assert_called_once_with("job-1")


class LogPathNormalizationTest(unittest.TestCase):
    def test_relative_filename_uses_logs_root(self):
        with mock.patch.dict(os.environ, {"LOGS_ROOT": "/data/logs"}, clear=False):
            self.assertEqual("/data/logs/BPI_Challenge_2013_open_problems.xes", api._normalize_log_path("BPI_Challenge_2013_open_problems.xes"))

    def test_absolute_path_is_kept(self):
        with mock.patch.dict(os.environ, {"LOGS_ROOT": "/data/logs"}, clear=False):
            self.assertEqual("/tmp/custom-log.xes", api._normalize_log_path("/tmp/custom-log.xes"))

    def test_relative_path_with_logs_prefix_is_not_duplicated(self):
        with mock.patch.dict(os.environ, {"LOGS_ROOT": "/data/logs"}, clear=False):
            self.assertEqual("/data/logs/BPI_Challenge_2013_open_problems.xes", api._normalize_log_path("data/logs/BPI_Challenge_2013_open_problems.xes"))

    def test_blank_path_is_rejected(self):
        with self.assertRaises(ValueError):
            api._normalize_log_path("   ")


if __name__ == "__main__":
    unittest.main()
