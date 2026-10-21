"""Repair Log Filter preprocessing catalog."""

from ..base import parameter, parameters
from .base import PreprocessingSpec, VariantSpec


REPAIR_LOG_FILTER_PARAMS = parameters({
    'probability_of_removal_rl': parameter('float', bounds=(0.05, 0.25), default=0.15, prom_field='probabilityOfRemovalRL'),
    'subsequence_length_rl': parameter('int', bounds=(1, 3), default=2, prom_field='subsequenceLengthRL'),
})

REPAIR_LOG_FILTER_VARIANTS = [
    VariantSpec(
        'repair_log_filter_rlf',
        'Repair Log Filter (RLF)',
        prom_ref='RepairLogFilter.RLF',
        parameters=list(REPAIR_LOG_FILTER_PARAMS),
    ),
]

REPAIR_LOG_FILTER_SPEC = PreprocessingSpec(
    key='repair_log_filter',
    method='Repair Log Filter',
    parameters=REPAIR_LOG_FILTER_PARAMS,
    variants=REPAIR_LOG_FILTER_VARIANTS,
    notes='Repairs inconsistent fragments before discovery.',
)
