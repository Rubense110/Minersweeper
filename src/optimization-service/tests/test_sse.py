import test_support
import queue
import unittest
from unittest.mock import Mock, patch

import api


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

    def test_unknown_job_is_404_without_a_subscription(self):
        self.manager.subscribe_events.side_effect = KeyError('missing')
        response = self.client.get('/optimizations/missing/events')
        self.assertEqual(404, response.status_code)
        self.assertEqual('not_found', response.json['error'])
        self.manager.unsubscribe_events.assert_not_called()
