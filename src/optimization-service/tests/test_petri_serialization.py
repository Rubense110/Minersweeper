from concurrent.futures import ThreadPoolExecutor
import os
import subprocess
import sys
import threading
from types import ModuleType
import unittest
from pathlib import Path
from unittest.mock import patch


import test_support  # Configure isolation before importing application modules.

import petri
from petri import _build_petri_net_from_payload, _petri_from_artifact


class PetriPnmlSerializationTest(unittest.TestCase):
    def test_standalone_petri_and_exploration_do_not_initialize_http_or_database(self):
        result = subprocess.run(
            [sys.executable, "-c", "import sys, petri, model_exploration.analysis, model_exploration.bpmn; "
             "assert 'api' not in sys.modules; assert 'job_store' not in sys.modules"],
            env={**os.environ, "PYTHONPATH": str(Path(__file__).resolve().parents[1] / "src")},
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(0, result.returncode, result.stderr)

    def test_pm4py_loader_waits_for_initialization_in_another_thread(self):
        importing = threading.Event()
        finish_import = threading.Event()
        second_started = threading.Event()

        def import_pm4py(name):
            self.assertEqual("pm4py", name)
            sys.modules[name] = ModuleType(name)
            importing.set()
            self.assertTrue(finish_import.wait(3))
            return sys.modules[name]

        def second_call():
            second_started.set()
            petri._ensure_pm4py_loaded()

        with patch.object(petri, "_PM4PY_READY", False), patch.dict(sys.modules), patch(
            "importlib.import_module", side_effect=import_pm4py
        ) as importer, ThreadPoolExecutor(max_workers=2) as threads:
            sys.modules.pop("pm4py", None)
            first = threads.submit(petri._ensure_pm4py_loaded)
            try:
                self.assertTrue(importing.wait(3))
                second = threads.submit(second_call)
                self.assertTrue(second_started.wait(3))
                with self.assertRaises(TimeoutError):
                    second.result(timeout=0.1)
            finally:
                finish_import.set()
            first.result(timeout=3)
            second.result(timeout=3)
            importer.assert_called_once_with("pm4py")

    def test_artifact_preserves_real_markings_and_semantic_invisibility(self):
        artifact = {
            "model_schema_version": 3,
            "pnml": """
                <pnml><net id="n1">
                  <place id="p0"><name><text> </text><text>Start</text></name></place><place id="p1"/>
                  <transition id="t_tau"><name><text>not authoritative</text></name></transition>
                  <transition id="t_hidden"><name><text>also not authoritative</text></name></transition>
                  <arc id="a1" source="p0" target="t_tau"><inscription><text>2</text></inscription></arc>
                  <arc id="a2" source="t_tau" target="p1"><inscription><text>3</text></inscription></arc>
                  <finalmarkings><marking><place idref="p1"><text>4</text></place></marking><marking/></finalmarkings>
                </net></pnml>
            """,
            "initial_marking": [{"place_id": "p0", "tokens": 3}, {"place_id": "p1", "tokens": 2}],
            "final_marking": [{"place_id": "p1", "tokens": 4}],
            "final_markings": [[{"place_id": "p1", "tokens": 4}], []],
            "transitions": [
                {"id": "t_tau", "label": "tau", "invisible": False},
                {"id": "t_hidden", "label": "arbitrary internal label", "invisible": True},
            ],
            "visible_transition_count": 1,
            "is_feasible": False,
            "constraint_violations": ["MULTIPLE_FINAL_MARKINGS"],
        }

        places, transitions, arcs, initial, final, finals = _petri_from_artifact(artifact)

        self.assertEqual([{"id": "p0", "label": "Start"}, {"id": "p1", "label": ""}], places)
        self.assertEqual(artifact["initial_marking"], initial)
        self.assertEqual(artifact["final_marking"], final)
        self.assertEqual(artifact["final_markings"], finals)
        self.assertEqual([2, 3], [arc["weight"] for arc in arcs])
        net, _ = _build_petri_net_from_payload(places, transitions, arcs)
        self.assertEqual([2, 3], sorted(arc.weight for arc in net.arcs))
        self.assertEqual({"t_tau": "tau", "t_hidden": None}, {t.name: t.label for t in net.transitions})
        self.assertEqual(
            [
                {"id": "t_tau", "label": "tau", "invisible": False},
                {"id": "t_hidden", "label": "arbitrary internal label", "invisible": True},
            ],
            transitions,
        )

    def test_artifact_does_not_fall_back_to_topology_or_labels(self):
        artifact = {
            "model_schema_version": 3,
            "pnml": """
                <pnml><net id="n1"><place id="source"/><place id="sink"/>
                <transition id="t"><name><text>tau</text></name></transition>
                <arc id="a1" source="source" target="t"/><arc id="a2" source="t" target="sink"/>
                </net></pnml>
            """,
            "initial_marking": [],
            "final_marking": [],
            "final_markings": [[]],
            "transitions": [{"id": "t", "label": "tau", "invisible": False}],
            "visible_transition_count": 1,
            "is_feasible": True,
            "constraint_violations": [],
        }

        _places, transitions, _arcs, initial, final, finals = _petri_from_artifact(artifact)
        self.assertEqual([], initial)
        self.assertEqual([], final)
        self.assertEqual([[]], finals)
        self.assertEqual(False, transitions[0]["invisible"])
        with self.assertRaisesRegex(ValueError, "missing semantic fields"):
            _petri_from_artifact({"model_schema_version": 3, "pnml": artifact["pnml"]})

    def test_artifact_rejects_inconsistent_visibility_and_feasibility(self):
        for visible_count, message in (
            (1, "visible_transition_count does not match transitions"),
            (0, "visibility does not match constraint_violations"),
        ):
            with self.subTest(visible_count=visible_count):
                artifact = self._minimal_artifact()
                artifact.update(visible_transition_count=visible_count, is_feasible=True, constraint_violations=[])
                with self.assertRaisesRegex(ValueError, message):
                    _petri_from_artifact(artifact)

    def test_artifact_rejects_unsupported_schemas(self):
        for schema in (None, 1, 2, True, "3", 3.0, 4):
            with self.subTest(schema=schema):
                with self.assertRaisesRegex(ValueError, "unsupported model_schema_version"):
                    _petri_from_artifact(dict(self._minimal_artifact(), model_schema_version=schema))

    def test_v3_artifact_preserves_and_excludes_multiple_final_markings(self):
        artifact = {
            "model_schema_version": 3,
            "pnml": "<pnml><net><place id='p0'/><place id='p1'/><place id='p2'/><transition id='t'/></net></pnml>",
            "initial_marking": [{"place_id": "p0", "tokens": 1}],
            "final_marking": [{"place_id": "p1", "tokens": 1}],
            "final_markings": [[{"place_id": "p1", "tokens": 1}], [{"place_id": "p2", "tokens": 1}]],
            "transitions": [{"id": "t", "label": "A", "invisible": False}],
            "visible_transition_count": 1,
            "is_feasible": False,
            "constraint_violations": ["MULTIPLE_FINAL_MARKINGS"],
        }
        self.assertEqual(2, len(_petri_from_artifact(artifact)[-1]))
        artifact["constraint_violations"] = []
        artifact["is_feasible"] = True
        with self.assertRaisesRegex(ValueError, "MULTIPLE_FINAL_MARKINGS"):
            _petri_from_artifact(artifact)

    def test_v3_artifact_accepts_structural_exclusion_with_visible_transition(self):
        artifact = self._minimal_artifact()
        artifact.update({
            "model_schema_version": 3,
            "transitions": [{"id": "t", "label": "A", "invisible": False}],
            "visible_transition_count": 1,
            "is_feasible": False,
            "constraint_violations": ["FINAL_NOT_REACHABLE"],
        })
        self.assertEqual(1, len(_petri_from_artifact(artifact)[-1]))

    @staticmethod
    def _minimal_artifact():
        return {
            "model_schema_version": 3,
            "pnml": "<pnml><net><place id='p0'/><place id='p1'/><transition id='t'/></net></pnml>",
            "initial_marking": [],
            "final_marking": [],
            "final_markings": [[]],
            "transitions": [{"id": "t", "label": "internal", "invisible": True}],
            "visible_transition_count": 0,
            "is_feasible": False,
            "constraint_violations": ["NO_VISIBLE_TRANSITIONS"],
        }


if __name__ == "__main__":
    unittest.main()
