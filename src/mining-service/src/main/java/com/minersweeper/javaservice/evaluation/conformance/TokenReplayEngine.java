package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.connectionfactories.logpetrinet.TransEvClassMapping;

public class TokenReplayEngine {
    private static final int MAX_HIDDEN_RECURSION_DEPTH = 2;
    private static final int MAX_FINAL_MARKING_ITERATIONS = 5;
    private static final long MAX_CACHE_BYTES = 4L * 1024L * 1024L;
    private static final int[] EMPTY_INTS = new int[0];

    private static final Comparator<HiddenPath> HIDDEN_PATH_COMPARATOR = new Comparator<HiddenPath>() {
        @Override
        public int compare(HiddenPath left, HiddenPath right) {
            int sizeComparison = left.transitions.length - right.transitions.length;
            return sizeComparison != 0 ? sizeComparison : left.key.compareTo(right.key);
        }
    };

    private final Petrinet net;
    private final Marking initialMarking;
    private final Marking finalMarking;
    private final XEventClassifier classifier;
    private final TransEvClassMapping mapping;
    final CompiledReplayNet compiled;

    private final int[] initialVec;
    private final long initialTokenCount;
    private final int[] finalVec;
    private final int[] finalPlaces;
    private final long finalTokenCount;

    private Map<String, int[]> visibleTransitionIdsByActivity;
    private String[] activityByVisibleTransitionId;

    // Owned by this evaluation's engine. Neither buffer escapes the hidden search.
    private final PathBuffer[] pathBuffers = new PathBuffer[MAX_HIDDEN_RECURSION_DEPTH];
    private final IntMarkingKey probe = new IntMarkingKey(EMPTY_INTS, false);
    private boolean[] hiddenVisited;
    private int[] hiddenMarking;

    private final Map<Integer, HiddenPath[]> hiddenTrees =
        new LinkedHashMap<Integer, HiddenPath[]>(16, 0.75f, true);
    private long hiddenTreeBytes;

    private final Map<IntMarkingKey, Set<String>> enabledActivityCache =
        new LinkedHashMap<IntMarkingKey, Set<String>>(16, 0.75f, true);
    private long enabledCacheBytes;

    public TokenReplayEngine(
        Petrinet net,
        Marking initialMarking,
        Marking finalMarking,
        XEventClassifier classifier,
        TransEvClassMapping mapping
    ) {
        this(net, initialMarking, finalMarking, classifier, mapping,
            new CompiledReplayNet(net, initialMarking, Collections.singletonList(finalMarking)));
    }

    public TokenReplayEngine(
        Petrinet net,
        Marking initialMarking,
        Marking finalMarking,
        XEventClassifier classifier,
        TransEvClassMapping mapping,
        CompiledReplayNet compiled
    ) {
        this.compiled = compiled;
        for (int i = 0; i < pathBuffers.length; i++) pathBuffers[i] = new PathBuffer();
        this.net = net;
        this.initialMarking = initialMarking == null ? new Marking() : initialMarking;
        this.finalMarking = finalMarking == null ? new Marking() : finalMarking;
        this.classifier = classifier;
        this.mapping = mapping;

        this.initialVec = compiled.toMarkingArray(this.initialMarking);
        this.initialTokenCount = sumTokens(this.initialVec);
        this.finalVec = compiled.toMarkingArray(this.finalMarking);
        this.finalTokenCount = sumTokens(this.finalVec);

        int fCount = 0;
        for (int p = 0; p < compiled.numPlaces; p++) {
            if (this.finalVec[p] > 0) fCount++;
        }
        this.finalPlaces = new int[fCount];
        int fIdx = 0;
        for (int p = 0; p < compiled.numPlaces; p++) {
            if (this.finalVec[p] > 0) this.finalPlaces[fIdx++] = p;
        }
    }

    public LogReplayStatistics statistics(XLog log) {
        return LogReplayStatistics.forLog(log, classifier);
    }

    public Map<List<String>, Integer> variantsByActivitySequence(XLog log) {
        return statistics(log).variants();
    }

    public Marking initialPrefixMarking() {
        return compiled.toMarking(initialVec);
    }

    int[] initialMarkingArray() {
        return initialVec.clone();
    }

