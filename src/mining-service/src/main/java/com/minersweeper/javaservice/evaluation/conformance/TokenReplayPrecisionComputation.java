package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.app.logging.TimingTrace;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import org.deckfour.xes.model.XLog;
import org.processmining.models.semantics.petrinet.Marking;

public class TokenReplayPrecisionComputation {
    private static final String COMPLETE_SUFFIX = "+complete";
    private final XLog log;
    private final TokenReplayEngine engine;
    private final TimingTrace timing;
    private TokenReplayPrecisionResult result;

    public TokenReplayPrecisionComputation(XLog log, TokenReplayEngine engine, TimingTrace timing) {
        this.log = log; this.engine = engine; this.timing = timing;
    }

    public synchronized TokenReplayPrecisionResult compute() {
        if (result != null) return result;
        long start = TimingTrace.nowNs();
        LogReplayStatistics statistics = engine.statistics(log);
        long replayed = 0L, activatedCount = 0L, escapingCount = 0L, replayedEdges = 0L;
        Set<String> matchingLabels = new HashSet<String>();
        if (engine.getClass() == TokenReplayEngine.class) {
            ArrayDeque<IntFrame> stack = new ArrayDeque<IntFrame>();
            stack.push(new IntFrame(0, engine.initialMarkingArray(), statistics));
            while (!stack.isEmpty()) {
                ExecutionChecks.check();
                IntFrame frame = stack.peek();
                if (!frame.counted) {
                    frame.counted = true;
                    replayed += statistics.nodeCounts[frame.node];
                    Set<String> activated = normalize(engine.visibleActivitiesEventuallyEnabledInt(frame.marking));
                    if (!activated.isEmpty()) {
                        int first = statistics.childStarts[frame.node];
                        int end = statistics.childStarts[frame.node + 1];
                        int matchingCount = 0;
                        if (end == first + 1) {
                            matchingCount = activated.contains(childActivity(statistics, first)) ? 1 : 0;
                        } else if (end > first) {
                            matchingLabels.clear();
                            for (int edge = first; edge < end; edge++) {
                                String activity = childActivity(statistics, edge);
                                if (activated.contains(activity)) matchingLabels.add(activity);
                            }
                            matchingCount = matchingLabels.size();
                        }
                        long count = statistics.nodeCounts[frame.node];
                        activatedCount += count * activated.size();
                        escapingCount += count * (activated.size() - matchingCount);
                    }
                }
                if (frame.nextChild >= statistics.childStarts[frame.node + 1]) { stack.pop(); continue; }
                int child = statistics.childNodes[frame.nextChild++];
                TokenReplayEngine.IntTraceReplay step = engine.advancePrefixInt(
                    frame.marking, statistics.activities.get(statistics.nodeActivities[child])
                );
                replayedEdges++;
                if (step.fit) stack.push(new IntFrame(child, step.marking, statistics));
            }
        } else {
            ArrayDeque<Frame> stack = new ArrayDeque<Frame>();
            stack.push(new Frame(0, engine.initialPrefixMarking(), statistics));
            while (!stack.isEmpty()) {
                ExecutionChecks.check();
                Frame frame = stack.peek();
                if (!frame.counted) {
                    frame.counted = true;
                    replayed += statistics.nodeCounts[frame.node];
                    Set<String> activated = normalize(engine.visibleActivitiesEventuallyEnabled(frame.marking));
                    if (!activated.isEmpty()) {
                        int first = statistics.childStarts[frame.node];
                        int end = statistics.childStarts[frame.node + 1];
                        int matchingCount = 0;
                        if (end == first + 1) {
                            matchingCount = activated.contains(childActivity(statistics, first)) ? 1 : 0;
                        } else if (end > first) {
                            matchingLabels.clear();
                            for (int edge = first; edge < end; edge++) {
                                String activity = childActivity(statistics, edge);
                                if (activated.contains(activity)) matchingLabels.add(activity);
                            }
                            matchingCount = matchingLabels.size();
                        }
                        long count = statistics.nodeCounts[frame.node];
                        activatedCount += count * activated.size();
                        escapingCount += count * (activated.size() - matchingCount);
                    }
                }
                if (frame.nextChild >= statistics.childStarts[frame.node + 1]) { stack.pop(); continue; }
                int child = statistics.childNodes[frame.nextChild++];
                TokenReplayEngine.TraceReplay step = engine.advancePrefix(
                    frame.marking, statistics.activities.get(statistics.nodeActivities[child])
                );
                replayedEdges++;
                // An unfit prefix makes all descendants unfit under the existing policy.
                if (step.fit()) stack.push(new Frame(child, step.marking(), statistics));
            }
        }
        result = new TokenReplayPrecisionResult(statistics.prefixCount, replayed, activatedCount, escapingCount);
        if (timing != null) {
            timing.putField("token_prefix_nodes", Integer.toString(statistics.prefixNodes));
            timing.putField("token_prefix_edges_replayed", Long.toString(replayedEdges));
            timing.markFromStart("token_precision_ms", start);
        }
        return result;
    }

    private static String childActivity(LogReplayStatistics statistics, int edge) {
        return normalize(statistics.activities.get(statistics.nodeActivities[statistics.childNodes[edge]]));
    }

    private static Set<String> normalize(Set<String> activities) {
        for (String activity : activities) {
            if (activity == null || activity.endsWith(COMPLETE_SUFFIX)) {
                Set<String> normalized = new HashSet<String>();
                for (String raw : activities) {
                    if (raw != null) normalized.add(normalize(raw));
                }
                return normalized;
            }
        }
        return activities;
    }

    private static String normalize(String activity) {
        return activity.endsWith(COMPLETE_SUFFIX)
            ? activity.substring(0, activity.length() - COMPLETE_SUFFIX.length()) : activity;
    }
    private static final class IntFrame {
        final int node;
        final int[] marking;
        int nextChild;
        boolean counted;
        IntFrame(int node, int[] marking, LogReplayStatistics statistics) {
            this.node = node; this.marking = marking; nextChild = statistics.childStarts[node];
        }
    }

    private static final class Frame {
        final int node;
        final Marking marking;
        int nextChild;
        boolean counted;
        Frame(int node, Marking marking, LogReplayStatistics statistics) {
            this.node = node; this.marking = marking; nextChild = statistics.childStarts[node];
        }
    }
}
