package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.api.dto.PipelineRequest;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedDerivedLogView;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.utils.ParameterReader;
import com.minersweeper.javaservice.evaluation.utils.TextUtils;
import gnu.trove.map.hash.TLongObjectHashMap;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.info.impl.XLogInfoImpl;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.processmining.filterd.parameters.ParameterOneFromSet;
import org.processmining.filterd.parameters.ParameterValueFromRange;
import org.processmining.filterd.tools.Toolbox;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.logfiltering.parameters.MatrixFilterParameter;

public final class PreprocessingPipeline {
    private static final Set<String> SUPPORTED_KEYS = Collections.unmodifiableSet(
        new HashSet<String>(
            Arrays.asList(
                "matrix_filter",
                "repair_log_filter",
                "variant_filter",
                "projection_filter"
            )
        )
    );

    private final PreprocessedLogCache cache;
    private final VariantFilter variantFilter = new VariantFilter();
    private final List<CachedProjectionClasses> projectionClassesCache = new ArrayList<CachedProjectionClasses>();

    public PreprocessingPipeline() { this(defaultCacheBytes()); }
    public PreprocessingPipeline(long maxCacheBytes) { cache = new PreprocessedLogCache(maxCacheBytes); }

    public static final class Access {
        private final XLog log;
        private final String cacheStatus;
        Access(XLog log, String cacheStatus) { this.log = log; this.cacheStatus = cacheStatus; }
        public XLog log() { return log; }
        public String cacheStatus() { return cacheStatus; }
    }

    public XLog apply(PluginContext context, XLog sourceLog, PipelineRequest request) throws Exception {
        return applyWithCache(context, sourceLog, request).log();
    }

    public Access applyWithCache(PluginContext context, XLog sourceLog, PipelineRequest request) throws Exception {
        if (sourceLog == null) throw new IllegalArgumentException("source log is required for preprocessing");
        if (steps(request).isEmpty()) return new Access(sourceLog, "none");
        return cache.get(sourceLog, TextUtils.safe(request.experiment_id), cacheKey(request), () -> applyUncached(context, sourceLog, request), true);
    }

    /** Returns an isolated XLog shell referencing immutable traces for read-only discovery, avoiding full event deep-cloning. */
    public Access applyForDiscovery(PluginContext context, XLog sourceLog, PipelineRequest request) throws Exception {
        if (sourceLog == null) throw new IllegalArgumentException("source log is required for preprocessing");
        if (steps(request).isEmpty()) return new Access(sourceLog, "none");
        return cache.get(sourceLog, TextUtils.safe(request.experiment_id), cacheKey(request), () -> applyUncached(context, sourceLog, request), false);
    }

    public void evictExperiment(String experiment) {
        String normalized = TextUtils.safe(experiment);
        cache.evictExperiment(normalized);
        variantFilter.evictExperiment(normalized);
        IndexedActivityLog.evictExperiment(normalized);
        synchronized (projectionClassesCache) {
            projectionClassesCache.removeIf(entry -> entry.source.get() == null || Objects.equals(entry.experiment, normalized));
        }
    }

    private static long defaultCacheBytes() {
        String value = System.getenv("PROM_PREPROCESS_CACHE_MB");
        try { return Math.max(0L, Math.min(4096L, value == null ? 256L : Long.parseLong(value))) * 1024L * 1024L; }
        catch (NumberFormatException invalid) { return 256L * 1024L * 1024L; }
    }

    // Canonicalize the parameters actually consumed by each filter, in execution order.
    private static String cacheKey(PipelineRequest request) {
        StringBuilder key = new StringBuilder();
        for (PipelineRequest.PreprocessingConfig step : steps(request)) {
            String name = normalizeKey(step == null ? null : step.key);
            key.append(name).append(':');
            if ("projection_filter".equals(name) || "variant_filter".equals(name)) {
                key.append(clampInt(ParameterReader.intParam(step.parameters,
                    "projection_filter".equals(name) ? "keep_threshold_p" : "keep_threshold_vf", 50), 0, 100));
            } else if ("matrix_filter".equals(name) || "repair_log_filter".equals(name)) {
                String suffix = "matrix_filter".equals(name) ? "mf" : "rl";
                key.append(clampInt(ParameterReader.intParam(step.parameters, "subsequence_length_" + suffix, 2), 1, Integer.MAX_VALUE));
                key.append(',').append(clampDouble(ParameterReader.doubleParam(step.parameters, "probability_of_removal_" + suffix, 0.15d), 0d, 1d));
            } else throw new IllegalArgumentException("unsupported preprocessing key: " + name);
            key.append(';');
        }
        return key.toString();
    }

