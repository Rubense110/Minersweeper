"""Check critical test oracles on disposable source copies.

Set TEST_POSTGRES_URL to a disposable database to include the PostgreSQL oracle.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


SAVE = '''    manager.job_store.save_completed_experiment(
        experiment_data, parsed_solutions, parsed_snapshot_solutions, parsed_population_snapshots
    )'''
CLEANUP = '''    if cleanup_artifacts:
        _cleanup_persisted_experiment_artifacts(manager, request_data, job_id)'''
TERMINAL_EVENT = '        publish_event(manager, job_id, "status_changed", {"job_id": job_id, "status": "completed"})'
COMPLETION_EVENTS = '''        publish_event(manager, job_id, "progress", manager.get_progress(job_id))
        publish_event(
            manager,
            job_id,
            "result_ready",
            {
                "job_id": job_id,
                "result_summary": result_summary(result),
            },
        )'''
TERMINAL_COMMENT = "        # Live SSE streams close after sending a terminal status."
CASES = [
    ("SSE subscription leak", "api/job_routes.py",
     "get_manager().unsubscribe_events(job_id, listener)", "pass",
     "test_sse.JobEventStreamTest.test_disconnect_releases_subscription_without_waiting_for_an_event"),
    ("Cleanup before database save", "api/manager_persistence.py",
     SAVE + "\n" + CLEANUP, CLEANUP + "\n" + SAVE,
     "test_manager_persistence.ManagerPersistenceTest.test_persist_completed_experiment_cleans_remote_artifacts_after_save"),
    ("Confirmation for a different request", "java_service_client.py",
     '                and cancelled.get("request_id") == request_id\n', "",
     "test_performance_safety.PerformanceSafetyTest.test_cancellation_acknowledgement_for_other_request_is_not_confirmation"),
    ("Include export IDs in the BPMN result fingerprint", "api/manager_runtime.py",
     ' if key != "structure_cache_key"', "",
     "test_population_snapshot_stats.PopulationSnapshotStatsTest.test_bpmn_result_fingerprint_ignores_export_ids_and_preserves_scientific_fields"),
    ("Treat a partially imported PM4Py module as ready", "petri.py",
     "    if _PM4PY_READY:\n        return", "    if __import__('sys').modules.get('pm4py') is not None:\n        return",
     "test_petri_serialization.PetriPnmlSerializationTest.test_pm4py_loader_waits_for_initialization_in_another_thread"),
    ("Release the progress lock before publishing", "api/manager_state.py",
     '        _enqueue_event(manager, job_id, "progress", public_progress(job))',
     '        payload = public_progress(job)\n    publish_event(manager, job_id, "progress", payload)',
     "test_manager_runtime_state.ManagerStateTest.test_subscribers_receive_monotonic_progress_from_concurrent_workers"),
    ("Close a live event stream before publishing results", "api/manager_runtime.py",
     f"{COMPLETION_EVENTS}\n{TERMINAL_COMMENT}\n{TERMINAL_EVENT}",
     f"{TERMINAL_EVENT}\n{COMPLETION_EVENTS}",
     "test_sse.JobEventStreamTest.test_live_completion_delivers_result_ready_before_closing"),
    ("Drop path framing from the source fingerprint", "api/provenance.py",
     '        digest.update(b"\\0")\n', '',
     "test_population_snapshot_stats.PopulationSnapshotStatsTest.test_optimizer_source_fingerprint_frames_sorted_paths_and_file_contents"),
    ("Trust the cached structure without verifying PNML bytes", "familiarity.py",
     "if cached and digest == cached[0]:", "if cached:",
     "test_familiarity.FamiliarityTest.test_cached_validation_binds_pnml_bytes_and_semantics"),
    ("Treat a nested XES attribute as the event name", "preprocessing_constraints.py",
     'elif tag == "string" and self.stack and self.stack[-1][0] == "event":',
     'elif tag == "string":',
     "test_preprocessing_constraints.PreprocessingConstraintsTest.test_variant_bounds_count_direct_event_names_in_trace_order"),
    ("Accept XML without validating the end of input", "preprocessing_constraints.py",
     "    return XesProfile(digest.hexdigest(), parser.close(), identity[2], counter.total_events, counter.trace_count)",
     "    return XesProfile(digest.hexdigest(), None)",
     "test_preprocessing_constraints.PreprocessingConstraintsTest.test_variant_bounds_reject_truncated_xml_after_a_complete_trace"),
    ("Reuse variant bounds by path alone", "preprocessing_constraints.py",
     "def read_xes_profile(", "@lru_cache(maxsize=32)\ndef read_xes_profile(",
     "test_preprocessing_constraints.PreprocessingConstraintsTest.test_variant_bounds_follow_atomic_replacement_at_the_same_path"),
    ("Ignore rounding in the ProM variant quota", "preprocessing_constraints.py",
     "if self.total_traces * (threshold / 100.0) < self.top_variant_count:", "if False:",
     "test_preprocessing_constraints.PreprocessingConstraintsTest.test_variant_bounds_cover_java_quota_rounding"),
    ("Decode variant thresholds with unadjusted catalog bounds", "pipeline_space.py",
     "bounds = (variable.min_val, variable.max_val) if self.xes_profile is not None else spec.bounds",
     "bounds = spec.bounds",
     "test_preprocessing_constraints.PreprocessingConstraintsTest.test_decoded_variant_threshold_uses_the_fingerprinted_bytes"),
    ("Dispatch without verifying the ProM digest capability", "java_service_client.py",
     'if self.log_sha256 is not None and limits.get("verifies_log_sha256") is not True:',
     "if False:",
     "test_isolated_evaluation.IsolatedEvaluationTest.test_xes_digest_requires_verifying_worker"),
]
POSTGRES_CASES = [
    ("Skip deletion of an experiment committed before cancellation", "api/manager_runtime.py",
     "        manager.job_store.delete_experiment(job_id)", "        pass",
     "test_manager_runtime_state.ManagerRuntimeTest.test_postgres_cancellation_after_persistence_deletes_committed_result"),
    ("Report cancellation before deleting committed data", "api/manager_runtime.py",
     '        job["status"] = "cancelling"', '        job["status"] = "cancelled"',
     "test_manager_runtime_state.ManagerRuntimeTest.test_postgres_cancellation_after_persistence_deletes_committed_result"),
    ("Accept conflicting models in a partially flushed replacement", "job_store.py",
     "if payload != previous[1]:", "if False:",
     "test_job_store.JobStoreRuntimeTest.test_postgres_failed_replacement_restores_previous_population_snapshots_and_originals"),
]


def run_test(root, test):
    env = {**os.environ, "PYTHONPATH": str(root / "tests")}
    return subprocess.run([sys.executable, "-m", "unittest", test], cwd=root,
                          env=env, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, timeout=30)


def main():
    service = Path(__file__).resolve().parents[1]
    report = []
    cases = [*CASES, *POSTGRES_CASES] if os.getenv("TEST_POSTGRES_URL") else CASES
    for name, filename, original, mutant, test in cases:
        with tempfile.TemporaryDirectory(prefix="minersweeper-mutation-") as directory:
            root = Path(directory)
            shutil.copytree(service / "src", root / "src", ignore=shutil.ignore_patterns("__pycache__"))
            (root / "tests").mkdir()
            for path in (service / "tests").glob("*.py"):
                shutil.copy(path, root / "tests" / path.name)
            baseline = run_test(root, test)
            if baseline.returncode:
                raise AssertionError(f"Baseline failed for {name}:\n{baseline.stdout}")
            path = root / "src" / filename
            source = path.read_text()
            if source.count(original) != 1:
                raise AssertionError(f"Mutation anchor changed: {filename}")
            path.write_text(source.replace(original, mutant))
            # Avoid timestamp/size-dependent reuse of the baseline's bytecode.
            for cache in (root / "src").rglob("__pycache__"):
                shutil.rmtree(cache)
            result = run_test(root, test)
            method = test.rsplit(".", 1)[1]
            if result.returncode != 1 or f"FAIL: {method} " not in result.stdout:
                raise AssertionError(f"Mutation survived or failed outside its assertion: {name}\n{result.stdout}")
            report.append({"mutation": name, "test": test, "baseline": "passed", "mutant": "detected"})
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
