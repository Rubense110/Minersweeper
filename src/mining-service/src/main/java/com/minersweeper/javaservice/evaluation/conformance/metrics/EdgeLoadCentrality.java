package com.minersweeper.javaservice.evaluation.conformance.metrics;

import com.minersweeper.javaservice.evaluation.conformance.ConformanceComputation;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.Arrays;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.PetrinetEdge;
import org.processmining.models.graphbased.directed.petrinet.PetrinetNode;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;

public class EdgeLoadCentrality implements ConformanceMetric {
    public static final String KEY = "elc";

    @Override
    public String key() {
        return KEY;
    }

    @Override
    public double compute(ConformanceComputation computation) {
        Petrinet net = computation.getNet();
        int edgeCount = net.getEdges().size();
        if (edgeCount == 0) {
            return 0.0;
        }

        CanonicalNetOrder order = new CanonicalNetOrder(net, null, null);
        double[] scores = rawDirectedEdgeLoad(net, order, edgeCount);
        Arrays.sort(scores);

        double totalLoad = 0.0;
        for (double score : scores) {
            if (Double.isFinite(score)) {
                totalLoad += score;
            }
        }
        return totalLoad / edgeCount;
    }

    @Override
    public boolean boundedUnitInterval() {
        return false;
    }

    private double[] rawDirectedEdgeLoad(Petrinet net, CanonicalNetOrder order, int edgeCount) {
        int vertexCount = net.getPlaces().size() + net.getTransitions().size();
        // Preserve the graph's original vertex iteration order for double sums.
        int[] sources = new int[vertexCount];
        int pos = 0;
        for (Place place : order.places()) sources[pos++] = order.index(place);
        for (Transition transition : order.transitions()) sources[pos++] = order.index(transition);

        int[] outgoing = new int[vertexCount + 1];
        int[] incoming = new int[vertexCount + 1];
        for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getEdges()) {
            outgoing[order.index(edge.getSource()) + 1]++;
            incoming[order.index(edge.getTarget()) + 1]++;
        }
        for (int i = 0; i < vertexCount; i++) {
            outgoing[i + 1] += outgoing[i];
            incoming[i + 1] += incoming[i];
        }
        int[] cursor = Arrays.copyOf(outgoing, vertexCount);
        int[] edgeTargets = new int[edgeCount];
        int[] edgeSources = new int[edgeCount];
        for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getEdges()) {
            int source = order.index(edge.getSource());
            edgeTargets[cursor[source]++] = order.index(edge.getTarget());
        }
        for (int i = 0; i < vertexCount; i++) {
            Arrays.sort(edgeTargets, outgoing[i], outgoing[i + 1]);
            Arrays.fill(edgeSources, outgoing[i], outgoing[i + 1], i);
        }
        int[] predecessorEdges = new int[edgeCount];
        double[] scores = new double[edgeCount];
        int[] queue = new int[vertexCount];
        int[] distance = new int[vertexCount];
        double[] pathCounts = new double[vertexCount];
        double[] dependency = new double[vertexCount];

        for (int source : sources) {
            ExecutionChecks.check();
            Arrays.fill(distance, -1);
            System.arraycopy(incoming, 0, cursor, 0, vertexCount);
            Arrays.fill(pathCounts, 0.0);
            Arrays.fill(dependency, 0.0);

            int queueHead = 0;
            int queueTail = 0;
            distance[source] = 0;
            pathCounts[source] = 1.0;
            queue[queueTail++] = source;

            while (queueHead < queueTail) {
                int vertex = queue[queueHead++];
                for (int edgeIndex = outgoing[vertex]; edgeIndex < outgoing[vertex + 1]; edgeIndex++) {
                    int target = edgeTargets[edgeIndex];
                    if (distance[target] < 0) {
                        distance[target] = distance[vertex] + 1;
                        queue[queueTail++] = target;
                    }
                    if (distance[target] == distance[vertex] + 1) {
                        pathCounts[target] += pathCounts[vertex];
                        predecessorEdges[cursor[target]++] = edgeIndex;
                    }
                }
            }

            while (queueTail > 0) {
                int target = queue[--queueTail];
                double targetPathCount = pathCounts[target];
                if (targetPathCount == 0.0) {
                    continue;
                }
                for (int i = incoming[target]; i < cursor[target]; i++) {
                    int edgeIndex = predecessorEdges[i];
                    int predecessor = edgeSources[edgeIndex];
                    double contribution = (pathCounts[predecessor] / targetPathCount) * (1.0 + dependency[target]);
                    scores[edgeIndex] += contribution;
                    dependency[predecessor] += contribution;
                }
            }
        }

        return scores;
    }
}
