package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.info.XAttributeInfo;
import org.deckfour.xes.info.XLogInfo;
import org.deckfour.xes.info.XTimeBounds;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.models.heuristics.HeuristicsNet;
import org.processmining.models.heuristics.impl.ActivitiesMappingStructures;
import org.processmining.models.heuristics.impl.HNSet;
import org.processmining.models.heuristics.impl.HNSubSet;
import org.processmining.models.heuristics.impl.HeuristicsNetImpl;
import org.processmining.plugins.heuristicsnet.AnnotatedHeuristicsNet;
import org.processmining.plugins.heuristicsnet.SimpleHeuristicsNet;
import org.processmining.plugins.heuristicsnet.miner.heuristics.HeuristicsMetrics;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.HeuristicsMiner;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.fitness.ImprovedContinuousSemantics;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.operators.Join;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.operators.Split;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.settings.HeuristicsMinerSettings;

/**
 * Variant-grouped implementation of ProM's HeuristicsMiner and FlexibleHeuristicsMiner.
 *
 * Eliminates:
 * 1) Full XLogInfoFactory.createLogInfo() attribute/timestamp/resource scanning;
 * 2) Per-trace O(L^2) ArrayList.contains scans in makeBasicRelations (computes identical
 *    HeuristicsMetrics weighted by variant multiplicity in O(sum(L_variant)));
 * 3) Redundant ContinuousSemantics replay (whose outputs are immediately reset by
 *    ImprovedContinuousSemantics) and per-duplicate-trace replay in ImprovedContinuousSemantics
 *    (runs once per unique variant, which sets the exact same non-zero arcUsage/actualFiring
 *    support for disconnectUnusedElements());
 * 4) Per-duplicate-trace Split/Join annotation in FlexibleHeuristicsMiner (runs once per unique
 *    variant in first-seen order, producing identical learned pattern key sets for Petri conversion).
 */
final class FastHeuristicsMiner extends HeuristicsMiner {
    private final VariantLogView variantView;
    private final boolean flexible;

    static final class VariantLogView {
        final XEventClasses eventClasses;
        final int[][] variantSequences; // harmonized XEventClass indices
        final int[] variantCounts;
        final XLog uniqueVariantLog;
        final int totalTraces;
        final int totalEvents;
        final MinimalXLogInfo fullLogInfo;
        final MinimalXLogInfo uniqueLogInfo;

        private VariantLogView(
            XEventClasses eventClasses,
            int[][] variantSequences,
            int[] variantCounts,
            XLog uniqueVariantLog,
            int totalTraces,
            int totalEvents,
            MinimalXLogInfo fullLogInfo,
            MinimalXLogInfo uniqueLogInfo
        ) {
            this.eventClasses = eventClasses;
            this.variantSequences = variantSequences;
            this.variantCounts = variantCounts;
            this.uniqueVariantLog = uniqueVariantLog;
            this.totalTraces = totalTraces;
            this.totalEvents = totalEvents;
            this.fullLogInfo = fullLogInfo;
            this.uniqueLogInfo = uniqueLogInfo;
        }

