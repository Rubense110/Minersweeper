package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import gnu.trove.list.array.TIntArrayList;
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

/** Log info for the activity-only and partial-trace variants. */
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
        final TIntArrayList completions = new TIntArrayList();
        long events;
        long instances;
        int trace;

        Lifecycle(int activities) {
            lastStart = new int[activities];
            startTrace = new int[activities];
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
            completions.clear();
            MultiIntSet directlyFollowsOpen = new MultiIntSet();
            MultiIntSet explicitOpen = new MultiIntSet();
            MultiIntSet endedSinceStart = new MultiIntSet();
            boolean activityCompleted = false;
            int lastClosedStart = offset;
            for (int i = offset; i < end; i++) {
                ExecutionChecks.check();
                int activity = IMLogImpl.getActivityIndex(row[i]);
                Transition lifecycle = FastIMLog.lifecycleTransition(row[i]);
                boolean start = lifecycle == Transition.start;
                boolean complete = lifecycle == Transition.complete;
                boolean startsInstance = start || !directlyFollowsOpen.contains(activity);

                dfg.touchActivity(activity);
                if (startsInstance) {
                    // ProM scans backwards until it sees a start paired with a
                    // complete already seen in the scan. Visit only completes.
                    for (int j = completions.size() - 1; j >= 0 && completions.get(j) >= lastClosedStart; j--) {
                        ExecutionChecks.check();
                        dfg.getDirectlyFollowsGraph().addEdge(IMLogImpl.getActivityIndex(row[completions.get(j)]), activity, 1);
                    }
                    startTrace[activity] = trace;
                    lastStart[activity] = i;
                    if (!complete) directlyFollowsOpen.add(activity);
                }
                if (start) {
                    explicitOpen.add(activity);
                    if (!activityCompleted) dfg.getStartActivities().add(activity, 1);
                    endedSinceStart.clear();
                } else if (complete) {
                    instances++;
                    dfg.addActivity(activity);
                    completions.add(i);
                    if (!startsInstance) directlyFollowsOpen.remove(activity);
                    if (startTrace[activity] == trace) lastClosedStart = Math.max(lastClosedStart, lastStart[activity]);

                    if (explicitOpen.contains(activity)) {
                        explicitOpen.remove(activity, 1);
                    } else {
                        if (!activityCompleted) dfg.getStartActivities().add(activity, 1);
                        endedSinceStart.clear();
                    }
                    for (int parallel : explicitOpen) {
                        ExecutionChecks.check();
                        dfg.getConcurrencyGraph().addEdge(activity, parallel, explicitOpen.getCardinalityOf(parallel));
                    }
                    endedSinceStart.add(activity);
                    activityCompleted = true;
                }
            }
            dfg.getEndActivities().addAll(endedSinceStart);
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
                dfg.touchActivity(activity);
                if (previous >= 0) {
                    ExecutionChecks.check();
                    dfg.getDirectlyFollowsGraph().addEdge(previous, activity, 1);
                }
                dfg.addActivity(activity);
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
            dfg.addActivity(activity);
            if (seenInTrace[activity] == count) {
                int last = lastPositions[activity];
                int distance = i - last;
                int previousDistance = distances.containsKey(activity) ? distances.get(activity) : Integer.MAX_VALUE;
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
