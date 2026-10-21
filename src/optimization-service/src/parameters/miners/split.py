"""Split Miner family catalog."""

from ..base import parameter, parameters
from .base import MinerSpec, VariantSpec


SPLIT_PARAMS = parameters({
    'epsilon': parameter('float', bounds=(0.0, 1.0), default=0.5, prom_field='SplitMiner.epsilon'),
    'eta': parameter('float', bounds=(0.0, 1.0), default=0.5, prom_field='SplitMiner.eta'),
})

SPLIT_PARAM_NAMES = list(SPLIT_PARAMS.keys())

SPLIT_VARIANTS = [
    VariantSpec('sm', 'Split Miner', prom_ref='SplitMiner', parameters=list(SPLIT_PARAMS)),
]

SPLIT_SPEC = MinerSpec(
    key='split',
    family='split',
    prom_package='processmining.splitminer',
    parameters=SPLIT_PARAMS,
    variants=SPLIT_VARIANTS,
    notes='Split Miner 1.7.1 with minimal optimization parameters (epsilon, eta).',
)
