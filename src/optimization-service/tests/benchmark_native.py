"""Run after make native. Pass one or more .xes paths for real-log differential checks."""
import argparse
from pathlib import Path
from time import perf_counter, process_time
from unittest.mock import patch

import test_support
import _native
from preprocessing_constraints import _read_xes_profile, read_xes_profile
from yinyang_metrics import elc_distance_identity


def compare(label, run, repeats=1):
    results = []
    for backend in (None, _native.lib):
        with patch.object(_native, "lib", backend):
            wall, cpu = perf_counter(), process_time()
            for _ in range(repeats):
                result = run()
            wall, cpu = (perf_counter() - wall) / repeats, (process_time() - cpu) / repeats
            results.append(result)
            mode = "native" if backend else "python"
            print(f"{label} {mode} wall={wall:.6f}s cpu={cpu:.6f}s", flush=True)
    if results[0] != results[1]:
        raise AssertionError((label, results))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="*", type=Path)
    args = parser.parse_args()
    if not _native.lib:
        parser.error("build the native library with make native")
    for n in (100, 250, 500):
        nodes = list(range(n))
        edges = [(i, (i + step) % n) for i in nodes for step in (1, 7)]
        compare(f"ELC {n}", lambda: elc_distance_identity(nodes, edges), 10)
    for path in args.logs:
        if not path.is_file():
            parser.error(f"missing log {path}")

        def profile():
            _read_xes_profile.cache_clear()
            return read_xes_profile(str(path))

        compare(path.name, profile)


if __name__ == "__main__":
    main()
