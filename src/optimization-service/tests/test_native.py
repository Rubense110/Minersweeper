"""Differential checks. Run make native before the suite to exercise both paths."""
import hashlib
from io import BytesIO
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET

import test_support
import _native
import preprocessing_constraints as prep
from yinyang_metrics import elc_distance_identity, edge_fractions_brandes


def trace(*names):
    return "<trace>" + "".join(
        f"<event><string value='{name}' key='concept:name'/></event>" for name in names
    ) + "</trace>"


class NativeTest(unittest.TestCase):
    def compare(self, data, *, supported=True):
        if _native.lib:
            counts = _native.profile(BytesIO(data), hashlib.sha256())
            self.assertEqual(supported, counts is not None)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input.xes"
            path.write_bytes(data)
            read = prep._read_xes_profile.__wrapped__
            identity = prep._file_identity(path.stat())
            actual = read(path, identity)
            with patch.object(_native, "lib", None):
                self.assertEqual(actual, read(path, identity))
            self.assertEqual(hashlib.sha256(data).hexdigest(), actual.sha256)
            return actual

    def test_namespaces_attributes_entities_and_nested_values(self):
        data = """<?xml version="1.0"?><?pi test?><log xmlns:x="urn:x">
        <!-- <trace/> --><![CDATA[</log>]]><event/><x:trace/><trace><event/></trace>
        <x:trace><x:event><string key="concept:name" value="old"/>
        <x:string value="&lt;&amp;&gt;&quot;&apos;&#233;&#x1F600;" key='concept:name'>
        <string key='concept:name' value='nested'/></x:string>
        <string x:key='concept:name' value='ignored'/></x:event></x:trace>
        <trace><event><string key="concept:name" value="&lt;&amp;>&quot;'é😀"/></event></trace>
        <trace><event><string key="concept:name" value="old"/><string key="concept:name"/></event></trace>
        </log>"""
        result = self.compare(data.encode())
        self.assertEqual((100, 4, 5), (result.variant_minimum, result.event_count, result.trace_count))

    def test_openxes_fast_path_and_partial_traces(self):
        flat = ('<trace><int key="n" value="0"/><event><date key="t" value="0"/>'
                '<string key="concept:name" value="ignored"/>'
                '<string key="concept:name" value="A"></string></event></trace>')
        prefix = "<log>" + trace("A")
        for cut in (1, 10, 70, len(flat) - 1):
            xml = prefix + " " * (2**20 - len(prefix) - cut) + flat * 3 + trace("B") + "</log>"
            result = self.compare(xml.encode())
            self.assertEqual((80, 5, 5), (result.variant_minimum, result.event_count, result.trace_count))
        for value in ("&amp;", "é", "&#x41;", "A\nB"):
            self.compare((prefix + flat + flat.replace('value="A"', f'value="{value}"') + "</log>").encode())
        for malformed in (flat.replace("</string>", "</float>"), flat.replace('value="A"', 'value="<"')):
            with self.assertRaises(ET.ParseError):
                self.compare((prefix + flat + malformed + "</log>").encode(), supported=False)

    def test_library_absence(self):
        with patch.object(_native, "CDLL", side_effect=OSError):
            self.assertIsNone(_native._load())

    def test_large_table_chunk_boundaries_and_sequence_framing(self):
        data = ("<log>" + " " * (2**20 - 19) + trace("ab", "c") + trace("a", "bc")
                + "".join(trace(str(i)) for i in range(600)) + trace("599") * 7 + "</log>")
        self.assertEqual(2, self.compare(data.encode()).variant_minimum)
        self.assertEqual(50, self.compare(("<log>" + trace("ab", "c") + trace("a", "bc") + "</log>").encode()).variant_minimum)
        self.assertIsNone(self.compare(b"<log><trace/></log>").variant_minimum)

    def test_fallback_restarts_digest(self):
        data = "<log>" + trace("é") + "</log>"
        for xml in (data.encode("utf-16"),
                    ('<?xml version="1.0" encoding="ISO-8859-1"?>' + data).encode("latin1"),
                    ('<!DOCTYPE log [<!ENTITY a "A">]><log>' + trace("&a;") + "</log>").encode(),
                    b"<log><trace><trace/></trace><event><event/></event></log>"):
            self.compare(xml, supported=False)

    def test_invalid_xml(self):
        for xml in (b"<log><trace></log>", b"<log><x:event/></log>", b"<log>&bogus;</log>",
                    b"<log/>extra", b"<log a='1' a='2'/>", b"<log>\xff</log>"):
            with self.assertRaises(ET.ParseError):
                self.compare(xml, supported=False)

    def test_embedded_nul_bytes_fall_back_to_parse_error(self):
        payload = b"<log>\x00</log>"
        if _native.lib:
            self.assertIsNone(_native.profile(BytesIO(payload), hashlib.sha256()))
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "nul.xes"
            path.write_bytes(payload)
            if _native.lib:
                with patch.object(_native, "profile", wraps=_native.profile) as native_profile:
                    with self.assertRaises(ET.ParseError):
                        prep.read_xes_profile(str(path))
                native_profile.assert_called_once()
            else:
                with self.assertRaises(ET.ParseError):
                    prep.read_xes_profile(str(path))

    def test_file_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "log.xes"
            path.write_bytes(b"<log/>")
            identity = prep._file_identity(path.stat())
            with self.assertRaisesRegex(OSError, "before reading"):
                prep._read_xes_profile(path, (0,) * 5)
            with patch.object(prep, "_file_identity", side_effect=[identity, None]):
                with self.assertRaisesRegex(OSError, "while reading"):
                    prep._read_xes_profile(path, identity)

    def test_multigraph_distances(self):
        for n in (5, 100, 250, 500):
            nodes = [str(i) for i in range(n)]
            edges = [(nodes[i], nodes[(i+j) % n]) for i in range(n-1) for j in (0, 1, 1, 3)]
            result = elc_distance_identity(nodes, edges)
            with patch.object(_native, "lib", None):
                self.assertEqual(result, elc_distance_identity(nodes, edges))
            if n <= 100:
                self.assertEqual(result[0], sum(edge_fractions_brandes(nodes, edges)) / len(edges))
        self.assertEqual((1, 2, 2), elc_distance_identity([0, 0, 1], [(0, 1), (0, 1)]))
        with self.assertRaisesRegex(ValueError, "unknown edge"):
            elc_distance_identity([0], [(0, 1)])