        static VariantLogView build(XLog log, XEventClassifier classifier) {
            XEventClasses eventClasses = new XEventClasses(classifier);
            Map<String, Integer> rawSymbols = new HashMap<String, Integer>();
            List<String> rawIdList = new ArrayList<String>();
            Map<IntSeq, Integer> variantMap = new HashMap<IntSeq, Integer>();
            List<int[]> rawVariants = new ArrayList<int[]>();
            List<Integer> counts = new ArrayList<Integer>();
            XLog uniqueLog = XFactoryRegistry.instance().currentDefault().createLog();

            int totalTraces = log.size();
            int totalEvents = 0;
            int uniqueEvents = 0;

            for (int t = 0; t < totalTraces; t++) {
                if ((t & 255) == 0) ExecutionChecks.check();
                XTrace trace = log.get(t);
                int len = trace.size();
                totalEvents += len;
                int[] seq = new int[len];
                for (int e = 0; e < len; e++) {
                    if ((e & 255) == 0) ExecutionChecks.check();
                    XEvent event = trace.get(e);
                    String id = classifier.getClassIdentity(event);
                    eventClasses.register(id);
                    Integer sym = rawSymbols.get(id);
                    if (sym == null) {
                        sym = Integer.valueOf(rawIdList.size());
                        rawSymbols.put(id, sym);
                        rawIdList.add(id);
                    }
                    seq[e] = sym.intValue();
                }
                IntSeq key = new IntSeq(seq);
                Integer vid = variantMap.get(key);
                if (vid == null) {
                    variantMap.put(key, Integer.valueOf(rawVariants.size()));
                    rawVariants.add(seq);
                    counts.add(Integer.valueOf(1));
                    uniqueLog.add(trace);
                    uniqueEvents += len;
                } else {
                    int idx = vid.intValue();
                    counts.set(idx, Integer.valueOf(counts.get(idx).intValue() + 1));
                }
            }

            eventClasses.harmonizeIndices();
            int[] rawToHarmonized = new int[rawIdList.size()];
            for (int i = 0; i < rawIdList.size(); i++) {
                String id = rawIdList.get(i);
                XEventClass ec = eventClasses.getByIdentity(id);
                int hIdx = ec.getIndex();
                rawToHarmonized[i] = hIdx;
            }

            int numVariants = rawVariants.size();
            int[][] variantSequences = new int[numVariants][];
            int[] variantCounts = new int[numVariants];
            for (int v = 0; v < numVariants; v++) {
                int[] raw = rawVariants.get(v);
                int[] mapped = new int[raw.length];
                for (int i = 0; i < raw.length; i++) {
                    mapped[i] = rawToHarmonized[raw[i]];
                }
                variantSequences[v] = mapped;
                variantCounts[v] = counts.get(v).intValue();
            }

            MinimalXLogInfo fullLogInfo = new MinimalXLogInfo(log, classifier, eventClasses, totalTraces, totalEvents);
            MinimalXLogInfo uniqueLogInfo = new MinimalXLogInfo(uniqueLog, classifier, eventClasses, numVariants, uniqueEvents);
            return new VariantLogView(
                eventClasses,
                variantSequences,
                variantCounts,
                uniqueLog,
                totalTraces,
                totalEvents,
                fullLogInfo,
                uniqueLogInfo
            );
        }

    }

    static HeuristicsNet run(PluginContext context, XLog log, HeuristicsMinerSettings settings, boolean flexible) {
        VariantLogView view = VariantLogView.build(log, settings.getClassifier());
        return new FastHeuristicsMiner(context, log, view, settings, flexible).mine();
    }

    private FastHeuristicsMiner(
        PluginContext context,
        XLog log,
        VariantLogView variantView,
        HeuristicsMinerSettings settings,
        boolean flexible
    ) {
        super(context, log, variantView.fullLogInfo, settings);
        this.variantView = variantView;
        this.flexible = flexible;
    }

    @Override
    public HeuristicsNet mine() {
        this.keys = new HashMap<String, Integer>();
        for (XEventClass eventClass : this.variantView.eventClasses.getClasses()) {
            this.keys.put(eventClass.getId(), Integer.valueOf(eventClass.getIndex()));
        }
        this.activitiesMappingStructures = new ActivitiesMappingStructures(this.variantView.eventClasses);
        HeuristicsNet basicNet = makeBasicRelationsFast(this.metrics);
        SimpleHeuristicsNet simpleNet = new SimpleHeuristicsNet(basicNet, this.metrics, this.settings);
        if (!flexible) {
            return simpleNet;
        }
        AnnotatedHeuristicsNet annotated = new AnnotatedHeuristicsNet(simpleNet, this.keys, this.metrics, this.settings);
        annotateFast(annotated, this.metrics);
        return annotated;
    }