    private XLog applyUncached(PluginContext context, XLog sourceLog, PipelineRequest request) throws Exception {
        if (sourceLog == null) {
            throw new IllegalArgumentException("source log is required for preprocessing");
        }
        List<PipelineRequest.PreprocessingConfig> preprocessings = steps(request);
        if (preprocessings.isEmpty()) {
            return sourceLog;
        }

        XLog current = sourceLog;
        String experiment = TextUtils.safe(request.experiment_id);
        for (PipelineRequest.PreprocessingConfig preprocessing : preprocessings) {
            String key = normalizeKey(preprocessing == null ? null : preprocessing.key);
            if ("projection_filter".equals(key)) {
                current = applyProjectionFilter(current, preprocessing, experiment);
            } else if ("variant_filter".equals(key)) {
                current = applyVariantFilter(current, preprocessing, experiment);
            } else if ("repair_log_filter".equals(key)) {
                current = applyRepairLogFilter(current, preprocessing, experiment);
            } else if ("matrix_filter".equals(key)) {
                current = applyMatrixFilter(context, current, preprocessing, experiment);
            } else {
                throw new IllegalArgumentException("unsupported preprocessing key: " + key);
            }
            current = requireNonEmptyLog(current, key);
        }
        return current;
    }

    public static Set<String> supportedKeys() {
        return SUPPORTED_KEYS;
    }

    public static List<PipelineRequest.PreprocessingConfig> steps(PipelineRequest request) {
        if (request == null || request.pipeline == null) {
            return Collections.emptyList();
        }
        if (request.pipeline.preprocessings != null && !request.pipeline.preprocessings.isEmpty()) {
            return request.pipeline.preprocessings;
        }
        if (request.pipeline.preprocessing != null) {
            return Collections.singletonList(request.pipeline.preprocessing);
        }
        return Collections.emptyList();
    }

    private XEventClasses standardEventClasses(XLog inputLog, String experiment) {
        synchronized (projectionClassesCache) {
            for (Iterator<CachedProjectionClasses> it = projectionClassesCache.iterator(); it.hasNext();) {
                CachedProjectionClasses entry = it.next();
                XLog cached = entry.source.get();
                if (cached == null) { it.remove(); continue; }
                if (cached == inputLog && entry.traceCount == inputLog.size() && Objects.equals(entry.experiment, experiment)) {
                    return entry.classes;
                }
            }
        }
        XEventClasses eventClasses;
        if (inputLog instanceof PackedLogAccess) {
            eventClasses = new PackedClasses((PackedLogAccess) inputLog);
        } else {
            eventClasses = new XEventClasses(XLogInfoImpl.STANDARD_CLASSIFIER);
            eventClasses.register(inputLog);
        }
        eventClasses.harmonizeIndices();
        synchronized (projectionClassesCache) {
            projectionClassesCache.removeIf(entry -> entry.source.get() == null);
            while (projectionClassesCache.size() >= 16) projectionClassesCache.remove(0);
            projectionClassesCache.add(new CachedProjectionClasses(inputLog, experiment, eventClasses));
        }
        return eventClasses;
    }

