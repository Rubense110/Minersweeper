"""Projection Log Filter preprocessing catalog."""

from ..base import parameter, parameters
from .base import PreprocessingSpec, VariantSpec


PROJECTION_FILTER_PARAMS = parameters({
    'keep_threshold_p': parameter('int', bounds=(1, 100), default=50, prom_field='keepThresholdP'),
})

PROJECTION_FILTER_VARIANTS = [
    VariantSpec(
        'projection_log_filter',
        'Projection Log Filter',
        prom_ref='ProjectionFilter.Default',
        parameters=list(PROJECTION_FILTER_PARAMS),
    ),
]

PROJECTION_FILTER_SPEC = PreprocessingSpec(
    key='projection_filter',
    method='Projection Log Filter',
    parameters=PROJECTION_FILTER_PARAMS,
    variants=PROJECTION_FILTER_VARIANTS,
    notes='Filterd event projection with Frequency + Filter in semantics; threshold 0 is invalid for optimization.',
)