    private HeuristicsNet makeBasicRelationsFast(HeuristicsMetrics metrics) {
        if (this.log.size() <= 0) {
            return new HeuristicsNetImpl(this.activitiesMappingStructures);
        }

        int numEvents = metrics.getEventsNumber();
        double[] eventCount = new double[numEvents];
        double[] startCount = new double[numEvents];
        double[] endCount = new double[numEvents];
        double[] l1lCount = new double[numEvents];
        double[][] directSuccession = new double[numEvents][numEvents];
        double[][] succession2 = new double[numEvents][numEvents];
        double[][] longRange = new double[numEvents][numEvents];

        int[] prefixCounts = new int[numEvents];
        int[] seenDistinct = new int[numEvents];
        boolean[] alreadySeen = new boolean[numEvents];

        int[][] variants = this.variantView.variantSequences;
        int[] counts = this.variantView.variantCounts;

        for (int v = 0; v < variants.length; v++) {
            if ((v & 255) == 0) ExecutionChecks.check();
            int[] seq = variants[v];
            if (seq.length <= 0) {
                continue;
            }
            double mult = counts[v];
            int distinctCount = 0;
            int lastEvent = -1;
            int beforeLastEvent = -1;

            for (int e = 0; e < seq.length; e++) {
                int cur = seq[e];
                if (!alreadySeen[cur]) {
                    for (int d = 0; d < distinctCount; d++) {
                        int prev = seenDistinct[d];
                        longRange[prev][cur] += prefixCounts[prev] * mult;
                    }
                    alreadySeen[cur] = true;
                    seenDistinct[distinctCount++] = cur;
                }
                eventCount[cur] += mult;
                if (lastEvent != -1) {
                    directSuccession[lastEvent][cur] += mult;
                    if (lastEvent == cur) {
                        l1lCount[cur] += mult;
                    }
                }
                if (beforeLastEvent == cur) {
                    succession2[cur][lastEvent] += mult;
                }
                beforeLastEvent = lastEvent;
                lastEvent = cur;
                prefixCounts[cur]++;
            }
            startCount[seq[0]] += mult;
            endCount[seq[seq.length - 1]] += mult;

            for (int d = 0; d < distinctCount; d++) {
                int act = seenDistinct[d];
                prefixCounts[act] = 0;
                alreadySeen[act] = false;
            }
        }

        // Populate HeuristicsMetrics with exact accumulated totals
        for (int i = 0; i < numEvents; i++) {
            if (eventCount[i] != 0.0) metrics.incrementEventCount(i, eventCount[i]);
            if (startCount[i] != 0.0) metrics.incrementStartCount(i, startCount[i]);
            if (endCount[i] != 0.0) metrics.incrementEndCount(i, endCount[i]);
            if (l1lCount[i] != 0.0) metrics.incrementL1LdependencyMeasuresAll(i, l1lCount[i]);
            for (int j = 0; j < numEvents; j++) {
                if (directSuccession[i][j] != 0.0) metrics.incrementDirectSuccessionCount(i, j, directSuccession[i][j]);
                if (succession2[i][j] != 0.0) metrics.incrementSuccession2Count(i, j, succession2[i][j]);
                if (longRange[i][j] != 0.0) metrics.incrementLongRangeSuccessionCount(i, j, longRange[i][j]);
            }
        }

        HNSubSet startActivities = new HNSubSet();
        HNSubSet endActivities = new HNSubSet();
        HeuristicsNet net = new HeuristicsNetImpl(this.activitiesMappingStructures);

        for (int i = 0; i < numEvents; i++) {
            metrics.initAdjacencies(i);
            double l1lRaw = metrics.getL1LdependencyMeasuresAll(i);
            if (l1lRaw > 0.0) {
                double l1lMeasure = calcL1L(i, metrics);
                metrics.setL1LdependencyMeasuresAll(i, l1lMeasure);
                if (l1lMeasure >= settings.getL1lThreshold()
                    && metrics.getDirectSuccessionCount(i, i) >= settings.getPositiveObservationThreshold()) {
                    metrics.setDependencyMeasuresAccepted(i, i, l1lMeasure);
                    metrics.setL1Lrelation(i, true);
                    metrics.addInputSet(i, i);
                    metrics.addOutputSet(i, i);
                }
            }
            if (metrics.getStartCount(i) > metrics.getStartCount(metrics.getBestStart())) {
                metrics.setBestStart(i);
            }
            if (metrics.getEndCount(i) > metrics.getEndCount(metrics.getBestEnd())) {
                metrics.setBestEnd(i);
            }
            if (metrics.getStartCount(i) > settings.getPositiveObservationThreshold()) {
                startActivities.add(i);
            }
            if (metrics.getEndCount(i) > settings.getPositiveObservationThreshold()) {
                endActivities.add(i);
            }
        }
        net.setStartActivities(startActivities);
        net.setEndActivities(endActivities);
        metrics.setNoiseCounters(metrics.getBestStart(), 0, metrics.getTracesNumber() - metrics.getStartCount(metrics.getBestStart()));
        metrics.setNoiseCounters(0, metrics.getBestEnd(), metrics.getTracesNumber() - metrics.getEndCount(metrics.getBestEnd()));

        for (int i = 0; i < numEvents; i++) {
            for (int j = 0; j < numEvents; j++) {
                double l2l = calcL2L(i, j, metrics);
                metrics.setL2LdependencyMeasuresAll(i, j, l2l);
                metrics.setL2LdependencyMeasuresAll(j, i, l2l);
                if (i > j) {
                    double l2lObs = metrics.getSuccession2Count(i, j) + metrics.getSuccession2Count(j, i);
                    if (l2l >= settings.getL2lThreshold() && l2lObs >= settings.getPositiveObservationThreshold()) {
                        metrics.setDependencyMeasuresAccepted(i, j, l2l);
                        metrics.setDependencyMeasuresAccepted(j, i, l2l);
                        metrics.setL2Lrelation(i, j);
                        metrics.setL2Lrelation(j, i);
                        metrics.addInputSet(i, j);
                        metrics.addOutputSet(i, j);
                        metrics.addInputSet(j, i);
                        metrics.addOutputSet(j, i);
                    }
                }
                if (i != j) {
                    double dep = calcDep(i, j, metrics);
                    metrics.setABdependencyMeasuresAll(i, j, dep);
                    if (dep > metrics.getBestOutputMeasure(i)) {
                        metrics.setBestOutputMeasure(i, dep);
                        metrics.setBestOutputEvent(i, j);
                    }
                    if (dep > metrics.getBestInputMeasure(j)) {
                        metrics.setBestInputMeasure(j, dep);
                        metrics.setBestInputEvent(j, i);
                    }
                }
                double ld = calcLongDistance(i, j, metrics);
                metrics.setLongRangeDependencyMeasures(i, j, ld);
            }
        }

        if (settings.isCheckBestAgainstL2L()) {
            for (int i = 0; i < numEvents; i++) {
                if (i != metrics.getBestStart() && i != metrics.getBestEnd()) {
                    for (int j = 0; j < numEvents; j++) {
                        double l2l = calcL2L(i, j, metrics);
                        if (l2l > metrics.getBestInputMeasure(i)) {
                            metrics.setDependencyMeasuresAccepted(i, j, l2l);
                            metrics.setDependencyMeasuresAccepted(j, i, l2l);
                            metrics.setL2Lrelation(i, j);
                            metrics.setL2Lrelation(j, i);
                            metrics.addInputSet(i, j);
                            metrics.addOutputSet(i, j);
                            metrics.addInputSet(j, i);
                            metrics.addOutputSet(j, i);
                        }
                    }
                }
            }
        }

        if (settings.isUseAllConnectedHeuristics()) {
            for (int i = 0; i < numEvents; i++) {
                int j = metrics.getL2Lrelation(i);
                if (i != metrics.getBestStart()) {
                    if (!(j > -1 && metrics.getBestInputMeasure(j) > metrics.getBestInputMeasure(i))) {
                        int bestIn = metrics.getBestInputEvent(i);
                        metrics.setDependencyMeasuresAccepted(bestIn, i, metrics.getBestInputMeasure(i));
                        metrics.addInputSet(i, bestIn);
                        metrics.addOutputSet(bestIn, i);
                        metrics.setNoiseCounters(bestIn, i, metrics.getDirectSuccessionCount(i, bestIn));
                    }
                }
                if (i != metrics.getBestEnd() && metrics.getBestOutputMeasure(i) > 0.0) {
                    if (!(j > -1 && metrics.getBestOutputMeasure(j) > metrics.getBestOutputMeasure(i))) {
                        int bestOut = metrics.getBestOutputEvent(i);
                        metrics.setDependencyMeasuresAccepted(i, bestOut, metrics.getBestOutputMeasure(i));
                        metrics.addInputSet(bestOut, i);
                        metrics.addOutputSet(i, bestOut);
                        metrics.setNoiseCounters(i, bestOut, metrics.getDirectSuccessionCount(bestOut, i));
                    }
                }
            }
        }

        for (int i = 0; i < numEvents; i++) {
            for (int j = 0; j < numEvents; j++) {
                if (metrics.getDependencyMeasuresAccepted(i, j) <= 0.0001) {
                    double dep = calcDep(i, j, metrics);
                    if (metrics.getBestOutputMeasure(i) - dep <= settings.getRelativeToBestThreshold()
                        && metrics.getDirectSuccessionCount(i, j) >= settings.getPositiveObservationThreshold()
                        && dep >= settings.getDependencyThreshold()) {
                        metrics.setDependencyMeasuresAccepted(i, j, dep);
                        metrics.addInputSet(j, i);
                        metrics.addOutputSet(i, j);
                        metrics.setNoiseCounters(i, j, metrics.getDirectSuccessionCount(j, i));
                    }
                }
            }
        }

        for (int i = 0; i < numEvents; i++) {
            net.setInputSet(i, buildOrInputSets(i, metrics.getInputSet(i), metrics));
            net.setOutputSet(i, buildOrOutputSets(i, metrics.getOutputSet(i), metrics));
        }

        if (settings.isUseLongDistanceDependency()) {
            metrics.setAlwaysVisited(metrics.getBestStart(), false);
            for (int i = 1; i < numEvents; i++) {
                BitSet visited = new BitSet();
                metrics.setAlwaysVisited(i, !escapeToEndPossibleF(metrics.getBestStart(), i, visited, net));
            }
            for (int i = numEvents - 1; i >= 0; i--) {
                for (int j = numEvents - 1; j >= 0; j--) {
                    if (i == j) continue;
                    if (metrics.getAlwaysVisited(j) && j != metrics.getBestEnd()) continue;
                    double ld = calcLongDistance(i, j, metrics);
                    if (ld > settings.getLongDistanceThreshold()) {
                        BitSet visited = new BitSet();
                        if (escapeToEndPossibleF(i, j, visited, net)) {
                            metrics.setDependencyMeasuresAccepted(i, j, ld);
                            HNSubSet outSub = new HNSubSet();
                            outSub.add(j);
                            HNSet outSet = net.getOutputSet(i);
                            outSet.add(outSub);
                            net.setOutputSet(i, outSet);

                            HNSubSet inSub = new HNSubSet();
                            inSub.add(i);
                            HNSet inSet = net.getInputSet(j);
                            inSet.add(inSub);
                            net.setInputSet(j, inSet);
                        }
                    }
                }
            }
        }

        // ContinuousSemantics is immediately wiped by ImprovedContinuousSemantics.reset*().
        // Keep fullLogInfo for ImprovedContinuousSemantics because MarkingHeuristicsNet uses
        // a seeded Random when resolving ambiguous OR-subset token choices across traces.
        HeuristicsNet[] population = new HeuristicsNet[] { net };
        ImprovedContinuousSemantics ics = new ImprovedContinuousSemantics(this.variantView.fullLogInfo);
        ics.calculate(population);
        net.disconnectUnusedElements();
        return net;
    }

