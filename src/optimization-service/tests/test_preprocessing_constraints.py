import hashlib
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from xml.etree import ElementTree


import test_support  # Configure isolation before importing application modules.

from pipeline_space import PipelineSearchSpace
from preprocessing_constraints import adjusted_bounds, read_xes_profile, repair_pipeline_preprocessing


def _write_xes(path: str) -> None:
    xes = """<?xml version="1.0" encoding="UTF-8"?>
<log xes.version="1.0" xes.features="nested-attributes" xmlns="http://www.xes-standard.org/">
  <extension name="Concept" prefix="concept" uri="http://www.xes-standard.org/concept.xesext"/>
  <classifier name="Event Name" keys="concept:name"/>
  <trace>
    <string key="concept:name" value="Case1"/>
    <event><string key="concept:name" value="A"/></event>
    <event><string key="concept:name" value="B"/></event>
  </trace>
  <trace>
    <string key="concept:name" value="Case2"/>
    <event><string key="concept:name" value="A"/></event>
    <event><string key="concept:name" value="B"/></event>
  </trace>
  <trace>
    <string key="concept:name" value="Case3"/>
    <event><string key="concept:name" value="A"/></event>
    <event><string key="concept:name" value="B"/></event>
  </trace>
  <trace>
    <string key="concept:name" value="Case4"/>
    <event><string key="concept:name" value="A"/></event>
    <event><string key="concept:name" value="C"/></event>
  </trace>
</log>
"""
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(xes)


