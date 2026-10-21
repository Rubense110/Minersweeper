"""Heuristics Miner family catalog."""

from ..base import parameter, parameters
from .base import MinerSpec, VariantSpec


HEURISTICS_PARAMS = parameters({
    'relative_to_best_threshold': parameter(
        'float',
        bounds=(0.0, 1.0),
        default=0.05,
        prom_field='HeuristicsMinerSettings.relativeToBestThreshold',
    ),
    'positive_observation_threshold': parameter(
        'int',
        bounds=(1, 1000),
        default=1,
        prom_field='HeuristicsMinerSettings.positiveObservationThreshold',
    ),
    'dependency_threshold': parameter('float', bounds=(0.0, 1.0), default=0.9, prom_field='HeuristicsMinerSettings.dependencyThreshold'),
    'l1l_threshold': parameter('float', bounds=(0.0, 1.0), default=0.9, prom_field='HeuristicsMinerSettings.l1lThreshold'),
    'l2l_threshold': parameter('float', bounds=(0.0, 1.0), default=0.9, prom_field='HeuristicsMinerSettings.l2lThreshold'),
    'long_distance_threshold': parameter(
        'float',
        bounds=(0.0, 1.0),
        default=0.9,
        prom_field='HeuristicsMinerSettings.longDistanceThreshold',
    ),
    'dependency_divisor': parameter('int', bounds=(1, 10), default=1, prom_field='HeuristicsMinerSettings.dependencyDivisor'),
    'and_threshold': parameter('float', bounds=(0.0, 1.0), default=0.1, prom_field='HeuristicsMinerSettings.andThreshold'),
    'extra_info': parameter('bool', default=False, prom_field='HeuristicsMinerSettings.extraInfo', optimize=False),
    'use_all_connected_heuristics': parameter('bool', default=True, prom_field='HeuristicsMinerSettings.useAllConnectedHeuristics'),
    'use_long_distance_dependency': parameter('bool', default=False, prom_field='HeuristicsMinerSettings.useLongDistanceDependency'),
    'check_best_against_l2l': parameter('bool', default=True, prom_field='HeuristicsMinerSettings.checkBestAgainstL2L'),
})

HEURISTICS_PARAM_NAMES = list(HEURISTICS_PARAMS.keys())

HEURISTICS_VARIANTS = [
    VariantSpec('hm', 'Heuristics Miner', prom_ref='HeuristicsMiner', parameters=list(HEURISTICS_PARAMS)),
    VariantSpec(
        'fhm',
        'Flexible Heuristics Miner',
        prom_ref='FlexibleHeuristicsMiner',
        parameters=list(HEURISTICS_PARAMS),
    ),
]

HEURISTICS_SPEC = MinerSpec(
    key='heuristics',
    family='heuristics',
    prom_package='org.processmining.plugins.heuristicsnet',
    parameters=HEURISTICS_PARAMS,
    variants=HEURISTICS_VARIANTS,
    notes='Heuristics Miner settings apply to both HM and Flexible HM.',
)