    private double calcDep(int i, int j, HeuristicsMetrics m) {
        double a = m.getDirectSuccessionCount(i, j);
        double b = m.getDirectSuccessionCount(j, i);
        return (a - b) / (a + b + settings.getDependencyDivisor());
    }

    private double calcLongDistance(int i, int j, HeuristicsMetrics m) {
        double a = m.getEventCount(i);
        double b = m.getEventCount(j);
        double ab = m.getLongRangeSuccessionCount(i, j);
        double denom = a + b + settings.getDependencyDivisor();
        double diff = Math.abs(a - b);
        return (2.0 * (ab - diff)) / denom;
    }

    private double calcL1L(int i, HeuristicsMetrics m) {
        double a = m.getL1LdependencyMeasuresAll(i);
        return a / (a + settings.getDependencyDivisor());
    }

    private double calcL2L(int i, int j, HeuristicsMetrics m) {
        double ab = m.getSuccession2Count(i, j);
        double ba = m.getSuccession2Count(j, i);
        int pos = settings.getPositiveObservationThreshold();
        if ((m.getL1Lrelation(i) && ab >= pos) || (m.getL1Lrelation(j) && ba >= pos)) {
            return 0.0;
        }
        double sum = ab + ba;
        return sum / (sum + settings.getDependencyDivisor());
    }

