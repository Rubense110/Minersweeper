package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.evaluation.conformance.metrics.ConformanceMetric;
import com.minersweeper.javaservice.evaluation.conformance.metrics.EdgeLoadCentrality;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Metric identity and evaluation live together; computations remain lazy per request. */
public enum ConformanceMetricCatalog implements ConformanceMetric {
    PLACES("places", false, c -> c.getNet().getPlaces().size()),
    TRANSITIONS("transitions", false, c -> c.getNet().getTransitions().size()),
    ACTIVITIES("activities", false, c -> StructuralMetrics.activities(c.getNet())),
    ARCS("arcs", false, c -> c.getNet().getEdges().size()),
    T_EDGES("t_edges", false, c -> c.getNet().getEdges().size()),
    CYCL_COMPLX("cycl_complx", false, c -> StructuralMetrics.cyclomaticComplexity(c.getNet())),
    CFC("cfc", false, c -> StructuralMetrics.controlFlowComplexity(c.getNet())),
    ELC("elc", false, new EdgeLoadCentrality()::compute),
    RATIO("ratio", false, c -> StructuralMetrics.ratio(c.getNet())),
    JOINS("joins", false, c -> StructuralMetrics.branches(c.getNet(), true)),
    SPLITS("splits", false, c -> StructuralMetrics.branches(c.getNet(), false)),
    FITNESS("fitness", true, ConformanceComputation::getFitness),
    PRECISION("precision", true, ConformanceComputation::getPrecision),
    GENERALISATION("generalisation", true, ConformanceComputation::getGeneralisation),
    SIMPLICITY("simplicity", true, c -> StructuralMetrics.simplicity(c.getNet()));

    private static final Map<String, ConformanceMetric> METRICS_BY_KEY = new LinkedHashMap<>();

    static {
        for (ConformanceMetricCatalog entry : values()) {
            METRICS_BY_KEY.put(entry.key(), entry);
        }
    }

    @FunctionalInterface
    private interface Computation {
        double compute(ConformanceComputation computation) throws Exception;
    }

    private final String key;
    private final boolean boundedUnitInterval;
    private final Computation computation;

    ConformanceMetricCatalog(String key, boolean boundedUnitInterval, Computation computation) {
        this.key = key;
        this.boundedUnitInterval = boundedUnitInterval;
        this.computation = computation;
    }

    @Override public String key() { return key; }
    @Override public boolean boundedUnitInterval() { return boundedUnitInterval; }
    @Override public double compute(ConformanceComputation computation) throws Exception {
        return this.computation.compute(computation);
    }

    public ConformanceMetric metric() {
        return this;
    }

    public static Map<String, ConformanceMetric> metricsByKey() {
        return Collections.unmodifiableMap(METRICS_BY_KEY);
    }

    // All registered metrics are available in every conformance mode.
    public static List<String> canonicalizeRequestedMetrics(Iterable<String> requestedMetrics, ConformanceMode mode) {
        if (requestedMetrics == null) {
            throw new IllegalArgumentException("metrics must contain at least one metric");
        }
        Set<String> canonical = new LinkedHashSet<String>();
        for (String requestedMetric : requestedMetrics) {
            String canonicalMetric = canonicalMetricKey(requestedMetric);
            if (canonicalMetric == null) {
                throw new IllegalArgumentException("unsupported metric: " + requestedMetric);
            }
            canonical.add(canonicalMetric);
        }
        if (canonical.isEmpty()) {
            throw new IllegalArgumentException("metrics must contain at least one metric");
        }
        return new ArrayList<String>(canonical);
    }

    private static String canonicalMetricKey(String requestedMetric) {
        if (requestedMetric == null) {
            return null;
        }
        String metricKey = requestedMetric.trim();
        return METRICS_BY_KEY.containsKey(metricKey) ? metricKey : null;
    }
}