    private XLog applyProjectionFilter(XLog inputLog, PipelineRequest.PreprocessingConfig preprocessing, String experiment) {
        int keepThreshold = clampInt(
            ParameterReader.intParam(preprocessing.parameters, "keep_threshold_p", 50),
            0,
            100
        );
        // Projection uses only the standard event classes and their frequencies.
        XEventClasses eventClasses = standardEventClasses(inputLog, experiment);
        if (eventClasses.getClasses().isEmpty()) {
            if (inputLog instanceof PackedLogAccess) {
                int[] traces = new int[inputLog.size()];
                Arrays.setAll(traces, i -> i);
                return new PackedDerivedLogView(inputLog,
                    new PackedDerivedLogView.Selection(traces, new int[traces.length][], null, null, null),
                    PreprocessedLogCache.copyMetadata(inputLog, XFactoryRegistry.instance().currentDefault()));
            }
            return (XLog) inputLog.clone();
        }

        ParameterOneFromSet rate = new ParameterOneFromSet(
            "rate",
            "Choose rate type",
            "Frequency",
            Arrays.asList("Frequency", "Occurrence")
        );
        ParameterValueFromRange<Integer> threshold = new ParameterValueFromRange<Integer>(
            "threshold",
            "Select threshold",
            Integer.valueOf(keepThreshold),
            Arrays.asList(Integer.valueOf(0), Integer.valueOf(100)),
            Integer.TYPE
        );
        List<String> desiredEventClasses = Toolbox.computeDesiredEventsFromThreshold(threshold, rate, eventClasses);
        // The former ParameterMultipleFromSet call supplied all classes as
        // its chosen/default argument, making every threshold a no-op.
        Set<String> chosen = new HashSet<String>(desiredEventClasses);
        XLog output = Toolbox.initializeLog(inputLog);
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        boolean allClassesChosen = chosen.size() == eventClasses.size();
        if (eventClasses instanceof PackedClasses) {
            return ((PackedClasses) eventClasses).project(inputLog, chosen, allClassesChosen,
                PreprocessedLogCache.copyMetadata(output, factory));
        }
        for (int t = 0, tn = inputLog.size(); t < tn; t++) {
            if ((t & 255) == 0) ExecutionChecks.check();
            XTrace trace = inputLog.get(t);
            int n = trace.size();
            if (n == 0) continue;
            if (allClassesChosen) {
                output.add(trace);
                continue;
            }
            int firstDropped = -1;
            for (int e = 0; e < n; e++) {
                if ((e & 255) == 0) ExecutionChecks.check();
                XEvent event = trace.get(e);
                String classId = XLogInfoImpl.STANDARD_CLASSIFIER.getClassIdentity(event);
                String key = classId != null ? classId : eventClasses.getClassOf(event).toString();
                if (!chosen.contains(key)) {
                    firstDropped = e;
                    break;
                }
            }
            if (firstDropped < 0) {
                output.add(trace);
                continue;
            }
            XTrace selected = factory.createTrace(trace.getAttributes());
            for (int e = 0; e < firstDropped; e++) {
                selected.add(trace.get(e));
            }
            for (int e = firstDropped + 1; e < n; e++) {
                if ((e & 255) == 0) ExecutionChecks.check();
                XEvent event = trace.get(e);
                String classId = XLogInfoImpl.STANDARD_CLASSIFIER.getClassIdentity(event);
                String key = classId != null ? classId : eventClasses.getClassOf(event).toString();
                if (chosen.contains(key)) selected.add(event);
            }
            if (!selected.isEmpty()) output.add(selected);
        }
        return output;
    }

    private static final class PackedClasses extends XEventClasses {
        // Only observed pairs are retained. The projection cache holds a weak log key.
        private final TLongObjectHashMap<String> identities = new TLongObjectHashMap<>();

        PackedClasses(PackedLogAccess log) {
            super(XLogInfoImpl.STANDARD_CLASSIFIER);
            for (int t = 0; t < log.traceCount(); t++) {
                ExecutionChecks.check();
                for (int e = 0, n = log.eventCount(t); e < n; e++) {
                    if ((e & 255) == 0) ExecutionChecks.check();
                    long key = pair(log, t, e);
                    String identity = identities.get(key);
                    if (identity == null) {
                        int a = (int) (key >> 32), l = (int) key;
                        // OpenXES always includes the separator, even for absent keys.
                        identity = (a < 0 ? "" : log.activityName(a)) + "+" + (l < 0 ? "" : log.lifecycleName(l));
                        identities.put(key, identity);
                    }
                    register(identity);
                }
            }
        }

        private static long pair(PackedLogAccess log, int t, int e) {
            return ((long) log.eventActivityId(t, e) << 32) | (log.eventLifecycleNameId(t, e) & 0xffffffffL);
        }

        XLog project(XLog source, Set<String> chosen, boolean all, XLog metadata) {
            PackedLogAccess log = (PackedLogAccess) source;
            int[] traces = new int[source.size()];
            int[][] refs = new int[source.size()][];
            int count = 0;
            for (int t = 0; t < traces.length; t++) {
                ExecutionChecks.check();
                int n = log.eventCount(t);
                if (n == 0) continue;
                int[] row = null;
                int kept = 0;
                if (!all) {
                    for (int e = 0; e < n; e++) {
                        if ((e & 255) == 0) ExecutionChecks.check();
                        if (chosen.contains(identities.get(pair(log, t, e)))) {
                            if (row != null) row[kept] = e;
                            kept++;
                        } else if (row == null) {
                            row = new int[n];
                            for (int i = 0; i < e; i++) row[i] = i;
                        }
                    }
                    if (kept == 0) continue;
                }
                traces[count] = t;
                if (row != null) refs[count] = Arrays.copyOf(row, kept);
                count++;
            }
            return new PackedDerivedLogView(source, new PackedDerivedLogView.Selection(
                Arrays.copyOf(traces, count), Arrays.copyOf(refs, count), null, null, null), metadata);
        }
    }