    private void annotateFast(AnnotatedHeuristicsNet net, HeuristicsMetrics metrics) {
        int numEvents = metrics.getEventsNumber();
        Split[] splitsByIdx = new Split[numEvents];
        Join[] joinsByIdx = new Join[numEvents];

        for (Integer key : this.keys.values()) {
            int k = key.intValue();
            String s = String.valueOf(key);
            Split split = new Split(k, metrics.getOutputSet(k));
            net.insertSplit(s, split);
            splitsByIdx[k] = split;
            Join join = new Join(k, metrics.getInputSet(k));
            net.insertJoin(s, join);
            joinsByIdx[k] = join;
        }

        // Precompute reachability bitsets instead of HashSet<String>
        boolean[][] forwardReach = new boolean[numEvents][numEvents];
        boolean[][] backwardReach = new boolean[numEvents][numEvents];
        for (Integer key : this.keys.values()) {
            int k = key.intValue();
            computeReachable(k, true, metrics, forwardReach[k], new boolean[numEvents]);
            computeReachable(k, false, metrics, backwardReach[k], new boolean[numEvents]);
        }

        for (Integer key : this.keys.values()) {
            int k = key.intValue();
            Split split = splitsByIdx[k];
            Join join = joinsByIdx[k];
            HNSubSet outSet = metrics.getOutputSet(k);
            HNSubSet inSet = metrics.getInputSet(k);

            for (int i = 0; i < outSet.size(); i++) {
                int elem = outSet.get(i);
                if (elem != k) {
                    ArrayList<Integer> inter = intersectSubSet(forwardReach[elem], outSet);
                    if (!inter.isEmpty()) {
                        if (inter.size() == 1) {
                            if (inter.get(0).intValue() != elem) {
                                inter.add(Integer.valueOf(elem));
                                split.insertException(inter);
                            }
                        } else {
                            split.insertException(inter);
                        }
                    }
                }
            }
            for (int i = 0; i < inSet.size(); i++) {
                int elem = inSet.get(i);
                if (elem != k) {
                    ArrayList<Integer> inter = intersectSubSet(backwardReach[elem], inSet);
                    if (!inter.isEmpty()) {
                        if (inter.size() == 1) {
                            if (inter.get(0).intValue() != elem) {
                                inter.add(Integer.valueOf(elem));
                                join.insertException(inter);
                            }
                        } else {
                            join.insertException(inter);
                        }
                    }
                }
            }
        }

        // Run Split/Join learning ONCE per unique variant (in exact first-seen order).
        // HeuristicsNetToPetriNetConverter only inspects learned pattern key sets.
        boolean[] activeSplitFlag = new boolean[numEvents];
        int[] activeSplits = new int[numEvents];
        boolean[] activeJoinFlag = new boolean[numEvents];
        int[] activeJoins = new int[numEvents];

        int[][] variants = this.variantView.variantSequences;
        for (int v = 0; v < variants.length; v++) {
            if ((v & 255) == 0) ExecutionChecks.check();
            int[] seq = variants[v];
            int activeSplitCount = 0;
            int activeJoinCount = 0;
            ArrayList<Integer> traceHistory = new ArrayList<Integer>(seq.length);

            for (int e = 0; e < seq.length; e++) {
                int act = seq[e];
                if (!activeSplitFlag[act]) {
                    activeSplitFlag[act] = true;
                    activeSplits[activeSplitCount++] = act;
                }
                for (int s = 0; s < activeSplitCount; s++) {
                    splitsByIdx[activeSplits[s]].insertOccurrence(act);
                }
                joinsByIdx[act].insertOccurrence(traceHistory);
                if (!activeJoinFlag[act]) {
                    activeJoinFlag[act] = true;
                    activeJoins[activeJoinCount++] = act;
                }
                traceHistory.add(Integer.valueOf(act));
            }
            for (int s = 0; s < activeSplitCount; s++) {
                int idx = activeSplits[s];
                splitsByIdx[idx].flush(true);
                activeSplitFlag[idx] = false;
            }
            for (int j = 0; j < activeJoinCount; j++) {
                int idx = activeJoins[j];
                joinsByIdx[idx].flush(true);
                activeJoinFlag[idx] = false;
            }
        }
    }

