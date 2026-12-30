"""Log-aware safeguards for preprocessing parameter spaces."""

from __future__ import annotations

from copy import deepcopy
from dataclasses import dataclass
from functools import lru_cache
import hashlib
import os
from pathlib import Path
from typing import Any, Dict, Optional, Tuple
import xml.etree.ElementTree as ET

import _native


class _VariantCounter:
    def __init__(self):
        self.stack: list[tuple[str, Optional[str]]] = []
        self.variant_counts: Dict[Tuple[str, ...], int] = {}
        self.current_trace: Optional[list[str]] = None
        self.current_event_name: Optional[str] = None
        self.total_traces = 0
        self.total_events = 0
        self.trace_count = 0
        self.top_variant_count = 0

    def start(self, tag: str, attributes: Dict[str, str]) -> None:
        tag = tag.rsplit("}", 1)[-1]
        name = None
        if tag == "trace":
            self.trace_count += 1
            self.current_trace = []
        elif tag == "event":
            if self.current_trace is not None:
                self.total_events += 1
            self.current_event_name = None
        elif tag == "string" and self.stack and self.stack[-1][0] == "event":
            if attributes.get("key") == "concept:name":
                name = attributes.get("value") or ""
        self.stack.append((tag, name))

    def end(self, _tag: str) -> None:
        tag, name = self.stack.pop()
        if tag == "string" and name is not None:
            self.current_event_name = name
        elif tag == "event":
            if self.current_trace is not None and self.current_event_name:
                self.current_trace.append(self.current_event_name)
            self.current_event_name = None
        elif tag == "trace":
            if self.current_trace:
                self.total_traces += 1
                variant = tuple(self.current_trace)
                count = self.variant_counts.get(variant, 0) + 1
                self.variant_counts[variant] = count
                self.top_variant_count = max(self.top_variant_count, count)
            self.current_trace = None

    def close(self) -> Optional[int]:
        if not self.total_traces:
            return None
        threshold = (100 * self.top_variant_count + self.total_traces - 1) // self.total_traces
        # Match the multiplication order and double rounding in ProM's quota.
        if self.total_traces * (threshold / 100.0) < self.top_variant_count:
            threshold += 1
        return threshold


def _file_identity(stat: os.stat_result) -> tuple[int, int, int, int, int]:
    return stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns


@dataclass(frozen=True)
class XesProfile:
    sha256: str
    variant_minimum: int | None
    size_bytes: int = 0
    event_count: int = 0
    trace_count: int = 0


def read_xes_profile(log_path: str) -> XesProfile | None:
    path = Path(log_path)
    try:
        identity = _file_identity(path.stat())
    except (FileNotFoundError, NotADirectoryError):
        return None
    return _read_xes_profile(path, identity)


@lru_cache(maxsize=32)
def _read_xes_profile(
    path: Path, identity: tuple[int, int, int, int, int],
) -> XesProfile:
    counter = _VariantCounter()
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        if _file_identity(os.fstat(stream.fileno())) != identity:
            raise OSError(f"XES changed before reading variant bounds: {path}")
        if _native.lib and stream.seekable():
            counts = _native.profile(stream, digest)
            if _file_identity(os.fstat(stream.fileno())) != identity:
                raise OSError(f"XES changed while reading variant bounds: {path}")
            if counts is not None:
                counter.total_events, counter.trace_count, counter.total_traces, counter.top_variant_count = counts
                return XesProfile(digest.hexdigest(), counter.close(), identity[2],
                                  counter.total_events, counter.trace_count)
            stream.seek(0)
            digest = hashlib.sha256()
        parser = ET.XMLParser(target=counter)
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
            parser.feed(chunk)
        if _file_identity(os.fstat(stream.fileno())) != identity:
            raise OSError(f"XES changed while reading variant bounds: {path}")
    return XesProfile(digest.hexdigest(), parser.close(), identity[2], counter.total_events, counter.trace_count)


def _variant_filter_min_keep_threshold(log_path: str) -> Optional[int]:
    profile = read_xes_profile(log_path)
    return profile.variant_minimum if profile is not None else None


def adjusted_bounds(
    prep_key: str,
    param_name: str,
    bounds: Optional[Tuple[float, float]],
    log_path: Optional[str] = None,
    *,
    xes_profile: XesProfile | None = None,
) -> Optional[Tuple[float, float]]:
    if bounds is None:
        return None

    low, high = bounds
    if prep_key == "projection_filter" and param_name == "keep_threshold_p":
        return max(1.0, low), high
    if prep_key == "variant_filter" and param_name == "keep_threshold_vf":
        profile = xes_profile or (read_xes_profile(log_path) if log_path else None)
        min_keep = profile.variant_minimum if profile is not None else None
        if min_keep is not None:
            return max(float(min_keep), low), high
    return bounds


def repair_pipeline_preprocessing(log_path: str, pipeline: Dict[str, Any]) -> Dict[str, Any]:
    if not isinstance(pipeline, dict):
        return pipeline

    repaired = deepcopy(pipeline)
    preprocessing = repaired.get("preprocessing")
    if not isinstance(preprocessing, dict):
        return repaired

    key = preprocessing.get("key")
    parameters = preprocessing.get("parameters")
    if not isinstance(parameters, dict):
        return repaired

    if key == "projection_filter":
        value = parameters.get("keep_threshold_p")
        if isinstance(value, (int, float)) and value < 1:
            parameters["keep_threshold_p"] = 1
    elif key == "variant_filter":
        min_keep = _variant_filter_min_keep_threshold(log_path)
        value = parameters.get("keep_threshold_vf")
        if min_keep is not None and isinstance(value, (int, float)) and value < min_keep:
            parameters["keep_threshold_vf"] = min_keep

    repaired["preprocessing"] = preprocessing
    return repaired
