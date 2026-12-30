"""Yin Yang appendix definitions on directed sequence-flow multigraphs.

Edge identity matters; shortest paths have unit length.

Ported from docs/estudios/yinyang-bpmn-20261105/metrics.py. Definitions: appendix
of Automatic learning of interpretable rules to assess process model familiarity
(Ramos Gutierrez et al., manuscript 2026-05-15), CFC p.19, ELC pp.21-22, T p.29.
"""
from collections import deque
from fractions import Fraction

import _native


def adjacency(nodes, edges):
    out={n:[] for n in nodes}
    for i,(a,b) in enumerate(edges):
        if a not in out or b not in out:raise ValueError('unknown edge endpoint')
        out[a].append((b,i))
    return out


def elc_distance_identity(nodes, edges):
    """Exact mean sum of shortest-path fractions = sum of finite ordered distances / |E|.

    Summing the fractions over edges for a fixed reachable (s,t) gives d(s,t),
    since every shortest path has that length. No path-count approximation.
    Unreachable pairs contribute zero, s=t contributes zero. No pair normalization.
    """
    if not edges:raise ValueError('ELC undefined for an edgeless graph')
    if _native.lib and isinstance(nodes, (list, tuple, range, set, frozenset, dict)):
        result = _native.distances(nodes, edges)
        if result is not None:
            total, reachable_pairs = result
            return Fraction(total, len(edges)), total, reachable_pairs
    out=adjacency(nodes,edges);total=0;reachable_pairs=0
    for source in nodes:
        distance={source:0};queue=deque([source])
        while queue:
            node=queue.popleft()
            for target,_ in out[node]:
                if target not in distance:
                    distance[target]=distance[node]+1;queue.append(target)
        total+=sum(distance.values());reachable_pairs+=len(distance)-1
    return Fraction(total,len(edges)),total,reachable_pairs


def edge_fractions_brandes(nodes,edges):
    """Independent per-edge exact Brandes, counting parallel edges as distinct paths."""
    out=adjacency(nodes,edges);score=[Fraction(0) for _ in edges]
    for source in nodes:
        distance={source:0};sigma={n:0 for n in nodes};sigma[source]=1
        pred={n:[] for n in nodes};queue=deque([source]);stack=[]
        while queue:
            node=queue.popleft();stack.append(node)
            for target,e in out[node]:
                if target not in distance:distance[target]=distance[node]+1;queue.append(target)
                if distance[target]==distance[node]+1:
                    sigma[target]+=sigma[node];pred[target].append((node,e))
        dep={n:Fraction(0) for n in nodes}
        for target in reversed(stack):
            for predecessor,e in pred[target]:
                contribution=Fraction(sigma[predecessor],sigma[target])*(1+dep[target])
                score[e]+=contribution;dep[predecessor]+=contribution
    return score


def cfc(gateways):
    """All gateways, including joins and auxiliaries; outgoing sequence-flow count l."""
    total=0
    for kind,l in gateways:
        if kind in ('ExclusiveGateway','ComplexGateway'):total+=1
        elif kind in ('InclusiveGateway','EventBasedGateway'):total+=l
        elif kind=='ParallelGateway':total+=2**l-1
        else:raise ValueError('unsupported gateway class: '+kind)
    return total


def branch(elc,cfc_value,t):
    a=elc<=Fraction(275,2);b=cfc_value>69 and t<=178
    return ('both' if a and b else 'elc_only' if a else 'cfc_t_only' if b else 'neither')


def classify(elc,cfc_value,t):return branch(elc,cfc_value,t)!='neither'
