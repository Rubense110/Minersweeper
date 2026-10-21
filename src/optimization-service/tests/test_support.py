"""Test-only bootstrap: run before importing the API, which opens its store."""
import atexit
import logging
import os
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))
_directory = tempfile.TemporaryDirectory(prefix="minersweeper-tests-")
# Never inherit an application's database, transport, logging or queue settings.
os.environ.update({
    "OPT_DB_URL": "sqlite://",
    "JAVA_SERVICE_URL": "http://unused.test",
    "OPT_LOG_TO_FILE": "false",
    "OPTIMIZATION_LOG_LEVEL": "ERROR",
    "OPT_MAX_CONCURRENT_JOBS": "1",
    "OPT_MAX_QUEUED_JOBS": "16",
    "OPT_MAX_EVALUATION_WORKERS": "8",
    "JAVA_CANCEL_GRACE_SECONDS": "1",
    "LOGS_ROOT": _directory.name,
    "MPLCONFIGDIR": _directory.name,
})


def _cleanup():
    api = sys.modules.get("api")
    if api is not None:
        api.get_manager().job_store.engine.dispose()
    _directory.cleanup()


logging.disable(logging.INFO)
atexit.register(_cleanup)
