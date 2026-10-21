"""Original graph fixtures shared by exploration, BPMN and round-trip tests."""
import test_support
from datetime import datetime, timezone
import tempfile
import unittest
from job_store import JobStore
from model_exploration.analysis import prepare_models


class ExplorationStoreTestCase(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.store = JobStore('sqlite:///' + self.directory.name + '/test.db')
        self.addCleanup(self.store.engine.dispose)


def source(sid, labels=('A', 'B'), invisible=False, weight=1, finals=None):
    places = [{'id': f'p{i}', 'label': f'p{i}'} for i in range(len(labels) + 1)]
    transitions = [{'id': f't{i}', 'label': label, 'invisible': invisible and i == 0} for i, label in enumerate(labels)]
    arcs = []
    for i in range(len(labels)):
        arcs.extend([{'id': f'a{i}i', 'source': f'p{i}', 'target': f't{i}', 'weight': weight},
                     {'id': f'a{i}o', 'source': f't{i}', 'target': f'p{i+1}', 'weight': weight}])
    initial = [{'place_id': 'p0', 'tokens': weight}]
    finals = finals or [[{'place_id': f'p{len(labels)}', 'tokens': weight}]]
    visible = sum(not t['invisible'] for t in transitions)
    violations = ([] if visible else ['NO_VISIBLE_TRANSITIONS']) + ([] if len(finals) == 1 else ['MULTIPLE_FINAL_MARKINGS'])
    row = {'solution_id': sid, 'experiment_id': 'original-exp', 'evaluation_id': f'e-{sid}',
           'places': places, 'transitions': transitions, 'arcs': arcs, 'initial_marking': initial,
           'final_marking': finals[0], 'final_markings': finals, 'model_schema_version': 3,
           'visible_transition_count': visible, 'is_feasible': not violations,
           'constraint_violations': violations, 'metrics': {'fitness': .9, 'precision': .8}, 'metrics_status': 'computed', 'is_pareto': True}
    metadata = {k: row[k] for k in ('evaluation_id', 'model_schema_version', 'transitions', 'initial_marking', 'final_marking', 'final_markings', 'visible_transition_count', 'is_feasible', 'constraint_violations', 'metrics_status')}
    pnml = '<pnml><net id="n"><page id="page">' + ''.join(f'<place id="{p["id"]}"/>' for p in places)
    pnml += ''.join(f'<transition id="{t["id"]}"/>' for t in transitions)
    pnml += ''.join(f'<arc id="{a["id"]}" source="{a["source"]}" target="{a["target"]}"><inscription><text>{a["weight"]}</text></inscription></arc>' for a in arcs)
    pnml += '</page></net></pnml>\n'
    row['original_pnml'] = pnml
    row['original_metadata'] = metadata
    return row


def data():
    now = datetime.now(timezone.utc)
    return {'experiment_id': 'original-exp', 'experiment_name': 'Test', 'start_at': now, 'end_at': now,
            'max_evals': 100, 'pop_size': 3, 'workers': 1, 'log_path': 'log.xes'}


def models(rows):
    return prepare_models(rows, {r['evaluation_id']: {'pnml': r['original_pnml'], 'metadata': r['original_metadata']} for r in rows})


def reseal(row):
    """Rebuild test source bytes after mutating a graph; never production PNML."""
    row['visible_transition_count'] = sum(not t['invisible'] for t in row['transitions'])
    row['original_metadata'].update({k: row[k] for k in ('transitions', 'initial_marking', 'final_marking', 'final_markings', 'visible_transition_count')})
    row['original_pnml'] = '<pnml><net id="n"><page id="page">' + ''.join(f'<place id="{p["id"]}"/>' for p in row['places'])
    row['original_pnml'] += ''.join(f'<transition id="{t["id"]}"/>' for t in row['transitions'])
    row['original_pnml'] += ''.join(f'<arc id="{a["id"]}" source="{a["source"]}" target="{a["target"]}"><inscription><text>{a.get("weight",1)}</text></inscription></arc>' for a in row['arcs'])
    row['original_pnml'] += '</page></net></pnml>'
    return row
