"""Shared specs for miner catalogs."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Dict, List, Optional

from ..base import ParamSpec, VariantSpec


@dataclass(frozen=True)
class MinerSpec:
    key: str
    family: str
    prom_package: str
    parameters: Dict[str, ParamSpec]
    variants: List[VariantSpec]
    notes: Optional[str] = None
