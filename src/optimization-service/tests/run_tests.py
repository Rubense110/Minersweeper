"""Run the isolated suite; CI may require PostgreSQL and forbid skipped tests."""
import argparse
import sys
import unittest
from pathlib import Path

import test_support
import os


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--require-postgres", action="store_true")
    args = parser.parse_args()
    if args.require_postgres and not os.getenv("TEST_POSTGRES_URL"):
        parser.error("--require-postgres needs TEST_POSTGRES_URL for a disposable database")
    suite = unittest.defaultTestLoader.discover(str(Path(__file__).parent), pattern="test_*.py")
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    if args.require_postgres and result.skipped:
        print("Required CI suite skipped tests: " + repr(result.skipped), file=sys.stderr)
        return 1
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
