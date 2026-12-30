package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.app.logging.TimingTrace;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.deckfour.xes.model.XLog;
import org.processmining.models.semantics.petrinet.Marking;

public class TokenReplayPrecisionComputation {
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
        int levels = statistics.maxDepth + 1;
        int[] next = new int[levels];
        int depth = 0, node = 0;
        if (engine.getClass() == TokenReplayEngine.class) {
            int[][] candidates = engine.candidates(statistics);
            TokenReplayEngine.EnabledLabels enabled = engine.new EnabledLabels(statistics);
            long[] matched = new long[(statistics.normalizedLabels.size() + 63) >>> 6];
            int[][] markings = new int[levels][];
            markings[0] = engine.initialMarkingArray();
            while (depth >= 0) {
                ExecutionChecks.check();
                long count = statistics.nodeCounts[node];
                replayed += count;
                long[] bits = enabled.at(markings[depth]);
                int active = 0, matches = 0;
                for (long word : bits) active += Long.bitCount(word);
                int first = statistics.firstChild[node];
                if (first != 0 && active != 0) {
                    Arrays.fill(matched, 0L);
                    for (int child = first; child != 0; child = statistics.nextSibling[child]) {
                        int id = statistics.normalizedIds[statistics.nodeActivities[child]];
                        int word = id >>> 6;
                        long mask = 1L << id;
                        if ((bits[word] & mask) != 0 && (matched[word] & mask) == 0) {
                            matched[word] |= mask;
                            matches++;
                        }
                    }
                }
                activatedCount += count * active;
                escapingCount += count * (active - matches);

                // Keep only the next unvisited child and one marking per depth.
                next[depth] = first;
                while (depth >= 0) {
                    ExecutionChecks.check();
                    int child = next[depth];
                    if (child == 0) { depth--; continue; }
                    next[depth] = statistics.nextSibling[child];
                    if (markings[depth + 1] == null) markings[depth + 1] = new int[markings[0].length];
                    replayedEdges++;
                    if (engine.advancePrefixInto(markings[depth], markings[depth + 1],
                            candidates[statistics.nodeActivities[child]], null)) {
                        node = child;
                        depth++;
                        break;
                    }
                }
            }
        } else {
            // Preserve virtual dispatch for custom engines.
            Marking[] markings = new Marking[levels];
            markings[0] = engine.initialPrefixMarking();
            Set<String> matching = new HashSet<>();
            while (depth >= 0) {
                ExecutionChecks.check();
                long count = statistics.nodeCounts[node];
                replayed += count;
                Set<String> active = normalize(engine.visibleActivitiesEventuallyEnabled(markings[depth]));
                matching.clear();
                next[depth] = statistics.firstChild[node];
                for (int child = next[depth]; child != 0; child = statistics.nextSibling[child]) {
                    String label = LogReplayStatistics.normalize(statistics.activities.get(statistics.nodeActivities[child]));
                    if (active.contains(label)) matching.add(label);
                }
                activatedCount += count * active.size();
                escapingCount += count * (active.size() - matching.size());
                while (depth >= 0) {
                    ExecutionChecks.check();
                    int child = next[depth];
                    if (child == 0) { depth--; continue; }
                    next[depth] = statistics.nextSibling[child];
                    TokenReplayEngine.TraceReplay step = engine.advancePrefix(markings[depth],
                        statistics.activities.get(statistics.nodeActivities[child]));
                    replayedEdges++;
                    if (step.fit()) {
                        node = child;
                        markings[++depth] = step.marking();
                        break;
                    }
                }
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

    private static Set<String> normalize(Set<String> activities) {
        for (String activity : activities) {
            if (activity == null || activity.endsWith("+complete")) {
                Set<String> normalized = new HashSet<String>();
                for (String raw : activities) {
                    if (raw != null) normalized.add(LogReplayStatistics.normalize(raw));
                }
                return normalized;
            }
        }
        return activities;
    }

}
