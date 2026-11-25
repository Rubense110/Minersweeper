"""Dynamic declarative preference questions over the eligible final Pareto.

Stateless answers, equal rule weights, explicit unsupported facts and ties.
Copies remain selectable but do not give extra votes to question selection.
"""
from collections import Counter, OrderedDict
import hashlib
import json
import math
import os
from pathlib import Path
import threading
from xml.etree import ElementTree as ET

from declarative_features import VERSION, MAX_STATES, MAX_EDGES, MAX_TOKENS, MAX_STEPS, analyze_model
from model_exploration.analysis import prepare_models
from pareto import is_eligible_payload
from petri import GRAPH_FIELDS


def log_activities(experiment):
    """Optional exact catalog; never call a model-label union 'the event log'."""
    root = Path(os.getenv('LOGS_ROOT') or '/data/logs').resolve()
    path = Path(experiment.get('log_path') or '')
    path = (path if path.is_absolute() else root/path).resolve()
    if not path.is_relative_to(root) or not path.is_file() or path.suffix.lower() != '.xes' or path.stat().st_size > 64*1024*1024:
        return None
    expected = experiment.get('log_sha256')
    if not expected: return None  # A changed/unidentified log must not relabel history.
    with path.open('rb') as stream:
        if hashlib.file_digest(stream,'sha256').hexdigest() != expected: return None
    labels = set()
    try:
        for _,node in ET.iterparse(path,events=('end',)):
            tag = node.tag.split('}')[-1]
            if tag == 'event':
                for child in node:
                    if child.tag.split('}')[-1]=='string' and child.get('key')=='concept:name':
                        labels.add(child.get('value') or '')
                node.clear()
            elif tag == 'trace': node.clear()
    except (OSError,ET.ParseError): return None
    return sorted(labels)


class DeclarativeUnavailable(ValueError):
    pass


class DeclarativeSelector:
    def __init__(self, store):
        self.store = store
        self._lock = threading.Lock()
        self._cache = OrderedDict()
        self._logs = OrderedDict()

    def evaluate(self, experiment_id, payload):
        experiment = self.store.get_experiment(experiment_id)
        if not experiment.get('end_at'):
            raise DeclarativeUnavailable('La selección necesita un experimento terminado.')
        rows = [r for r in self.store.get_experiment_solutions(experiment_id, 'pareto')
                if r.get('is_pareto') and r.get('is_feasible') is True and is_eligible_payload(r)]
        if not rows or len(rows) > 500:
            raise DeclarativeUnavailable('Se necesita un Pareto final válido de entre 1 y 500 individuos.')
        originals = {eid: self.store.get_original_artifact(experiment_id, eid) for eid in {r['evaluation_id'] for r in rows}}
        models = prepare_models(rows, originals)
        # One bounded analysis at a time, shared by concurrent interview requests.
        with self._lock:
            candidates = []
            for model in models:
                source = {k:model[k] for k in GRAPH_FIELDS} | {'version': VERSION}
                key = hashlib.sha256(json.dumps(source, sort_keys=True).encode()).hexdigest()
                if key not in self._cache:
                    self._cache[key] = analyze_model(model)
                    if len(self._cache) > 512: self._cache.popitem(last=False)
                self._cache.move_to_end(key)
                candidates.append({'solution_id': model['solution_id'],
                    'digest': model.get('model_semantic_sha256') or key,
                    'facts': self._cache[key]})
            log_key = (experiment.get('log_path'), experiment.get('log_sha256'))
            if log_key not in self._logs:
                try:
                    self._logs[log_key] = log_activities(experiment)
                except OSError:
                    # The optional source log may be mounted without read
                    # permission; original-model selection must still work.
                    self._logs[log_key] = None
                if len(self._logs)>16: self._logs.popitem(last=False)
            log_labels = self._logs[log_key]
        front_version = hashlib.sha256(json.dumps([(c['solution_id'],c['digest'],c['facts']) for c in candidates],sort_keys=True).encode()).hexdigest()
        if payload.get('front_version') and payload['front_version'] != front_version:
            raise DeclarativeUnavailable('El frente ha cambiado. Reinicia las preguntas para usar los modelos actuales.')
        return interview(candidates, payload, experiment_id, front_version, log_labels)


def catalog(candidates, log_labels=None):
    labels = sorted({label for c in candidates for label in c['facts']['labels']} | set(log_labels or []))
    lo,hi = min(c['facts']['activity_count'] for c in candidates), max(c['facts']['activity_count'] for c in candidates)
    rules = [{'id':'activity_count', 'kind':'range', 'title':'¿Cuántas actividades quieres que contenga el modelo?',
              'help':'Cuenta etiquetas visibles distintas, no plazas ni transiciones invisibles. Puedes pedir un intervalo, incluso fuera del rango disponible.',
              'min':lo,'max':hi}]
    rules.append({'id':'repeat_any', 'kind':'boolean','title':'¿Tu proceso debe permitir repetir alguna actividad?',
                  'help':'Se comprueba si existe una ejecución completa desde el inicio hasta un final nativo en la que una misma etiqueta aparezca más de una vez.'})
    for label in labels:
        key = hashlib.sha256(label.encode()).hexdigest()[:24]
        rules.extend([
            {'id':'include:'+key,'kind':'boolean','label':label,'fact':'include',
             'title':f'¿Debe aparecer «{label}» en el modelo?',
             'help':'Presencia de la actividad en la red; no exige que ocurra en todos los casos.'},
            {'id':'required:'+key,'kind':'boolean','label':label,'fact':'required',
             'title':f'¿Debe ocurrir «{label}» en todos los casos completos?',
             'help':'Se comprueba si cada ejecución que alcanza un final nativo contiene esta actividad.'},
            {'id':'repeat:'+key,'kind':'boolean','label':label,'fact':'repeat',
             'title':f'¿Debe poder repetirse «{label}» dentro de un mismo caso?',
             'help':'Debe existir una ejecución completa que incluya esta actividad al menos dos veces.'},
        ])
    return rules