    private XLog applyVariantFilter(XLog sourceLog, PipelineRequest.PreprocessingConfig preprocessing, String experiment) {
        int keepThreshold = clampInt(ParameterReader.intParam(preprocessing.parameters, "keep_threshold_vf", 50), 0, 100);
        return variantFilter.apply(sourceLog, keepThreshold, experiment);
    }

    private static XLog applyMatrixFilter(
        PluginContext context,
        XLog sourceLog,
        PipelineRequest.PreprocessingConfig preprocessing,
        String experiment
    ) {
        boolean hadClassifiers = sourceLog.getClassifiers() != null && !sourceLog.getClassifiers().isEmpty();
        if (sourceLog.isEmpty()) {
            return ensureClassifier(sourceLog);
        }
        int subsequenceLength = clampInt(
            ParameterReader.intParam(preprocessing.parameters, "subsequence_length_mf", 2),
            1,
            Integer.MAX_VALUE
        );
        double probabilityOfRemoval = clampDouble(
            ParameterReader.doubleParam(preprocessing.parameters, "probability_of_removal_mf", 0.15d),
            0.0d,
            1.0d
        );
        MatrixFilterParameter parameters = new MatrixFilterParameter();
        parameters.setProbabilityOfRemoval(probabilityOfRemoval);
        parameters.setSubsequenceLength(subsequenceLength);
        XLog filteredLog = MatrixFilter.apply(sourceLog, parameters, experiment);
        return restoreClassifiers(filteredLog, sourceLog, !hadClassifiers);
    }

    private static XLog applyRepairLogFilter(
        XLog sourceLog,
        PipelineRequest.PreprocessingConfig preprocessing,
        String experiment
    ) {
        boolean hadClassifiers = sourceLog.getClassifiers() != null && !sourceLog.getClassifiers().isEmpty();
        if (sourceLog.isEmpty()) {
            return ensureClassifier(sourceLog);
        }
        int windowSize = clampInt(
            ParameterReader.intParam(preprocessing.parameters, "subsequence_length_rl", 2),
            1,
            Integer.MAX_VALUE
        );
        double probabilityOfRemoval = clampDouble(
            ParameterReader.doubleParam(preprocessing.parameters, "probability_of_removal_rl", 0.15d),
            0.0d,
            1.0d
        );
        MatrixFilterParameter parameters = new MatrixFilterParameter();
        parameters.setProbabilityOfRemoval(probabilityOfRemoval);
        parameters.setSubsequenceLength(windowSize);
        XLog workingLog = (sourceLog.size() < 2 || sourceLog.get(1).size() < 2) ? ensureClassifier(sourceLog) : sourceLog;
        XLog filteredLog = RepairLogFilter.apply(workingLog, parameters, experiment);
        return restoreClassifiers(filteredLog, sourceLog, !hadClassifiers);
    }

    private static XLog ensureClassifier(XLog sourceLog) {
        if (sourceLog.getClassifiers() != null && !sourceLog.getClassifiers().isEmpty()) {
            return sourceLog;
        }
        XLog cloned = (XLog) sourceLog.clone();
        cloned.getClassifiers().add(new XEventNameClassifier());
        return cloned;
    }

    private static XLog restoreClassifiers(XLog filteredLog, XLog sourceLog, boolean addDefaultNameClassifier) {
        if (filteredLog == null) {
            return null;
        }
        for (XEventClassifier classifier : sourceLog.getClassifiers()) {
            if (!filteredLog.getClassifiers().contains(classifier)) {
                filteredLog.getClassifiers().add(filteredLog instanceof PackedDerivedLogView
                    ? PreprocessedLogCache.copyClassifier(classifier) : classifier);
            }
        }
        if (addDefaultNameClassifier && filteredLog.getClassifiers().isEmpty()) {
            filteredLog.getClassifiers().add(new XEventNameClassifier());
        }
        return filteredLog;
    }

    private static XLog requireNonEmptyLog(XLog log, String preprocessingKey) {
        if (log == null) {
            throw new IllegalArgumentException("preprocessing returned null log: " + preprocessingKey);
        }
        if (log.isEmpty()) {
            throw new IllegalArgumentException("preprocessing produced empty log: " + preprocessingKey);
        }
        return log;
    }

    private static String normalizeKey(String key) {
        return TextUtils.safe(key).toLowerCase(Locale.ROOT);
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final class CachedProjectionClasses {
        final WeakReference<XLog> source;
        final int traceCount;
        final String experiment;
        final XEventClasses classes;
        CachedProjectionClasses(XLog source, String experiment, XEventClasses classes) {
            this.source = new WeakReference<XLog>(source);
            this.traceCount = source.size();
            this.experiment = experiment;
            this.classes = classes;
        }
    }
}
