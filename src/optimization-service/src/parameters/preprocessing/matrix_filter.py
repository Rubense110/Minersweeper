"""Matrix Filter preprocessing catalog."""

from ..base import parameter, parameters
from .base import PreprocessingSpec, VariantSpec


MATRIX_FILTER_PARAMS = parameters({
    'probability_of_removal_mf': parameter('float', bounds=(0.05, 0.25), default=0.15, prom_field='probabilityOfRemovalMF'),
    'subsequence_length_mf': parameter('int', bounds=(1, 3), default=2, prom_field='subsequenceLengthMF'),
})

MATRIX_FILTER_VARIANTS = [
    VariantSpec(
        'conditional_probabilities_mf',
        'Conditional Probabilities (MF)',
        prom_ref='MatrixFilter.ConditionalProbabilities',
        parameters=list(MATRIX_FILTER_PARAMS),
    ),
]

MATRIX_FILTER_SPEC = PreprocessingSpec(
    key='matrix_filter',
    method='Matrix Filtering',
    parameters=MATRIX_FILTER_PARAMS,
    variants=MATRIX_FILTER_VARIANTS,
    notes='Matrix-based trace repair/filtering stage.',
)
