package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import gnu.trove.map.TIntObjectMap;
import gnu.trove.map.hash.TIntIntHashMap;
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
        core.visitTraces(summary);
        return new IMLogInfo(summary.dfg, summary.between, summary.distances,
                summary.events, summary.events, summary.count);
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
