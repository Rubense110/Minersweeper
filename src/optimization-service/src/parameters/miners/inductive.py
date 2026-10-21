"""Inductive Miner family catalog."""

from ..base import parameter, parameters
from .base import MinerSpec, VariantSpec


INDUCTIVE_PARAMS = parameters({
    'noise_threshold': parameter('float', bounds=(0.0, 1.0), default=0.2, prom_field='MiningParametersAbstract.noiseThreshold'),
    'is_debug': parameter('bool', default=False, prom_field='MiningParametersAbstract.isDebug', optimize=False),
    'use_multithreading': parameter('bool', default=True, prom_field='MiningParametersAbstract.isUseMultithreading', optimize=False),
})

INDUCTIVE_COMMON_PARAMS = ["is_debug", "use_multithreading"]

INDUCTIVE_NOISE_PARAMS = ["noise_threshold"]

INDUCTIVE_VARIANTS = [
    VariantSpec(
        'im',
        'Inductive Miner (IM)',
        prom_ref='MiningParametersIM',
        parameters=['is_debug', 'use_multithreading'],
    ),
    VariantSpec(
        'imf',
        'Inductive Miner - infrequent (IMf)',
        prom_ref='MiningParametersIMInfrequent',
        parameters=['is_debug', 'use_multithreading', 'noise_threshold'],
    ),
    VariantSpec(
        'imlc',
        'Inductive Miner - life cycle (IMlc)',
        prom_ref='MiningParametersIMLifeCycle',
        parameters=['is_debug', 'use_multithreading'],
    ),
    VariantSpec(
        'imflc',
        'Inductive Miner - infrequent & life cycle (IMflc)',
        prom_ref='MiningParametersIMInfrequentLifeCycle',
        parameters=['is_debug', 'use_multithreading', 'noise_threshold'],
    ),
    VariantSpec(
        'impt',
        'Inductive Miner - partial traces (IMpt)',
        prom_ref='MiningParametersIMPartialTraces',
        parameters=['is_debug', 'use_multithreading'],
    ),
    VariantSpec(
        'imfpt',
        'Inductive Miner - infrequent & partial traces (IMfpt)',
        prom_ref='MiningParametersIMInfrequentPartialTraces',
        parameters=['is_debug', 'use_multithreading', 'noise_threshold'],
    ),
    VariantSpec(
        'imfpta',
        'Inductive Miner - infrequent & partial traces Ali (IMfpta)',
        prom_ref='MiningParametersIMInfrequentPartialTracesAli',
        parameters=['is_debug', 'use_multithreading', 'noise_threshold'],
    ),
]

INDUCTIVE_SPEC = MinerSpec(
    key='inductive',
    family='inductive',
    prom_package='org.processmining.plugins.inductiveminer2',
    parameters=INDUCTIVE_PARAMS,
    variants=INDUCTIVE_VARIANTS,
    notes='Inductive Miner v2 variants (IM, IMf, IMlc, IMflc, IMpt, IMfpt, IMfpta).',
)
