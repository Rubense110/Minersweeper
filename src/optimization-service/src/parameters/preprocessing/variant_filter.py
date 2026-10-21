"""Variant Log Filter preprocessing catalog."""

from ..base import parameter, parameters
from .base import PreprocessingSpec, VariantSpec


VARIANT_FILTER_PARAMS = parameters({
    'keep_threshold_vf': parameter('int', bounds=(1, 100), default=50, prom_field='keepThresholdVF'),
})

VARIANT_FILTER_VARIANTS = [
    VariantSpec(
        'variant_log_filter',
        'Variant Log Filter',
        prom_ref='VariantFilter.Default',
        parameters=list(VARIANT_FILTER_PARAMS),
    ),
]

VARIANT_FILTER_SPEC = PreprocessingSpec(
    key='variant_filter',
    method='Variant Log Filter',
    parameters=VARIANT_FILTER_PARAMS,
    variants=VARIANT_FILTER_VARIANTS,
    notes='LogFiltering variant coverage percentage; effective minimum is log-dependent and repaired before evaluation.',
)
