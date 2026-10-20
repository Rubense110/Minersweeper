package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.evaluation.conformance.metrics.ConformanceMetric;
import com.minersweeper.javaservice.evaluation.conformance.metrics.ControlFlowComplexity;
import com.minersweeper.javaservice.evaluation.conformance.metrics.CyclComplx;
import com.minersweeper.javaservice.evaluation.conformance.metrics.EdgeCount;
import com.minersweeper.javaservice.evaluation.conformance.metrics.EdgeLoadCentrality;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Fitness;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Generalisation;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Joins;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Precision;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Places;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Ratio;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Simplicity;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Splits;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Transitions;
import com.minersweeper.javaservice.evaluation.conformance.metrics.Arcs;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public enum ConformanceMetricCatalog {
    PLACES(new Places()),
    TRANSITIONS(new Transitions()),
    ARCS(new Arcs()),
    T_EDGES(new EdgeCount()),
    CYCL_COMPLX(new CyclComplx()),
    CFC(new ControlFlowComplexity()),
    ELC(new EdgeLoadCentrality()),
    RATIO(new Ratio()),
    JOINS(new Joins()),
    SPLITS(new Splits()),
    FITNESS(new Fitness()),
    PRECISION(new Precision()),
    GENERALISATION(new Generalisation()),
    SIMPLICITY(new Simplicity());

    private static final Map<String, ConformanceMetric> METRICS_BY_KEY = new LinkedHashMap<String, ConformanceMetric>();

    static {
        for (ConformanceMetricCatalog entry : values()) {
            METRICS_BY_KEY.put(entry.metric.key(), entry.metric);
        }
    }

    private final ConformanceMetric metric;

    ConformanceMetricCatalog(ConformanceMetric metric) {
        this.metric = metric;
    }

    public ConformanceMetric metric() {
        return metric;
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
