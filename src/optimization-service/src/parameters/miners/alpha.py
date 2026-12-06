"""Alpha Miner family catalog."""

from ..base import parameter, parameters
from .base import MinerSpec, VariantSpec


ALPHA_PARAMS = parameters({
    'alpha_version': parameter(
        'enum',
        choices=['CLASSIC', 'PLUS', 'PLUS_PLUS', 'ROBUST'],
        default='CLASSIC',
        prom_field='AlphaMinerParameters.version',
        optimize=False,
    ),
    'ignore_length_one_loops': parameter('bool', default=False, prom_field='AlphaPlusMinerParameters.ignoreLengthOneLoops'),
    'causal_threshold': parameter('float', bounds=(0.0, 1.0), prom_field='AlphaRobustMinerParameters.causalThreshold'),
    'noise_threshold_least_freq': parameter('float', bounds=(0.0, 1.0), prom_field='AlphaRobustMinerParameters.noiseThresholdLeastFreq'),
    'noise_threshold_most_freq': parameter('float', bounds=(0.0, 1.0), prom_field='AlphaRobustMinerParameters.noiseThresholdMostFreq'),
    'realizability_threshold': parameter(
        'float',
        bounds=(0.0, 1.0),
        prom_field='RealizablePlacesParameters.realizabilityThreshold',
        optimize=False,
    ),
    'unrealizable_traces_threshold': parameter(
        'float',
        bounds=(0.0, 1.0),
        prom_field='RealizablePlacesParameters.unrealizableTracesThreshold',
        optimize=False,
    ),
})

ALPHA_VARIANTS = [
    VariantSpec('classic', 'Alpha', prom_ref='AlphaVersion.CLASSIC', parameters=['alpha_version']),
    VariantSpec(
        'plus',
        'Alpha+',
        prom_ref='AlphaVersion.PLUS',
        parameters=['alpha_version', 'ignore_length_one_loops'],
    ),
    VariantSpec(
        'plus_plus',
        'Alpha++',
        prom_ref='AlphaVersion.PLUS_PLUS',
        parameters=['alpha_version', 'ignore_length_one_loops'],
    ),
    VariantSpec(
        'robust',
        'AlphaR',
        prom_ref='AlphaVersion.ROBUST',
        parameters=['alpha_version', 'causal_threshold', 'noise_threshold_least_freq', 'noise_threshold_most_freq'],
    ),
]

ALPHA_SPEC = MinerSpec(
    key='alpha',
    family='alpha',
    prom_package='org.processmining.alphaminer',
    parameters=ALPHA_PARAMS,
    variants=ALPHA_VARIANTS,
    notes='Alpha Miner family with AlphaVersion enum and robust parameters.',
)
