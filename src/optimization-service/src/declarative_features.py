"""Bounded, marking-aware facts for the experimental preference interview.

Behavioral facts refer to complete executions M0 -> any native Mf. A missing
witness in incomplete reachability never proves absence. No inserted tokens.
"""
from collections import defaultdict, deque
import networkx as nx

VERSION = 'declarative-v1'
MAX_STATES = 600
MAX_EDGES = 6000
MAX_TOKENS = 128
MAX_STEPS = 120000


def analyze_model(row, max_states=MAX_STATES, max_edges=MAX_EDGES, max_tokens=MAX_TOKENS):
    places = sorted(p['id'] for p in row['places'])
    index = {p: i for i, p in enumerate(places)}
    transitions = {t['id']: t for t in row['transitions']}
    labels = sorted({t.get('label') or '' for t in transitions.values() if not t['invisible']})
    inputs, outputs = defaultdict(lambda: defaultdict(int)), defaultdict(lambda: defaultdict(int))
    for a in row['arcs']:
        if a['source'] in index:
            inputs[a['target']][index[a['source']]] += a.get('weight', 1)
        else:
            outputs[a['source']][index[a['target']]] += a.get('weight', 1)
    def marking(entries):
        m = [0] * len(places)
        for e in entries: m[index[e['place_id']]] += e['tokens']
        return tuple(m)
    start = marking(row['initial_marking'])
    finals = {marking(m) for m in row['final_markings']}
    graph = nx.MultiDiGraph(); graph.add_node(start)
    pending = deque([start]); complete = True; steps = 0; edge_count = 0
    ordered = sorted(transitions)
    while pending and complete:
        m = pending.popleft()
        # Completion ends a trace at Mf; outgoing transitions from Mf do not
        # turn an already completed case into another process execution.
        if m in finals: continue
        for tid in ordered:
            steps += 1
            if steps > MAX_STEPS:
                complete = False; break
            if not all(m[i] >= w for i, w in inputs[tid].items()): continue
            n = list(m)
            for i,w in inputs[tid].items(): n[i] -= w
            for i,w in outputs[tid].items(): n[i] += w
            n = tuple(n)
            if sum(n) > max_tokens or edge_count >= max_edges or (n not in graph and len(graph) >= max_states):
                complete = False; break
            if n not in graph:
                graph.add_node(n); pending.append(n)
            graph.add_edge(m, n, transition=tid, label=None if transitions[tid]['invisible'] else (transitions[tid].get('label') or ''))
            edge_count += 1
    accepting = finals & set(graph)
    relevant = set(accepting)
    for final in accepting: relevant.update(nx.ancestors(graph, final))
    predecessors = defaultdict(set); visible_edges = defaultdict(list)
    for u,v,a in graph.edges(data=True):
        if u in relevant and v in relevant:
            predecessors[v].add(u)
            if a['label'] is not None: visible_edges[a['label']].append((u,v))
    # Without a complete state space, a negative result is unverified. Positive
    # witnesses in this subgraph still have a real completion from M0 to Mf.
    repeats = {}
    for label in labels:
        edges = visible_edges[label]
        sources = {u for u,v in edges}
        can_reach_source = set(sources)
        todo = list(sources)
        while todo:
            u = todo.pop()
            for previous in predecessors[u]:
                if previous not in can_reach_source:
                    can_reach_source.add(previous); todo.append(previous)
        witness = any(v in can_reach_source for u,v in edges)
        repeats[label] = True if witness else False if complete and accepting else None
    repeat_any = True if any(v is True for v in repeats.values()) else False if complete and accepting else None
    # Present in every complete execution: look for a completion after removing
    # every occurrence of the label (including distinct transitions with it).
    required = {}
    for label in labels:
        reached = {start}; todo = [start]; bypass = start in accepting
        while todo and not bypass:
            u = todo.pop()
            for _,v,a in graph.out_edges(u,data=True):
                if a['label'] == label or v in reached: continue
                reached.add(v); todo.append(v)
                if v in accepting: bypass = True; break
        required[label] = False if bypass else True if complete and accepting else None
    return {'activity_count': len(labels), 'labels': labels, 'repeat_any': repeat_any,
            'repeat': repeats, 'required': required,
            'behavior_complete': complete and bool(accepting), 'states': len(graph),
            'behavior_note': None if complete and accepting else 'No se completó la comprobación del comportamiento dentro de los límites; no se presupone una respuesta.'}
