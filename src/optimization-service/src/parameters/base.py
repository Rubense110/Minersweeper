"""Common parameter definitions; declaration order is part of the search encoding."""

from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple


@dataclass(frozen=True)
class ParamSpec:
    name: str
    ptype: str  # "float", "int", "bool", "enum", "str"
    bounds: Optional[Tuple[float, float]] = None
    choices: Optional[List[str]] = None
    default: Any = None
    prom_field: Optional[str] = None
    optimize: bool = True


@dataclass(frozen=True)
class VariantSpec:
    key: str
    label: str
    prom_ref: Optional[str] = None
    parameters: Optional[List[str]] = None  # names of active params for this variant


def parameter(ptype: str, **properties: Any) -> Dict[str, Any]:
    return dict(ptype=ptype, **properties)


def parameters(definitions: Dict[str, Dict[str, Any]]) -> Dict[str, ParamSpec]:
    # Derive the name once from the key, without reordering or filling absent values.
    return {name: ParamSpec(name=name, **properties) for name, properties in definitions.items()}
