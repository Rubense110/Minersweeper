package com.minersweeper.javaservice.evaluation.discovery;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.semantics.petrinet.Marking;

public final class DiscoveryArtifact {
    private final Petrinet net;
    private final Marking initialMarking;
    private final List<Marking> finalMarkings;
    private java.util.Map<String,String> discoveryMetadata = java.util.Collections.emptyMap();

    public DiscoveryArtifact withDiscoveryMetadata(java.util.Map<String,String> metadata) {
        discoveryMetadata = java.util.Collections.unmodifiableMap(
            new java.util.LinkedHashMap<String,String>(metadata));
        return this;
    }

    public java.util.Map<String,String> getDiscoveryMetadata() { return discoveryMetadata; }

    public DiscoveryArtifact(Petrinet net, Marking initialMarking, List<Marking> finalMarkings) {
        if (net == null || initialMarking == null || finalMarkings == null || finalMarkings.isEmpty()) {
            throw new IllegalArgumentException("Discovery artifact requires Petri-net semantics");
        }
        this.net = net;
        this.initialMarking = initialMarking;
        this.finalMarkings = Collections.unmodifiableList(new ArrayList<Marking>(finalMarkings));
    }

    public Petrinet getNet() {
        return net;
    }

    public Marking getInitialMarking() {
        return initialMarking;
    }

    public Marking getFinalMarking() {
        return finalMarkings.get(0);
    }

    public List<Marking> getFinalMarkings() {
        return finalMarkings;
    }
}