def fact(candidate, rule):
    f = candidate['facts']
    if rule['id'] in ('activity_count','repeat_any'): return f[rule['id']]
    label = rule['label']
    if rule['fact']=='include': return label in f['labels']
    # Absent activities cannot be mandatory or repeatable, even if behavior
    # exploration was incomplete for unrelated parts of the net.
    if label not in f['labels']: return False
    return f[rule['fact']].get(label)


def parse_answers(payload, rules):
    if not isinstance(payload, dict): raise ValueError('El cuerpo debe ser un objeto JSON.')
    answers = payload.get('answers', {})
    skipped = payload.get('skipped', [])
    if not isinstance(answers, dict) or len(answers)>100 or not isinstance(skipped,list) or len(skipped)>2000:
        raise ValueError('Respuestas o preguntas omitidas inválidas.')
    byid = {r['id']:r for r in rules}
    if any(not isinstance(k,str) or k not in byid for k in list(answers)+skipped):
        raise ValueError('Pregunta desconocida para este frente.')
    for key,value in answers.items():
        if byid[key]['kind']=='boolean':
            if type(value) is not bool: raise ValueError('Las respuestas sí/no deben ser booleanos.')
        else:
            if not isinstance(value,dict) or set(value)!={'min','max'}:
                raise ValueError('Indica mínimo y máximo de actividades.')
            low,high=value['min'],value['max']
            if type(low) is not int or type(high) is not int or not 0<=low<=high<=100000:
                raise ValueError('El intervalo de actividades debe contener enteros no negativos ordenados.')
    return answers,set(skipped)-set(answers)


def interview(candidates, payload, experiment_id=None, front_version=None, log_labels=None):
    rules = catalog(candidates, log_labels);byid={r['id']:r for r in rules}
    answers,skipped=parse_answers(payload,rules)
    def assess(c):
        checks=[]
        for key,wanted in answers.items():
            rule=byid[key];actual=fact(c,rule)
            if actual is None: distance=1.;status='unverified'
            elif rule['kind']=='range':
                gap=max(wanted['min']-actual,0,actual-wanted['max'])
                scale=max(1,rule['max']-rule['min'],wanted['max']-wanted['min'])
                distance=gap/(gap+scale) if gap else 0.
                status='satisfied' if gap==0 else 'conflict'
            else:
                distance=float(actual != wanted);status='satisfied' if not distance else 'conflict'
            checks.append({'rule_id':key,'title':rule['title'],'wanted':wanted,'actual':actual,'status':status,'distance':distance})
        distance=sum(r['distance'] for r in checks)/max(1,len(checks))
        return {**c,'distance':distance,'exact':all(r['status']=='satisfied' for r in checks),
                'unverified':sum(r['status']=='unverified' for r in checks),'checks':checks}
    ranked=sorted((assess(c) for c in candidates),key=lambda c:(c['distance'],c['unverified'],c['digest'],str(c['solution_id'])))
    exact=[c for c in ranked if c['exact']]
    best=[c for c in ranked if math.isclose(c['distance'],ranked[0]['distance'],rel_tol=0,abs_tol=1e-12) and c['unverified']==ranked[0]['unverified']]
    pool=exact or best
    # Question utility is Gini split of known facts, counting each original
    # structure once. Unknowns reduce utility; they are never false answers.
    unique={c['digest']:c for c in pool};remaining=[]
    for rule in rules:
        if rule['id'] in answers or rule['id'] in skipped: continue
        values=[fact(c,rule) for c in unique.values()]
        counts=Counter(v for v in values if v is not None)
        if len(counts)<2: continue
        known=sum(counts.values());utility=(1-sum((n/known)**2 for n in counts.values()))*known/len(values)
        question={**rule,'distribution':[{'value':v,'models':n} for v,n in sorted(counts.items())],
                  'unverified_models':len(values)-known,'utility':utility}
        remaining.append(question)
    remaining.sort(key=lambda r:(-r['utility'],0 if r['id']=='activity_count' else 1,r['id']))
    return {'method':VERSION,'experiment_id':experiment_id,'front_version':front_version,'answers':answers,
            'answer_labels':{key:byid[key]['title'] for key in answers},'skipped':sorted(skipped),
            'candidate_count':len(candidates),'structure_count':len({c['digest'] for c in candidates}),
            'exact_count':len(exact),'nearest_count':len(best),'selected_solution_id':ranked[0]['solution_id'],
            'suggestions':ranked,'next_question':remaining[0] if remaining else None,
            'available_questions':remaining,'rules':rules,'activity_labels':sorted({l for c in candidates for l in c['facts']['labels']}),
            'log_activity_count':len(log_labels) if log_labels is not None else None,
            'available_activity_range':{'min':byid['activity_count']['min'],'max':byid['activity_count']['max']},
            'finished':not remaining,'distance_policy':'equal_rules_normalized_count_v1',
            'analysis_limits':{'states':MAX_STATES,'edges':MAX_EDGES,'tokens':MAX_TOKENS,'transition_checks':MAX_STEPS},
            'synthesis_available':False}