class PreprocessingConstraintsTest(unittest.TestCase):
    def test_variant_bounds_cover_java_quota_rounding(self):
        with tempfile.TemporaryDirectory() as tmp:
            for leading, expected in ((29, 30), (57, 58), (58, 59), (59, 59), (100, 100)):
                with self.subTest(leading=leading):
                    path = Path(tmp) / f"{leading}.xes"
                    traces = [
                        '<trace><event><string key="concept:name" value="'
                        + ("dominant" if index < leading else str(index))
                        + '"/></event></trace>'
                        for index in range(100)
                    ]
                    path.write_text("<log>" + "".join(traces) + "</log>", encoding="utf-8")
                    self.assertEqual(expected, read_xes_profile(str(path)).variant_minimum)

    def test_projection_bounds_never_include_zero(self):
        self.assertEqual(adjusted_bounds("projection_filter", "keep_threshold_p", (0, 100), None), (1.0, 100))

    def test_variant_pipeline_is_repaired_to_log_dependent_minimum(self):
        with tempfile.TemporaryDirectory() as tmp:
            log_path = os.path.join(tmp, "log.xes")
            _write_xes(log_path)
            repaired = repair_pipeline_preprocessing(
                log_path,
                {
                    "preprocessing": {
                        "key": "variant_filter",
                        "parameters": {"keep_threshold_vf": 10},
                    }
                },
            )
            self.assertEqual(repaired["preprocessing"]["parameters"]["keep_threshold_vf"], 75)

    def test_search_space_uses_log_aware_variant_lower_bound(self):
        with tempfile.TemporaryDirectory() as tmp:
            log_path = os.path.join(tmp, "log.xes")
            _write_xes(log_path)
            space = PipelineSearchSpace(log_path=log_path, excluded_miners=("split",))
            key = "preprocessing::variant_filter::param::keep_threshold_vf"
            self.assertEqual(space.variables[space.index_by_key[key]].min_val, 75.0)

    def test_variant_bounds_count_direct_event_names_in_trace_order(self):
        xes = """<log xmlns="http://www.xes-standard.org/">
  <trace>
    <event>
      <string key="concept:name" value="ignored-alias"/>
      <string key="concept:name" value="A"/>
      <list><string key="concept:name" value="ignored-nested-value"/></list>
    </event>
    <event><string key="concept:name" value="B"/></event>
  </trace>
  <trace>
    <event><string key="concept:name" value="A"/></event>
    <event><string key="concept:name" value="B"/></event>
  </trace>
  <trace>
    <event><string key="concept:name" value="B"/></event>
    <event><string key="concept:name" value="A"/></event>
  </trace>
  <trace><event><string key="concept:name"/></event></trace>
</log>"""
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "log.xes"
            path.write_text(xes, encoding="utf-8")
            bounds = adjusted_bounds("variant_filter", "keep_threshold_vf", (0, 100), str(path))
            self.assertEqual(bounds, (67.0, 100))
            fallback_path = path.with_suffix(".fallback")
            fallback_path.write_text(xes, encoding="utf-8")
            with patch("_native.lib", None):
                self.assertEqual(read_xes_profile(str(fallback_path)).variant_minimum, 67)

    def test_variant_bounds_reject_truncated_xml_after_a_complete_trace(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "truncated.xes"
            path.write_text(
                '<log><trace><event><string key="concept:name" value="A"/>'
                '</event></trace><trace>',
                encoding="utf-8",
            )
            with self.assertRaises(ElementTree.ParseError):
                adjusted_bounds("variant_filter", "keep_threshold_vf", (0, 100), str(path))

    def test_variant_bounds_follow_atomic_replacement_at_the_same_path(self):
        key = "preprocessing::variant_filter::param::keep_threshold_vf"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "log.xes"
            replacement = path.with_suffix(".tmp")
            _write_xes(path)
            before = path.stat()

            first = PipelineSearchSpace(log_path=str(path), excluded_miners=("split",))
            self.assertEqual(first.variables[first.index_by_key[key]].min_val, 75.0)

            updated_xes = path.read_text().replace('value="C"', 'value="B"')
            replacement.write_text(updated_xes)
            os.utime(replacement, ns=(before.st_atime_ns, before.st_mtime_ns))
            replacement.replace(path)

            self.assertEqual(path.stat().st_size, before.st_size)
            self.assertEqual(path.stat().st_mtime_ns, before.st_mtime_ns)
            second = PipelineSearchSpace(log_path=str(path), excluded_miners=("split",))
            self.assertEqual(second.variables[second.index_by_key[key]].min_val, 100.0)
            pipeline = {"preprocessing": {"key": "variant_filter", "parameters": {"keep_threshold_vf": 10}}}
            repaired = repair_pipeline_preprocessing(str(path), pipeline)
            self.assertEqual(repaired["preprocessing"]["parameters"]["keep_threshold_vf"], 100)

    def test_variant_bounds_recheck_missing_and_malformed_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "log.xes"
            bounds_args = ("variant_filter", "keep_threshold_vf", (0, 100), str(path))
            self.assertEqual(adjusted_bounds(*bounds_args), (0, 100))
            _write_xes(path)
            self.assertEqual(adjusted_bounds(*bounds_args), (75.0, 100))

            path.write_text("<log>")
            with self.assertRaises(ElementTree.ParseError):
                adjusted_bounds(*bounds_args)

    def test_decoded_variant_threshold_uses_the_fingerprinted_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "log.xes"
            _write_xes(path)
            profile = read_xes_profile(str(path))
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), profile.sha256)
            path.write_text(path.read_text().replace('value="C"', 'value="B"'))
            self.assertEqual(100, read_xes_profile(str(path)).variant_minimum)

            space = PipelineSearchSpace(log_path=str(path), excluded_miners=("split",), xes_profile=profile)
            genes = space.lower_bounds()
            genes[space.index_by_key["preprocessing::selected"]] = space.preprocessing_keys.index("variant_filter")
            genes[space.index_by_key["preprocessing::variant_filter::param::keep_threshold_vf"]] = 10
            pipeline = space.decode(genes)
            self.assertEqual(75, pipeline["preprocessing"]["parameters"]["keep_threshold_vf"])


if __name__ == "__main__":
    unittest.main()
