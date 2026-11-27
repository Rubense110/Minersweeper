package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.app.logging.TimingTrace;
import com.minersweeper.javaservice.evaluation.conformance.metrics.ConformanceMetric;
import com.minersweeper.javaservice.evaluation.ExperimentExecutionRegistry;
import com.minersweeper.javaservice.evaluation.utils.MetricUtils;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.model.XLog;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.semantics.petrinet.Marking;

public class ConformanceMetricsCalculator {
    private final Map<String, ConformanceMetric> metricsByKey;

    public ConformanceMetricsCalculator() {
        this.metricsByKey = new LinkedHashMap<String, ConformanceMetric>(ConformanceMetricCatalog.metricsByKey());
    }

    public Map<String, Double> compute(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initial,
        Marking fin,
        Iterable<String> requestedMetrics,
        ConformanceMode conformanceMode,
        TimingTrace timing,
        ExperimentExecutionRegistry executionRegistry,
        String experimentId,
        String requestId
    ) throws Exception {
        return compute(context, log, net, initial, Collections.singletonList(fin), requestedMetrics,
            conformanceMode, timing, executionRegistry, experimentId, requestId);
    }

    public Map<String, Double> compute(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initial,
        List<Marking> finals,
        Iterable<String> requestedMetrics,
        ConformanceMode conformanceMode,
        TimingTrace timing,
        ExperimentExecutionRegistry executionRegistry,
        String experimentId,
        String requestId
    ) throws Exception {
        return compute(context, log, net, initial, finals, requestedMetrics, conformanceMode,
            timing, executionRegistry, experimentId, requestId, null);
    }

    public Map<String, Double> compute(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initial,
        List<Marking> finals,
        Iterable<String> requestedMetrics,
        ConformanceMode conformanceMode,
        TimingTrace timing,
        ExperimentExecutionRegistry executionRegistry,
        String experimentId,
        String requestId,
        com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder precomputedOrder
    ) throws Exception {
        if (requestedMetrics == null) {
            throw new IllegalArgumentException("requested metrics cannot be null");
        }

        List<String> canonicalRequestedMetrics =
            ConformanceMetricCatalog.canonicalizeRequestedMetrics(requestedMetrics, conformanceMode);

        ConformanceComputation computation = ConformanceComputation.withFinalMarkings(
            context,
            log,
            net,
            initial,
            finals,
            conformanceMode,
            timing,
            precomputedOrder
        );

        Map<String, Double> metrics = new LinkedHashMap<String, Double>();
        for (String metricKey : canonicalRequestedMetrics) {
            if (executionRegistry != null) {
                executionRegistry.throwIfCancellationRequested(experimentId, requestId);
            }
            ConformanceMetric metric = metricsByKey.get(metricKey);
            long metricStartNs = TimingTrace.nowNs();
            double value = metric.compute(computation);
            if (metric.boundedUnitInterval()) {
                value = MetricUtils.clamp01(value);
            } else if (!Double.isFinite(value)) {
                throw new IllegalStateException("non-finite metric '" + metricKey + "': " + value);
            }
            metrics.put(metricKey, value);
            if (timing != null) {
                timing.markFromStart("metric_" + metricKey + "_ms", metricStartNs);
            }
        }
        return metrics;
    }
}