    public TraceReplay advancePrefix(Marking parent, String activity) {
        IntTraceReplay replay = advancePrefixInt(compiled.toMarkingArray(parent), activity);
        return toTraceReplay(replay);
    }

    IntTraceReplay advancePrefixInt(int[] parent, String activity) {
        int[] marking = new int[parent.length];
        Counts counts = new Counts();
        boolean fit = advancePrefixInto(parent, marking, transitionsForActivity(activity), counts);
        return new IntTraceReplay(marking, counts, null, fit);
    }

    boolean advancePrefixInto(int[] parent, int[] marking, int[] candidates, Counts counts) {
        ExecutionChecks.check();
        System.arraycopy(parent, 0, marking, 0, parent.length);
        return replayStep(candidates, marking, counts, null, true);
    }

    public List<String> activitiesOf(XTrace trace) {
        List<String> activities = new ArrayList<String>(trace.size());
        for (XEvent event : trace) {
            ExecutionChecks.check();
            String activity = classifier.getClassIdentity(event);
            if (activity != null) {
                activities.add(activity);
            }
        }
        return activities;
    }

    public TraceReplay replayFitnessTrace(List<String> activities) {
        return toTraceReplay(replayFitnessTraceInt(activities));
    }

    IntTraceReplay replayFitnessTraceInt(List<String> activities) {
        IntTraceReplay replay = fitnessBuffer();
        replayFitnessInto(replay, activities, null, null);
        return replay;
    }

    IntTraceReplay fitnessBuffer() {
        return new IntTraceReplay(new int[compiled.numPlaces], new Counts(), new int[compiled.numTransitions], false);
    }

    void replayFitnessInto(IntTraceReplay replay, List<String> activities, int[] ids, int[][] candidates) {
        ExecutionChecks.check();
        int[] marking = replay.marking;
        System.arraycopy(initialVec, 0, marking, 0, marking.length);
        Counts counts = replay.counts;
        counts.missing = counts.consumed = counts.remaining = 0L;
        counts.produced = initialTokenCount;
        int[] activations = replay.activations;
        Arrays.fill(activations, 0);
        boolean fit = true;
        int length = ids == null ? activities.size() : ids.length;
        for (int i = 0; i < length; i++) {
            ExecutionChecks.check();
            int[] options = ids == null ? transitionsForActivity(activities.get(i)) : candidates[ids[i]];
            fit &= replayStep(options, marking, counts, activations, false);
        }
        reachFinalMarkingThroughHidden(marking, counts, activations);
        counts.missing += missingFinalTokens(marking);
        counts.consumed += finalTokenCount;
        counts.remaining += remainingTokens(marking);
        replay.fit = fit && counts.missing == 0L && counts.remaining == 0L;
    }

    public TraceReplay replayPrefix(List<String> activities) {
        ExecutionChecks.check();
        int[] marking = initialVec.clone();
        Counts counts = new Counts();
        for (int i = 0; i < activities.size(); i++) {
            ExecutionChecks.check();
            if (!replayStep(transitionsForActivity(activities.get(i)), marking, counts, null, true)) {
                return toTraceReplay(new IntTraceReplay(marking, counts, null, false));
            }
        }
        return toTraceReplay(new IntTraceReplay(marking, counts, null, true));
    }

    public Set<String> visibleActivitiesEventuallyEnabled(Marking sourceMarking) {
        return visibleActivitiesEventuallyEnabledInt(compiled.toMarkingArray(sourceMarking));
    }

    Set<String> visibleActivitiesEventuallyEnabledInt(int[] sourceMarking) {
        probe.reset(sourceMarking);
        Set<String> cached = enabledActivityCache.get(probe);
        if (cached != null) {
            return cached;
        }

        ensureVisibleTransitionIndex();
        Set<String> activities = new LinkedHashSet<String>();
        collectEnabled(sourceMarking, t -> {
            String activity = activityByVisibleTransitionId[t];
            if (activity != null) activities.add(activity);
        });
        Set<String> immutable = Collections.unmodifiableSet(activities);
        long bytes = probe.estimatedBytes() + 96L + 48L * immutable.size();
        if (bytes <= MAX_CACHE_BYTES) {
            while (!enabledActivityCache.isEmpty() && enabledCacheBytes + bytes > MAX_CACHE_BYTES) {
                ExecutionChecks.check();
                Iterator<Map.Entry<IntMarkingKey, Set<String>>> it = enabledActivityCache.entrySet().iterator();
                Map.Entry<IntMarkingKey, Set<String>> oldest = it.next();
                enabledCacheBytes -= oldest.getKey().estimatedBytes() + 96L + 48L * oldest.getValue().size();
                it.remove();
            }
            enabledActivityCache.put(new IntMarkingKey(sourceMarking, true), immutable);
            enabledCacheBytes += bytes;
        }
        return immutable;
    }

