"""Offline regression against 1,014 frozen structures. No discovery or optimization.

The numeric kernel reproduces all study results. The public input validator must
reject the six repeated-token final markings rather than pretending compatibility.
"""
import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'src'))
from familiarity import LEGACY_EVALUATOR_VERSION, YinYangBPMNEvaluator, compute_bpmn_metrics
from petri import _ensure_pm4py_loaded


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--study-dir', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    study = args.study_dir.resolve()
    output = args.output.resolve()
    if output.is_relative_to(study):
        parser.error('Output must be outside the frozen study directory')
    models = json.loads((study / 'models.json').read_text())
    selected = sorted((h, r) for h, r in models.items() if r['final_copies'])
    assert len(selected) == 1014
    evaluator = YinYangBPMNEvaluator(normalize=False)
    _ensure_pm4py_loaded()
    import pm4py
    rows = []
    for i, (h, record) in enumerate(selected, 1):
        path = study / 'corpus' / f'{h}.pnml'
        raw = path.read_bytes()
        assert hashlib.sha256(raw).hexdigest() == record['pnml_sha256']
        expected = json.loads((study / 'results' / f'{h}.json').read_text())
        net, initial, final = pm4py.read_pnml(str(path), auto_guess_final_marking=False)
        numeric = compute_bpmn_metrics(net, initial, final, normalize=False)
        matches = (math.isclose(numeric['metrics']['elc'], expected['bpmn_elc'], rel_tol=0, abs_tol=1e-12)
                   and numeric['metrics']['cfc'] == expected['bpmn_cfc']
                   and numeric['metrics']['t'] == expected['bpmn_t']
                   and numeric['classification'] == ('GOOD' if expected['bpmn_good'] else 'BAD')
                   and numeric['branch'] == expected['bpmn_branch'])
        assert matches, h
        incompatible_final = any(e['tokens'] != 1 for e in record['native']['final_marking'])
        error = None
        try:
            admitted = evaluator.evaluate_artifact({**record['native'], 'pnml': raw.decode('utf-8')})
        except ValueError as exc:
            error = str(exc)
            assert incompatible_final and 'repeated-token final' in error, (h, error)
        else:
            assert not incompatible_final, h
            assert admitted['metrics'] == numeric['metrics']
            assert admitted['classification'] == numeric['classification']
        rows.append(dict(model=h, copies=record['final_copies'], numeric_matches_study=matches,
            elc=numeric['metrics']['elc'], cfc=numeric['metrics']['cfc'], t=numeric['metrics']['t'],
            study_classification=numeric['classification'],
            production_status='error' if error else 'computed',
            production_classification=None if error else numeric['classification'],
            technical_error=error, evaluator_version=LEGACY_EVALUATOR_VERSION))
        if i % 200 == 0:
            print(f'{i}/{len(selected)} numeric matches; compatibility checked', flush=True)
    assert sum(r['production_status'] == 'error' for r in rows) == 6
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open('w', newline='') as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    print(json.dumps(dict(structures=len(rows), numeric_matches=len(rows),
        admitted=1008, technical_errors=6, error_copies=sum(r['copies'] for r in rows if r['technical_error']),
        version=LEGACY_EVALUATOR_VERSION, output=str(output))), flush=True)


if __name__ == '__main__':
    main()
