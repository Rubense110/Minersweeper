"""Decision-space builder and decoder for pipeline optimization."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Sequence, Tuple

from parameters.miners import MINER_CATALOG
from parameters.miners.hybrid_ilp import get_active_params_for_lp_filter
from parameters.preprocessing import PREPROCESSING_CATALOG
from preprocessing_constraints import XesProfile, adjusted_bounds


@dataclass(frozen=True)
class DecisionVariable:
    key: str
    ptype: str
    min_val: float
    max_val: float
    choices: Optional[List[str]] = None


class PipelineSearchSpace:
    """Builds a flat float search space and decodes it into pipeline configs."""

    def __init__(
        self,
        excluded_miners: Optional[Sequence[str]] = None,
        log_path: Optional[str] = None,
        excluded_preprocessings: Optional[Sequence[str]] = None,
        xes_profile: XesProfile | None = None,
    ):
        excluded_families = set()
        excluded_variants: Dict[str, set[str]] = {}
        for raw in (excluded_miners or ()):
            token = str(raw or "").strip()
            if not token:
                continue
            if "::" in token:
                family, variant_token = token.split("::", 1)
            elif ":" in token:
                family, variant_token = token.split(":", 1)
            else:
                excluded_families.add(token.lower())
                continue
            family = family.strip().lower()
            variant_token = variant_token.strip().lower()
            if family and variant_token:
                excluded_variants.setdefault(family, set()).add(variant_token)

        excluded_pre = set(excluded_preprocessings or [])
        self.log_path = log_path
        self.xes_profile = xes_profile

        self.preprocessing_keys = [key for key in PREPROCESSING_CATALOG.keys() if key not in excluded_pre]
        self.miner_keys: List[str] = []
        self.variants_by_miner: Dict[str, List[Any]] = {}
        for key, spec in MINER_CATALOG.items():
            family_key = key.lower()
            if family_key in excluded_families:
                continue
            blocked = excluded_variants.get(family_key, set())
            variants = [
                variant for variant in spec.variants
                if variant.key.lower() not in blocked and variant.label.lower() not in blocked
            ]
            if not variants:
                continue
            self.miner_keys.append(key)
            self.variants_by_miner[key] = variants
        if not self.miner_keys:
            raise ValueError("Miner catalog is empty after exclusions")

        self.variables: List[DecisionVariable] = []
        self.index_by_key: Dict[str, int] = {}
        self._build()

    def _add_variable(
        self,
        key: str,
        ptype: str,
        min_val: float,
        max_val: float,
        choices: Optional[List[str]] = None,
    ) -> None:
        self.index_by_key[key] = len(self.variables)
        self.variables.append(
            DecisionVariable(
                key=key,
                ptype=ptype,
                min_val=min_val,
                max_val=max_val,
                choices=choices,
            )
        )

    def _bounds_for_param(self, ptype: str, bounds: Optional[Tuple[float, float]], choices: Optional[List[str]]) -> Tuple[float, float]:
        if ptype == "float":
            return bounds if bounds is not None else (0.0, 1.0)
        if ptype == "int":
            if bounds is None:
                raise ValueError("Integer parameter requires bounds")
            return float(bounds[0]), float(bounds[1])
        if ptype == "bool":
            return 0.0, 1.0
        if ptype == "enum":
            if not choices:
                raise ValueError("Enum parameter requires choices")
            return 0.0, float(len(choices) - 1)
        raise ValueError(f"Unsupported optimizable parameter type: {ptype}")

    def _build(self) -> None:
        for stage, keys, catalog in (
            ("preprocessing", self.preprocessing_keys, PREPROCESSING_CATALOG),
            ("miner", self.miner_keys, MINER_CATALOG),
        ):
            if not keys and stage == "preprocessing":
                continue
            self._add_variable(
                key=f"{stage}::selected",
                ptype="enum",
                min_val=0.0,
                max_val=float(len(keys) - 1),
                choices=keys,
            )

            for key in keys:
                spec = catalog[key]
                stage_variants = self.variants_by_miner[key] if stage == "miner" else spec.variants
                # Miners keep a variant gene even with a single variant.
                if stage == "miner" or len(stage_variants) > 1:
                    variant_choices = [variant.key for variant in stage_variants]
                    self._add_variable(
                        key=f"{stage}::{key}::variant",
                        ptype="enum",
                        min_val=0.0,
                        max_val=float(len(variant_choices) - 1),
                        choices=variant_choices,
                    )

                for param_name, param_spec in spec.parameters.items():
                    if not param_spec.optimize:
                        continue
                    # Only miners skip optimized string parameters; keep preprocessing validation.
                    if stage == "miner" and param_spec.ptype == "str":
                        continue
                    bounds = param_spec.bounds
                    if stage == "preprocessing":
                        bounds = adjusted_bounds(
                            key, param_name, bounds, self.log_path, xes_profile=self.xes_profile,
                        )
                    low, high = self._bounds_for_param(param_spec.ptype, bounds, param_spec.choices)
                    self._add_variable(
                        key=f"{stage}::{key}::param::{param_name}",
                        ptype=param_spec.ptype,
                        min_val=low,
                        max_val=high,
                        choices=param_spec.choices,
                    )

    def lower_bounds(self) -> List[float]:
        return [var.min_val for var in self.variables]

    def upper_bounds(self) -> List[float]:
        return [var.max_val for var in self.variables]

    def _get_raw(self, values: Sequence[float], key: str) -> float:
        return values[self.index_by_key[key]]

    def _decode_value(self, raw: float, ptype: str, bounds: Optional[Tuple[float, float]], choices: Optional[List[str]]) -> Any:
        if ptype == "float":
            low, high = bounds if bounds is not None else (0.0, 1.0)
            return float(min(max(raw, low), high))
        if ptype == "int":
            if bounds is None:
                raise ValueError("Integer parameter requires bounds")
            low, high = int(bounds[0]), int(bounds[1])
            return int(min(max(round(raw), low), high))
        if ptype == "bool":
            return raw >= 0.5
        if ptype == "enum":
            if not choices:
                raise ValueError("Enum parameter requires choices")
            idx = int(min(max(round(raw), 0), len(choices) - 1))
            return choices[idx]
        if ptype == "str":
            return str(raw)
        raise ValueError(f"Unsupported parameter type: {ptype}")

    def _decode_preprocessing(self, values: Sequence[float]) -> Dict[str, Any]:
        if not self.preprocessing_keys:
            return {}

        selected_key = self._decode_value(
            raw=self._get_raw(values, "preprocessing::selected"),
            ptype="enum",
            bounds=None,
            choices=self.preprocessing_keys,
        )
        prep_spec = PREPROCESSING_CATALOG[selected_key]

        if len(prep_spec.variants) > 1:
            variant_key = self._decode_value(
                raw=self._get_raw(values, f"preprocessing::{selected_key}::variant"),
                ptype="enum",
                bounds=None,
                choices=[variant.key for variant in prep_spec.variants],
            )
            variant = next(item for item in prep_spec.variants if item.key == variant_key)
        else:
            variant = prep_spec.variants[0]

        active_param_names = variant.parameters if variant.parameters else list(prep_spec.parameters.keys())
        params: Dict[str, Any] = {}
        for name in active_param_names:
            spec = prep_spec.parameters[name]
            if spec.optimize:
                index = self.index_by_key[f"preprocessing::{selected_key}::param::{name}"]
                variable = self.variables[index]
                bounds = (variable.min_val, variable.max_val) if self.xes_profile is not None else spec.bounds
                params[name] = self._decode_value(values[index], spec.ptype, bounds, spec.choices)
            else:
                params[name] = spec.default

        return {
            "key": selected_key,
            "method": prep_spec.method,
            "variant": variant.label,
            "parameters": params,
        }

    def _decode_miner(self, values: Sequence[float]) -> Dict[str, Any]:
        selected_key = self._decode_value(
            raw=self._get_raw(values, "miner::selected"),
            ptype="enum",
            bounds=None,
            choices=self.miner_keys,
        )
        miner_spec = MINER_CATALOG[selected_key]
        active_variants = self.variants_by_miner[selected_key]

        variant_key = self._decode_value(
            raw=self._get_raw(values, f"miner::{selected_key}::variant"),
            ptype="enum",
            bounds=None,
            choices=[variant.key for variant in active_variants],
        )
        variant = next(item for item in active_variants if item.key == variant_key)

        active_param_names = variant.parameters if variant.parameters else list(miner_spec.parameters.keys())
        params: Dict[str, Any] = {}
        for name in active_param_names:
            spec = miner_spec.parameters[name]
            if spec.optimize and spec.ptype != "str":
                raw = self._get_raw(values, f"miner::{selected_key}::param::{name}")
                params[name] = self._decode_value(raw, spec.ptype, spec.bounds, spec.choices)
            else:
                params[name] = spec.default

        # Conditional parameters for Hybrid ILP based on selected filter type.
        if selected_key == "hybrid_ilp" and "lp_filter" in params:
            active_for_filter = set(get_active_params_for_lp_filter(params["lp_filter"]))
            params = {name: value for name, value in params.items() if name in active_for_filter}

        return {
            "key": selected_key,
            "family": miner_spec.family,
            "variant": variant.label,
            "parameters": params,
        }

    def decode(self, values: Sequence[float]) -> Dict[str, Any]:
        pipeline = {"miner": self._decode_miner(values)}
        preprocessing = self._decode_preprocessing(values)
        if preprocessing:
            pipeline["preprocessing"] = preprocessing
        else:
            pipeline["preprocessings"] = []
        return pipeline
