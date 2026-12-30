package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import gnu.trove.map.TIntObjectMap;
import gnu.trove.map.hash.TIntIntHashMap;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier.Transition;
import org.processmining.plugins.inductiveminer2.helperclasses.IntDfg;
import org.processmining.plugins.inductiveminer2.helperclasses.IntDfgImpl;
import org.processmining.plugins.inductiveminer2.helperclasses.MultiIntSet;
import org.processmining.plugins.inductiveminer2.loginfo.IMLog2IMLogInfo;
import org.processmining.plugins.inductiveminer2.loginfo.IMLogInfo;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.logs.IMLogImpl;

/** Log info for the activity-only, lifecycle and partial-trace variants. */
final class FastIMLogInfo {
    private final IntDfg dfg = new IntDfgImpl();
    private final TIntIntHashMap distances = IMLogInfo.createEmptyMinimumSelfDistancesMap();
    private final TIntObjectMap<MultiIntSet> between = IMLogInfo.createEmptyMinimumSelfDistancesBetweenMap();
    private final int[] lastPositions;
    private final int[] seenInTrace;
    private int count;
    private long events;

    private FastIMLogInfo(int activities) {
        lastPositions = new int[activities];
        seenInTrace = new int[activities];
    }

    static IMLog2IMLogInfo withFallback(IMLog2IMLogInfo fallback, boolean partial) {
        return log -> summarize(log, fallback, partial);
    }

    private static IMLogInfo summarize(IMLog log, IMLog2IMLogInfo fallback, boolean partial) {
        FastIMLog.Core core;
        if (!partial && log instanceof FastIMLog) {
            core = ((FastIMLog) log).core();
        } else if (partial && log instanceof FastIMLogPartialTraces) {
            core = ((FastIMLogPartialTraces) log).core();
        } else {
            return fallback.createLogInfo(log);
        }
        FastIMLogInfo summary = new FastIMLogInfo(log.getNumberOfActivities());
        core.visitTraces(summary::addTrace);
        return new IMLogInfo(summary.dfg, summary.between, summary.distances,
                summary.events, summary.events, summary.count);
    }

    static IMLog2IMLogInfo withLifecycleFallback(IMLog2IMLogInfo fallback) {
        return log -> {
            if (!(log instanceof FastIMLog)) return fallback.createLogInfo(log);
            Lifecycle summary = new Lifecycle(log.getNumberOfActivities());
            ((FastIMLog) log).core().visitTraces(summary::addTrace);
            summary.dfg.collapseParallelIntoDirectly();
            return new IMLogInfo(summary.dfg, IMLogInfo.createEmptyMinimumSelfDistancesBetweenMap(),
                    IMLogInfo.createEmptyMinimumSelfDistancesMap(), summary.events, summary.instances, log.size());
        };
    }

    private static final class Lifecycle {
        final IntDfg dfg = new IntDfgImpl();
        final int[] lastStart;
        final int[] startTrace;
        final int[] completions;
        final int[] openCount;
        final int[] active;
        final int[] activeIndex;
        long events;
        long instances;
        int trace;

        Lifecycle(int activities) {
            lastStart = new int[activities];
            startTrace = new int[activities];
            completions = new int[activities];
            openCount = new int[activities];
            active = new int[activities];
            activeIndex = new int[activities];
        }

