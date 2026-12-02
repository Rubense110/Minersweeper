"""Small, reproducible identifiers for the inputs to an optimization run."""

from __future__ import annotations

import hashlib
import os
from pathlib import Path


def file_sha256(path: str) -> str | None:
    source = Path(path)
    if not source.is_file():
        return None
    with source.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def optimizer_source_sha256() -> str:
    root = Path(__file__).resolve().parents[1]
    digest = hashlib.sha256()
    for source in sorted(root.rglob("*.py")):
        digest.update(source.relative_to(root).as_posix().encode("utf-8"))
        digest.update(b"\0")
        with source.open("rb") as handle:
            hashlib.file_digest(handle, lambda: digest)
    return digest.hexdigest()


def configured_revision(name: str) -> str | None:
    return os.getenv(name, "").strip() or None
