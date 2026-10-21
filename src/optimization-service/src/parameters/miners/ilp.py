"""ILP Miner family catalog."""

from ..base import parameter, parameters
from .base import MinerSpec, VariantSpec


ILP_PARAMS = parameters({
    'solver_type': parameter(
        'enum',
        choices=['CPLEX', 'JAVAILP_CPLEX', 'JAVAILP_LPSOLVE'],
        default='JAVAILP_LPSOLVE',
        prom_field='ILPMinerSettings.SolverType',
        optimize=False,
    ),
    'license_dir': parameter(
        'str',
        default='c:\\ILOG\\ILM',
        prom_field='ILPMinerSettings.SolverSetting.LICENSE_DIR',
        optimize=False,
    ),
    'search_type': parameter(
        'enum',
        choices=['BASIC', 'PER_CD', 'PER_TRANSITION', 'PRE_PER_TRANSITION', 'POST_PER_TRANSITION'],
        default='PER_CD',
        prom_field='PetriNetILPModelSettings.searchType',
    ),
    'separate_initial_places': parameter('bool', default=True, prom_field='PetriNetILPModelSettings.separateInitialPlaces'),
    'fitness': parameter('float', bounds=(0.0, 1.0), default=0.0, prom_field='PetriNetVariableFitnessILPModelSettings.fitness'),
})

ILP_COMMON_PARAMS = ["solver_type", "license_dir"]

ILP_VARIANTS = [
    VariantSpec(
        'petri_net',
        'Petri Net ILP',
        prom_ref='PetriNetILPModel',
        parameters=['solver_type', 'license_dir', 'search_type', 'separate_initial_places'],
    ),
    VariantSpec(
        'petri_net_variable_fitness',
        'Petri Net ILP (variable fitness)',
        prom_ref='PetriNetVariableFitnessILPModel',
        parameters=list(ILP_PARAMS),
    ),
]

ILP_SPEC = MinerSpec(
    key='ilp',
    family='ilp',
    prom_package='org.processmining.plugins.ilpminer',
    parameters=ILP_PARAMS,
    variants=ILP_VARIANTS,
    notes='ILP Miner settings and PetriNet ILP model variants.',
)