    private void collectEnabled(int[] sourceMarking, java.util.function.IntConsumer enabled) {
        int numTransitions = compiled.numTransitions;
        boolean[] visited = null;
        int[] scratchMarking = null;
        for (int t = 0; t < numTransitions; t++) {
            ExecutionChecks.check();
            if (compiled.invisible[t]) {
                continue;
            }
            if (isEnabled(t, sourceMarking)) {
                enabled.accept(t);
                continue;
            }
            if (!hasAnyHiddenPathToMissingPlace(t, sourceMarking)) {
                continue;
            }
            if (visited == null) {
                visited = resetHiddenVisited();
                if (hiddenMarking == null) {
                    hiddenMarking = new int[compiled.numPlaces];
                }
                scratchMarking = hiddenMarking;
            } else {
                Arrays.fill(visited, false);
            }
            System.arraycopy(sourceMarking, 0, scratchMarking, 0, compiled.numPlaces);
            applyHiddenTransitionsRecursive(t, scratchMarking, null, null, visited, 0);
            if (isEnabled(t, scratchMarking)) {
                enabled.accept(t);
            }
        }
    }

    private LogReplayStatistics indexedLog;
    private int[][] candidatesByActivity;

    int[][] candidates(LogReplayStatistics statistics) {
        if (indexedLog != statistics) {
            int[][] index = new int[statistics.activities.size()][];
            for (int i = 0; i < index.length; i++) {
                ExecutionChecks.check();
                index[i] = transitionsForActivity(statistics.activities.get(i));
            }
            candidatesByActivity = index;
            indexedLog = statistics;
        }
        return candidatesByActivity;
    }

    final class EnabledLabels implements java.util.function.IntConsumer {
        private final int[] labels = new int[compiled.numTransitions];
        private final Map<IntMarkingKey, long[]> cache = new LinkedHashMap<>(16, 0.75f, true);
        private final int capacity;
        private final int words;
        private long[] bits;

        EnabledLabels(LogReplayStatistics statistics) {
            ensureVisibleTransitionIndex();
            Map<String, Integer> ids = new HashMap<>(statistics.normalizedLabels);
            Arrays.fill(labels, -1);
            for (int t = 0; t < labels.length; t++) {
                ExecutionChecks.check();
                if (compiled.invisible[t]) continue;
                String raw = activityByVisibleTransitionId[t];
                if (raw == null) continue;
                String label = LogReplayStatistics.normalize(raw);
                labels[t] = ids.computeIfAbsent(label, ignored -> ids.size());
            }
            words = (ids.size() + 63) >>> 6;
            capacity = (int) (MAX_CACHE_BYTES / (144L + 4L * compiled.numPlaces + 8L * words));
        }

        @Override public void accept(int transition) {
            int id = labels[transition];
            if (id < 0) return;
            bits[id >>> 6] |= 1L << id;
        }

        long[] at(int[] marking) {
            probe.reset(marking);
            long[] hit = cache.get(probe);
            if (hit != null) return hit;
            bits = new long[words];
            collectEnabled(marking, this);
            if (capacity > 0) {
                if (cache.size() == capacity) {
                    ExecutionChecks.check();
                    cache.remove(cache.keySet().iterator().next());
                }
                cache.put(new IntMarkingKey(marking, true), bits);
            }
            return bits;
        }
    }

    public Petrinet getNet() {
        return net;
    }

    private boolean replayStep(int[] candidates, int[] marking, Counts counts, int[] activations, boolean prefix) {
        if (candidates.length == 0) {
            if (counts != null) counts.missing++;
            return false;
        }
        int transition = chooseTransition(candidates, marking);
        if (!isEnabled(transition, marking)) {
            applyHiddenTransitionsInPlace(transition, marking, counts, activations);
        }
        boolean enabled = isEnabled(transition, marking);
        if (!enabled) {
            if (prefix) return false;
            counts.missing += addMissingTokens(transition, marking);
        }
        fire(transition, marking, counts, activations);
        return enabled;
    }