        void addTrace(long[] row, int offset, int length, boolean startReliable, boolean endReliable) {
            ExecutionChecks.check();
            if (length == 0) {
                dfg.addEmptyTraces(1);
                return;
            }
            trace++;
            events += length;
            int end = offset + length;
            if (allComplete(row, offset, end)) {
                addCompleteTrace(row, offset, end);
                return;
            }
            int oldest = 0, next = 0, pending = 0;
            int activeSize = 0;
            int endFrom = offset;
            boolean activityCompleted = false;
            for (int i = offset; i < end; i++) {
                ExecutionChecks.check();
                int activity = IMLogImpl.getActivityIndex(row[i]);
                Transition lifecycle = FastIMLog.lifecycleTransition(row[i]);
                boolean start = lifecycle == Transition.start;
                boolean complete = lifecycle == Transition.complete;

                if (startTrace[activity] == 0) dfg.touchActivity(activity);
                // ProM removes ALL directly-follows opens on completion, including
                // implicit opens from other transitions. Only membership matters.
                if (start || startTrace[activity] != trace) {
                    int cursor = next;
                    for (int remaining = pending; remaining > 0; remaining--) {
                        ExecutionChecks.check();
                        if (cursor == 0) cursor = completions.length;
                        int previous = IMLogImpl.getActivityIndex(row[completions[--cursor]]);
                        dfg.getDirectlyFollowsGraph().addEdge(previous, activity, 1);
                    }
                    startTrace[activity] = trace;
                    lastStart[activity] = i;
                }
                if (start) {
                    if (openCount[activity]++ == 0) {
                        activeIndex[activity] = activeSize;
                        active[activeSize++] = activity;
                    }
                    if (!activityCompleted) dfg.getStartActivities().add(activity, 1);
                    endFrom = i + 1;
                } else if (complete) {
                    instances++;
                    dfg.getActivities().add(activity);
                    startTrace[activity] = -1; // Seen, but closed.
                    // walkBack stops at the latest closed start. Evict once, in
                    // order. A repeated completion always has a newer start, so
                    // at most one completion per activity survives in the ring.
                    while (pending > 0 && completions[oldest] < lastStart[activity]) {
                        if (++oldest == completions.length) oldest = 0;
                        pending--;
                    }
                    completions[next] = i;
                    if (++next == completions.length) next = 0;
                    pending++;

                    // Parallelism counts explicit starts and closes one at a time.
                    if (openCount[activity] == 0) {
                        if (!activityCompleted) dfg.getStartActivities().add(activity, 1);
                        endFrom = i;
                    } else if (--openCount[activity] == 0) {
                        int slot = activeIndex[activity];
                        int moved = active[--activeSize];
                        active[slot] = moved;
                        activeIndex[moved] = slot;
                    }
                    for (int j = 0; j < activeSize; j++) {
                        ExecutionChecks.check();
                        int parallel = active[j];
                        dfg.getConcurrencyGraph().addEdge(activity, parallel, openCount[parallel]);
                    }
                    activityCompleted = true;
                }
            }
            for (int j = 0; j < activeSize; j++) openCount[active[j]] = 0;
            // Only completions since the last explicit or unmatched start survive.
            for (int i = endFrom; i < end; i++) {
                if (FastIMLog.lifecycleTransition(row[i]) == Transition.complete) {
                    dfg.getEndActivities().add(IMLogImpl.getActivityIndex(row[i]));
                }
            }
        }

        private static boolean allComplete(long[] row, int offset, int end) {
            for (int i = offset; i < end; i++) {
                if (i != offset && ((i - offset) & 1023) == 0) ExecutionChecks.check();
                if (FastIMLog.lifecycleTransition(row[i]) != Transition.complete) return false;
            }
            return true;
        }

        private void addCompleteTrace(long[] row, int offset, int end) {
            // Every event closes its own instance. Only the previous completion
            // contributes a directly-follows edge, and no instance stays open.
            int previous = -1;
            instances += end - offset;
            for (int i = offset; i < end; i++) {
                ExecutionChecks.check();
                int activity = IMLogImpl.getActivityIndex(row[i]);
                if (startTrace[activity] == 0) {
                    dfg.touchActivity(activity);
                    startTrace[activity] = -1;
                }
                if (previous >= 0) {
                    ExecutionChecks.check();
                    dfg.getDirectlyFollowsGraph().addEdge(previous, activity, 1);
                }
                dfg.getActivities().add(activity);
                if (previous < 0) dfg.getStartActivities().add(activity, 1);
                previous = activity;
            }
            dfg.getEndActivities().add(previous, 1);
        }
    }

    void addTrace(long[] row, int offset, int length, boolean startReliable, boolean endReliable) {
        ExecutionChecks.check();
        if (length == 0) {
            if (startReliable && endReliable) {
                dfg.addEmptyTraces(1);
                count++;
            }
            return;
        }
        count++;
        events += length;
        int previous = -1;
        for (int i = offset, end = offset + length; i < end; i++) {
            int activity = IMLogImpl.getActivityIndex(row[i]);
            if (seenInTrace[activity] == 0) dfg.touchActivity(activity);
            dfg.getActivities().add(activity);
            if (seenInTrace[activity] == count) {
                int last = lastPositions[activity];
                int distance = i - last;
                int previousDistance = distances.get(activity);
                if (previousDistance == distances.getNoEntryValue()) previousDistance = Integer.MAX_VALUE;
                if (distance <= previousDistance) {
                    if (distance < previousDistance) {
                        distances.put(activity, distance);
                        between.put(activity, new MultiIntSet());
                    }
                    MultiIntSet intervening = between.get(activity);
                    for (int j = last + 1; j < i; j++) {
                        intervening.add(IMLogImpl.getActivityIndex(row[j]));
                    }
                }
            }
            seenInTrace[activity] = count;
            lastPositions[activity] = i;
            if (previous >= 0) {
                dfg.getDirectlyFollowsGraph().addEdge(previous, activity, 1);
            } else if (startReliable) {
                dfg.getStartActivities().add(activity, 1);
            }
            previous = activity;
        }
        if (endReliable) {
            dfg.getEndActivities().add(previous, 1);
        }
    }
}
