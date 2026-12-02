import test_support
import queue
import unittest
from unittest.mock import Mock, patch

import api
from api.manager import OptimizationJobManager
from api.manager_runtime import run_job
from execution_control import ExecutionControl


class JobEventStreamTest(unittest.TestCase):
    def setUp(self):
        self.manager = Mock()
        self.listener = Mock()
        self.manager.subscribe_events.return_value = (self.listener, [])
        self.enterContext(patch.dict(api.app.config, optimization_manager=self.manager))
        self.client = api.app.test_client()

    def test_live_progress_keep_alive_and_terminal_event_release_subscription(self):
        self.listener.get.side_effect = [
            queue.Empty(),
            {"event": "progress", "data": {"evaluations_done": 3}},
            {"event": "status_changed", "data": {"status": "completed"}},
        ]
        with self.client.get('/optimizations/job/events', buffered=False) as response:
            payload = response.get_data(as_text=True)
            self.assertEqual(200, response.status_code)
            self.assertEqual('no-cache', response.headers['Cache-Control'])
            self.assertEqual('no', response.headers['X-Accel-Buffering'])
        self.assertEqual([
            'retry: 2000', ': keep-alive',
            'event: progress\ndata: {"evaluations_done": 3}',
            'event: status_changed\ndata: {"status": "completed"}',
        ], payload.strip().split('\n\n'))
        self.assertEqual(3, self.listener.get.call_count)
        self.listener.get.assert_called_with(timeout=15.0)
        self.manager.unsubscribe_events.assert_called_once_with('job', self.listener)

    def test_disconnect_releases_subscription_without_waiting_for_an_event(self):
        response = self.client.get('/optimizations/job/events', buffered=False)
        self.assertEqual(b'retry: 2000\n\n', next(iter(response.response)))
        response.close()
        self.listener.get.assert_not_called()
        self.manager.unsubscribe_events.assert_called_once_with('job', self.listener)

    def test_initial_terminal_state_still_delivers_result_ready(self):
        self.manager.subscribe_events.return_value = (self.listener, [
            {"event": "status_changed", "data": {"status": "completed"}},
            {"event": "result_ready", "data": {"pareto_evaluation_ids": []}},
        ])
        with self.client.get('/optimizations/job/events') as response:
            payload = response.get_data(as_text=True)
        self.assertIn('event: result_ready', payload)
        self.listener.get.assert_not_called()
        self.manager.unsubscribe_events.assert_called_once_with('job', self.listener)

    def test_live_completion_delivers_result_ready_before_closing(self):
        manager = OptimizationJobManager("http://unused", "sqlite://", 5)
        manager._jobs["job"] = {
            "job_id": "job",
            "status": "queued",
            "request": {"execution_name": "live"},
            "progress": {"evaluations_done": 0, "max_evaluations": 1},
            "_control": ExecutionControl(),
        }
        result = {"execution_name": "live", "counts": {"all_solutions": 1}, "pareto_evaluation_ids": ["model"]}
        with patch.dict(api.app.config, optimization_manager=manager):
            with self.client.get('/optimizations/job/events', buffered=False) as response:
                with patch("api.manager_runtime.execute_job", return_value=result), patch.object(
                    manager, "_persist_completed_experiment",
                ):
                    run_job(manager, "job")
                payload = response.get_data(as_text=True)
        self.assertIn('event: result_ready', payload)
        self.assertIn('"pareto_evaluation_ids": ["model"]', payload)
        self.assertIn('"evaluations_done": 1', payload)
        self.assertTrue(payload.strip().endswith('data: {"job_id": "job", "status": "completed"}'))
        self.assertNotIn("job", manager._subscribers)

    def test_unknown_job_is_404_without_a_subscription(self):
        self.manager.subscribe_events.side_effect = KeyError('missing')
        response = self.client.get('/optimizations/missing/events')
        self.assertEqual(404, response.status_code)
        self.assertEqual('not_found', response.json['error'])
        self.manager.unsubscribe_events.assert_not_called()