    private int chooseTransition(int[] candidates, int[] marking) {
        if (candidates.length == 1) {
            ExecutionChecks.check();
            return candidates[0];
        }
        for (int i = 0; i < candidates.length; i++) {
            ExecutionChecks.check();
            if (isEnabled(candidates[i], marking)) {
                return candidates[i];
            }
        }
        int best = candidates[0];
        int bestDistance = Integer.MAX_VALUE;
        for (int i = 0; i < candidates.length; i++) {
            ExecutionChecks.check();
            int candidate = candidates[i];
            int distance = hiddenDistanceToEnable(candidate, marking);
            if (distance < bestDistance) {
                best = candidate;
                bestDistance = distance;
            }
        }
        return best;
    }

    private void applyHiddenTransitionsInPlace(
        int target,
        int[] marking,
        Counts counts,
        int[] activations
    ) {
        if (!hasAnyHiddenPathToMissingPlace(target, marking)) {
            return;
        }
        applyHiddenTransitionsRecursive(target, marking, counts, activations, resetHiddenVisited(), 0);
    }

    private boolean[] resetHiddenVisited() {
        if (hiddenVisited == null) {
            hiddenVisited = new boolean[compiled.numTransitions];
        } else {
            Arrays.fill(hiddenVisited, false);
        }
        return hiddenVisited;
    }

    private void applyHiddenTransitionsRecursive(
        int target,
        int[] marking,
        Counts counts,
        int[] activations,
        boolean[] visited,
        int recursionDepth
    ) {
        if (recursionDepth >= MAX_HIDDEN_RECURSION_DEPTH || visited[target]) {
            return;
        }
        visited[target] = true;

        boolean changed;
        do {
            changed = false;
            PathBuffer paths = hiddenPaths(target, marking, recursionDepth);
            for (int pIdx = 0, pLen = paths.size; pIdx < pLen; pIdx++) {
                ExecutionChecks.check();
                int[] path = paths.values[pIdx].transitions;
                for (int hIdx = 0; hIdx < path.length; hIdx++) {
                    ExecutionChecks.check();
                    int hidden = path[hIdx];
                    if (hidden == target || visited[hidden]) {
                        continue;
                    }
                    if (!isEnabled(hidden, marking)) {
                        applyHiddenTransitionsRecursive(
                            hidden, marking, counts, activations, visited, recursionDepth + 1
                        );
                    }
                    if (isEnabled(hidden, marking)) {
                        fire(hidden, marking, counts, activations);
                        visited[hidden] = true;
                        changed = true;
                    }
                    if (isEnabled(target, marking)) {
                        return;
                    }
                }
            }
        } while (changed && !isEnabled(target, marking));
    }

    private void reachFinalMarkingThroughHidden(int[] marking, Counts counts, int[] activations) {
        for (int iteration = 0; iteration < MAX_FINAL_MARKING_ITERATIONS && !hasFinalTokens(marking); iteration++) {
            ExecutionChecks.check();
            boolean changed = false;
            PathBuffer paths = hiddenPaths(-1, marking, 0);
            for (int pIdx = 0, pLen = paths.size; pIdx < pLen; pIdx++) {
                ExecutionChecks.check();
                int[] path = paths.values[pIdx].transitions;
                for (int hIdx = 0; hIdx < path.length; hIdx++) {
                    ExecutionChecks.check();
                    int hidden = path[hIdx];
                    if (isEnabled(hidden, marking)) {
                        fire(hidden, marking, counts, activations);
                        changed = true;
                    } else {
                        break;
                    }
                    if (hasFinalTokens(marking)) {
                        return;
                    }
                }
            }
            if (!changed) {
                break;
            }
        }
    }

