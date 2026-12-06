import test_support
import unittest
import itertools
import random
from fractions import Fraction
import networkx as nx
from yinyang_metrics import *


def enumerate_shortest_edge_paths(nodes,edges):
    out=adjacency(nodes,edges);scores=[Fraction(0) for _ in edges]
    for s,t in itertools.permutations(nodes,2):
        queue=deque([(s,[])]);found=[];shortest=None
        while queue:
            n,path=queue.popleft()
            if shortest is not None and len(path)>shortest:break
            if n==t:found.append(path);shortest=len(path);continue
            if len(path)>=len(nodes)-1:continue
            for v,e in out[n]:
                if e not in path:queue.append((v,path+[e]))
        for path in found:
            for e in path:scores[e]+=Fraction(1,len(found))
    return scores

class AppendixMetricTests(unittest.TestCase):
    def test_directed_chain(self):
        self.assertEqual(Fraction(10,3),elc_distance_identity(range(4),[(0,1),(1,2),(2,3)])[0])
    def test_diamond_and_parallel_edges(self):
        for edges in [[(0,1),(0,2),(1,3),(2,3)],[(0,1),(0,1),(1,3),(0,2),(2,3)],[(0,1),(1,0),(1,1),(1,2)]]:
            scores=enumerate_shortest_edge_paths(range(4),edges)
            self.assertEqual(scores,edge_fractions_brandes(range(4),edges))
            self.assertEqual(sum(scores)/len(edges),elc_distance_identity(range(4),edges)[0])
    def test_unreachable_and_loops(self):
        self.assertEqual(Fraction(1,2),elc_distance_identity(range(3),[(0,1),(2,2)])[0])
    def test_random_graphs_against_independent_algorithms(self):
        rng=random.Random(20261105)
        for _ in range(80):
            n=rng.randrange(2,7);nodes=list(range(n));edges=[(a,b) for a in nodes for b in nodes if a!=b and rng.random()<.25]
            if not edges:edges=[(0,1)]
            g=nx.DiGraph();g.add_nodes_from(nodes);g.add_edges_from(edges)
            vector=nx.edge_betweenness_centrality(g,normalized=False)
            exact=edge_fractions_brandes(nodes,edges)
            self.assertTrue(all(abs(float(v)-vector[e])<1e-12 for e,v in zip(edges,exact)))
            self.assertEqual(sum(exact)/len(edges),elc_distance_identity(nodes,edges)[0])
        for _ in range(25):
            nodes=list(range(4));edges=[(rng.randrange(4),rng.randrange(4)) for _ in range(5)]
            self.assertEqual(enumerate_shortest_edge_paths(nodes,edges),edge_fractions_brandes(nodes,edges))
    def test_appendix_gateway_weights_include_joins(self):
        self.assertEqual(1+1+3+2+7,cfc([('ExclusiveGateway',7),('ComplexGateway',0),('InclusiveGateway',3),('EventBasedGateway',2),('ParallelGateway',3)]))
        self.assertEqual(1,cfc([('ParallelGateway',1)]))
        self.assertEqual(0,cfc([('ParallelGateway',0)]))
    def test_rule_boundaries(self):
        self.assertTrue(classify(Fraction(275,2),0,999))
        self.assertFalse(classify(Fraction(275,2)+Fraction(1,10**9),69,178))
        self.assertTrue(classify(138,70,178))
        self.assertFalse(classify(138,70,179))
        self.assertEqual('both',branch(100,70,100))
    def test_no_edges_raises_a_technical_error(self):
        with self.assertRaises(ValueError):elc_distance_identity([0],[])
    def test_not_networkx_demonstration_edge_load(self):
        graph=nx.DiGraph([(0,1),(1,2)])
        exact=edge_fractions_brandes(list(graph),list(graph.edges))
        load=nx.edge_load_centrality(graph)
        self.assertNotEqual([float(x) for x in exact],[load[e] for e in graph.edges])

if __name__=='__main__':unittest.main()