    private static void computeReachable(
        int current,
        boolean forward,
        HeuristicsMetrics metrics,
        boolean[] reachable,
        boolean[] visited
    ) {
        visited[current] = true;
        HNSubSet neighbors = forward ? metrics.getOutputSet(current) : metrics.getInputSet(current);
        for (int i = 0; i < neighbors.size(); i++) {
            int next = neighbors.get(i);
            reachable[next] = true;
            if (!visited[next]) {
                computeReachable(next, forward, metrics, reachable, visited);
            }
        }
    }

    private static ArrayList<Integer> intersectSubSet(boolean[] reachable, HNSubSet subset) {
        ArrayList<Integer> result = new ArrayList<Integer>();
        for (int i = 0; i < subset.size(); i++) {
            int elem = subset.get(i);
            if (reachable[elem]) {
                result.add(Integer.valueOf(elem));
            }
        }
        result.trimToSize();
        return result;
    }

    private static final class IntSeq {
        final int[] values;
        final int hash;
        IntSeq(int[] values) {
            this.values = values;
            this.hash = Arrays.hashCode(values);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof IntSeq && Arrays.equals(values, ((IntSeq) other).values);
        }
    }

    /** Minimal XLogInfo providing only the fields read by HeuristicsMiner and ImprovedContinuousSemantics. */
    private static final class MinimalXLogInfo implements XLogInfo {
        private final XLog log;
        private final XEventClassifier classifier;
        private final XEventClasses eventClasses;
        private final int numTraces;
        private final int numEvents;