    private boolean hasAnyHiddenPathToMissingPlace(int target, int[] marking) {
        int[] inP = compiled.inPlaces[target];
        int[] inW = compiled.inWeights[target];
        for (int from : compiled.placesWithHiddenSuccessors) {
            if (marking[from] <= 0) continue;
            HiddenPath[] fromPaths = hiddenPathsFrom(from);
            for (int i = 0; i < inP.length; i++) {
                int to = inP[i];
                if (marking[to] < inW[i] && fromPaths[to] != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class PathBuffer {
        HiddenPath[] values = new HiddenPath[4];
        int size;

        void add(HiddenPath path) {
            if (size == values.length) values = Arrays.copyOf(values, size * 2);
            values[size++] = path;
        }
    }

    // Recursive searches must never overwrite their caller's ordered paths.
    private PathBuffer hiddenPaths(int target, int[] marking, int depth) {
        PathBuffer paths = pathBuffers[depth];
        Arrays.fill(paths.values, 0, paths.size, null);
        paths.size = 0;
        int[] destinations = target < 0 ? finalPlaces : compiled.inPlaces[target];
        for (int from : compiled.placesWithHiddenSuccessors) {
            if (marking[from] <= 0) continue;
            ExecutionChecks.check();
            HiddenPath[] tree = hiddenPathsFrom(from);
            for (int i = 0; i < destinations.length; i++) {
                int to = destinations[i];
                if (target >= 0 && marking[to] >= compiled.inWeights[target][i]) continue;
                ExecutionChecks.check();
                if (tree[to] != null) paths.add(tree[to]);
            }
        }
        if (paths.size > 1) Arrays.sort(paths.values, 0, paths.size, HIDDEN_PATH_COMPARATOR);
        return paths;
    }

    private int hiddenDistanceToEnable(int transition, int[] marking) {
        if (isEnabled(transition, marking)) {
            return 0;
        }
        int[] inP = compiled.inPlaces[transition];
        int[] inW = compiled.inWeights[transition];
        int best = Integer.MAX_VALUE;
        for (int from : compiled.placesWithHiddenSuccessors) {
            if (marking[from] <= 0) continue;
            HiddenPath[] fromPaths = hiddenPathsFrom(from);
            for (int i = 0; i < inP.length; i++) {
                int to = inP[i];
                if (marking[to] < inW[i]) {
                    HiddenPath hp = fromPaths[to];
                    if (hp != null && hp.transitions.length < best) {
                        best = hp.transitions.length;
                    }
                }
            }
        }
        return best;
    }

    private HiddenPath[] hiddenPathsFrom(int source) {
        Integer sourceKey = compiled.hiddenSourceKeys[source];
        HiddenPath[] cached = hiddenTrees.get(sourceKey);
        if (cached != null) {
            return cached;
        }
        int numPlaces = compiled.numPlaces;
        HiddenPath[] paths = new HiddenPath[numPlaces];
        boolean[] visited = new boolean[numPlaces];
        int[] queue = new int[numPlaces];
        int qHead = 0;
        int qTail = 0;
        visited[source] = true;
        queue[qTail++] = source;
        int reachedCount = 0;

        while (qHead < qTail) {
            ExecutionChecks.check();
            int place = queue[qHead++];
            HiddenPath parentPath = paths[place];
            int[] hiddenSuccs = compiled.hiddenSuccessorIds[place];
            for (int h = 0; h < hiddenSuccs.length; h++) {
                ExecutionChecks.check();
                int hidden = hiddenSuccs[h];
                int[] targets = compiled.targetPlaceIds[hidden];
                HiddenPath stepPath = null;
                for (int t = 0; t < targets.length; t++) {
                    ExecutionChecks.check();
                    int target = targets[t];
                    if (visited[target]) continue;
                    visited[target] = true;
                    if (stepPath == null) {
                        stepPath = extendPath(parentPath, hidden);
                    }
                    paths[target] = stepPath;
                    reachedCount++;
                    queue[qTail++] = target;
                }
            }
        }

        long bytes = 128L + 8L * numPlaces + 112L * reachedCount;
        if (bytes <= MAX_CACHE_BYTES) {
            while (!hiddenTrees.isEmpty() && hiddenTreeBytes + bytes > MAX_CACHE_BYTES) {
                ExecutionChecks.check();
                Iterator<HiddenPath[]> it = hiddenTrees.values().iterator();
                HiddenPath[] evicted = it.next();
                hiddenTreeBytes -= estimateTreeBytes(evicted);
                it.remove();
            }
            hiddenTrees.put(sourceKey, paths);
            hiddenTreeBytes += bytes;
        }
        return paths;
    }

    private static long estimateTreeBytes(HiddenPath[] tree) {
        int reached = 0;
        for (int i = 0; i < tree.length; i++) {
            if (tree[i] != null) reached++;
        }
        return 128L + 8L * tree.length + 112L * reached;
    }

    private HiddenPath extendPath(HiddenPath parent, int transitionId) {
        String rankStr = compiled.transitionRankStrings[transitionId];
        if (parent == null) {
            return new HiddenPath(new int[] { transitionId }, rankStr);
        }
        int len = parent.transitions.length;
        int[] next = Arrays.copyOf(parent.transitions, len + 1);
        next[len] = transitionId;
        return new HiddenPath(next, parent.key + "|" + rankStr);
    }

    private boolean isEnabled(int transition, int[] marking) {
        int[] ps = compiled.inPlaces[transition];
        int[] ws = compiled.inWeights[transition];
        for (int i = 0; i < ps.length; i++) {
            ExecutionChecks.check();
            if (marking[ps[i]] < ws[i]) {
                return false;
            }
        }
        return true;
    }

    private long addMissingTokens(int transition, int[] marking) {
        long missing = 0L;
        int[] ps = compiled.inPlaces[transition];
        int[] ws = compiled.inWeights[transition];
        for (int i = 0; i < ps.length; i++) {
            ExecutionChecks.check();
            int p = ps[i];
            int available = marking[p];
            int needed = ws[i];
            if (available < needed) {
                int delta = needed - available;
                marking[p] = available + delta;
                missing += delta;
            }
        }
        return missing;
    }

    private void fire(int transition, int[] marking, Counts counts, int[] activations) {
        int[] inP = compiled.inPlaces[transition];
        int[] inW = compiled.inWeights[transition];
        for (int i = 0; i < inP.length; i++) {
            ExecutionChecks.check();
            int p = inP[i];
            int next = marking[p] - inW[i];
            marking[p] = next > 0 ? next : 0;
        }
        int[] outP = compiled.outPlaces[transition];
        int[] outW = compiled.outWeights[transition];
        for (int i = 0; i < outP.length; i++) {
            ExecutionChecks.check();
            marking[outP[i]] += outW[i];
        }
        if (counts != null) {
            counts.consumed += compiled.consumedTokens[transition];
            counts.produced += compiled.producedTokens[transition];
        }
        if (activations != null) {
            activations[transition]++;
        }
    }

    private long missingFinalTokens(int[] marking) {
        long missing = 0L;
        for (int i = 0; i < finalPlaces.length; i++) {
            ExecutionChecks.check();
            int p = finalPlaces[i];
            int current = marking[p];
            int expected = finalVec[p];
            if (current < expected) {
                missing += expected - current;
            }
        }
        return missing;
    }

    private long remainingTokens(int[] marking) {
        long remaining = 0L;
        int numPlaces = compiled.numPlaces;
        for (int p = 0; p < numPlaces; p++) {
            int current = marking[p];
            if (current > 0) {
                ExecutionChecks.check();
                int expected = finalVec[p];
                if (current > expected) {
                    remaining += current - expected;
                }
            }
        }
        return remaining;
    }

    private boolean hasFinalTokens(int[] marking) {
        for (int i = 0; i < finalPlaces.length; i++) {
            ExecutionChecks.check();
            int p = finalPlaces[i];
            if (marking[p] < finalVec[p]) {
                return false;
            }
        }
        return true;
    }

    private static long sumTokens(int[] vec) {
        long total = 0L;
        for (int i = 0; i < vec.length; i++) {
            total += vec[i];
        }
        return total;
    }

    private int[] transitionsForActivity(String activity) {
        ensureVisibleTransitionIndex();
        int[] ids = visibleTransitionIdsByActivity.get(activity);
        return ids == null ? EMPTY_INTS : ids;
    }

    private void ensureVisibleTransitionIndex() {
        if (visibleTransitionIdsByActivity != null) {
            return;
        }
        Map<String, List<Integer>> byAct = new HashMap<String, List<Integer>>();
        activityByVisibleTransitionId = new String[compiled.numTransitions];
        for (int t = 0; t < compiled.numTransitions; t++) {
            ExecutionChecks.check();
            if (compiled.invisible[t]) {
                continue;
            }
            String activity = resolveActivity(compiled.transitionArray[t]);
            activityByVisibleTransitionId[t] = activity;
            if (activity == null) {
                continue;
            }
            addTransitionIndex(byAct, activity, t);
            if (activity.endsWith("+complete")) {
                addTransitionIndex(byAct, activity.substring(0, activity.length() - "+complete".length()), t);
            }
        }
        visibleTransitionIdsByActivity = new HashMap<String, int[]>(byAct.size() * 2 + 1);
        for (Map.Entry<String, List<Integer>> entry : byAct.entrySet()) {
            List<Integer> list = entry.getValue();
            int[] arr = new int[list.size()];
            for (int i = 0; i < arr.length; i++) {
                arr[i] = list.get(i).intValue();
            }
            visibleTransitionIdsByActivity.put(entry.getKey(), arr);
        }
    }

    private static void addTransitionIndex(Map<String, List<Integer>> map, String activity, int t) {
        List<Integer> list = map.get(activity);
        if (list == null) {
            list = new ArrayList<Integer>(2);
            map.put(activity, list);
        }
        list.add(Integer.valueOf(t));
    }

    private String resolveActivity(Transition transition) {
        XEventClass eventClass = mapping.get(transition);
        String activity = eventClass == null ? transition.getLabel() : eventClass.getId();
        if (activity == null || "DUMMY".equals(activity)) {
            activity = transition.getLabel();
        }
        return activity;
    }

    private TraceReplay toTraceReplay(IntTraceReplay replay) {
        Map<Transition, Integer> actMap = new LinkedHashMap<Transition, Integer>();
        if (replay.activations != null) {
            for (int t = 0; t < replay.activations.length; t++) {
                int count = replay.activations[t];
                if (count > 0) {
                    actMap.put(compiled.transitionArray[t], Integer.valueOf(count));
                }
            }
        }
        return new TraceReplay(compiled.toMarking(replay.marking), replay.counts, actMap, replay.fit);
    }

    public static void addActivation(Map<Transition, Integer> activations, Transition transition, int amount) {
        Integer current = activations.get(transition);
        activations.put(transition, Integer.valueOf((current == null ? 0 : current.intValue()) + amount));
    }

    public static class Counts {
        long missing;
        long consumed;
        long remaining;
        long produced;

        void add(Counts other, int multiplicity) {
            missing += other.missing * multiplicity;
            consumed += other.consumed * multiplicity;
            remaining += other.remaining * multiplicity;
            produced += other.produced * multiplicity;
        }
    }

    static final class IntTraceReplay {
        final int[] marking;
        final Counts counts;
        final int[] activations;
        boolean fit;

        IntTraceReplay(int[] marking, Counts counts, int[] activations, boolean fit) {
            this.marking = marking;
            this.counts = counts;
            this.activations = activations;
            this.fit = fit;
        }
    }

    public static class TraceReplay {
        final Marking marking;
        final Counts counts;
        final Map<Transition, Integer> activations;
        final boolean fit;

        TraceReplay(Marking marking, Counts counts, Map<Transition, Integer> activations, boolean fit) {
            this.marking = marking;
            this.counts = counts;
            this.activations = activations;
            this.fit = fit;
        }

        public Marking marking() {
            return marking;
        }

        public Counts counts() {
            return counts;
        }

        public Map<Transition, Integer> activations() {
            return activations;
        }

        public boolean fit() {
            return fit;
        }
    }

    private static final class HiddenPath {
        final int[] transitions;
        final String key;

        HiddenPath(int[] transitions, String key) {
            this.transitions = transitions;
            this.key = key;
        }
    }

    private static final class IntMarkingKey {
        private int[] tokens;
        private int hash;

        IntMarkingKey(int[] tokens, boolean copy) {
            reset(copy ? tokens.clone() : tokens);
        }

        void reset(int[] tokens) {
            this.tokens = tokens;
            this.hash = Arrays.hashCode(this.tokens);
        }

        long estimatedBytes() {
            return 48L + 4L * tokens.length;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IntMarkingKey && Arrays.equals(tokens, ((IntMarkingKey) other).tokens);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