        MinimalXLogInfo(XLog log, XEventClassifier classifier, XEventClasses eventClasses, int numTraces, int numEvents) {
            this.log = log;
            this.classifier = classifier;
            this.eventClasses = eventClasses;
            this.numTraces = numTraces;
            this.numEvents = numEvents;
        }

        @Override public XLog getLog() { return log; }
        @Override public int getNumberOfEvents() { return numEvents; }
        @Override public int getNumberOfTraces() { return numTraces; }
        @Override public XEventClasses getEventClasses(XEventClassifier c) { return eventClasses; }
        @Override public Collection<XEventClassifier> getEventClassifiers() { return Collections.singletonList(classifier); }
        @Override public XEventClasses getEventClasses() { return eventClasses; }
        @Override public XEventClasses getResourceClasses() { return eventClasses; }
        @Override public XEventClasses getNameClasses() { return eventClasses; }
        @Override public XEventClasses getTransitionClasses() { return eventClasses; }
        @Override public XTimeBounds getLogTimeBoundaries() { return null; }
        @Override public XTimeBounds getTraceTimeBoundaries(XTrace trace) { return null; }
        @Override public XAttributeInfo getLogAttributeInfo() { return null; }
        @Override public XAttributeInfo getTraceAttributeInfo() { return null; }
        @Override public XAttributeInfo getEventAttributeInfo() { return null; }
        @Override public XAttributeInfo getMetaAttributeInfo() { return null; }
    }
}
