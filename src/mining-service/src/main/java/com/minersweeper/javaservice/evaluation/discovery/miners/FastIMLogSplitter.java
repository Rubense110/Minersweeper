package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import gnu.trove.iterator.TIntIterator;
import gnu.trove.set.TIntSet;
import java.util.Arrays;
import java.util.List;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.logs.IMLogImpl;
import org.processmining.plugins.inductiveminer2.mining.MinerState;

final class FastIMLogSplitter {
    enum Mode { SEQUENCE, CONCURRENT, XOR, LOOP }

    private FastIMLogSplitter() {}

    static IMLog[] split(IMLog log, List<TIntSet> parts, MinerState state, Mode mode, boolean partial) {
        int count = parts.size();
        IMLog[] result = new IMLog[count];
        if (count == 0) return result;
        FastIMLog.Core[] copies = new FastIMLog.Core[count];
        int[] group = new int[log.getNumberOfActivities()];
        Arrays.fill(group, count); // Unassigned events cost +1 in every sequence partition.
        for (int p = 0; p < count; p++) {
            result[p] = log.clone();
            copies[p] = FastIMLog.coreOf(result[p]);
            for (TIntIterator it = parts.get(p).iterator(); it.hasNext();) group[it.next()] = p;
        }

        // All copies compact the same live rows. Their physical slots can differ from the input's.
        FastIMLog.Core first = copies[0];
        FastIMLog.OpenInstances open = mode == Mode.LOOP ? new FastIMLog.OpenInstances(group.length) : null;
        int[] votes = mode == Mode.XOR ? new int[count] : null;
        for (int slot = first.firstSlot(); slot < first.limit(); slot++) {
            if (!first.live(slot)) continue;
            ExecutionChecks.check();
            if (state.isCancelled()) return null;
            int length = first.getTraceLen(slot);
            int winner = votes == null || length == 0 ? -1 : winner(first, slot, length, group, votes);
            int from = 0;
            int firstNonEmpty = count;
            int lastNonEmpty = -1;
            for (int p = 0; p < count; p++) {
                FastIMLog.Core copy = copies[p];
                if (mode != Mode.SEQUENCE && p > 0 && state.isCancelled()) return null;
                if (mode == Mode.LOOP) {
                    loop(copy, slot, group, p, partial, open);
                    continue;
                }
                if (winner >= 0 && winner != p) {
                    copy.removeTrace(slot);
                    continue;
                }
                int to = mode == Mode.SEQUENCE && p + 1 < count
                        ? boundary(copy, slot, from, length, group, p) : length;
                copy.project(slot, from, to, group, p);
                if (mode == Mode.SEQUENCE) {
                    from = to;
                    if (partial && copy.getTraceLen(slot) != 0) {
                        firstNonEmpty = Math.min(firstNonEmpty, p);
                        lastNonEmpty = p;
                    }
                }
            }
            if (partial && mode == Mode.SEQUENCE) {
                for (int p = firstNonEmpty + 1; p < count; p++) copies[p].setStartReliable(slot, true);
                for (int p = 0; p < lastNonEmpty; p++) copies[p].setEndReliable(slot, true);
            }
        }
        return result;
    }

    private static void loop(FastIMLog.Core core, int slot, int[] group, int p, boolean partial,
            FastIMLog.OpenInstances open) {
        open.reset();
        boolean lastIn = p == 0;
        boolean anyIn = false;
        boolean removed = false;
        for (int i = 0; i < core.getTraceLen(slot); i++) {
            long event = core.getEventRaw(slot, i);
            int a = IMLogImpl.getActivityIndex(event);
            open.accept(a, FastIMLog.lifecycleTransition(event));
            removed = group[a] != p;
            if (removed) {
                if (open.empty()) lastIn = false;
            } else {
                if (!lastIn && (p == 0 || anyIn)) {
                    // Split before filtering so both fragments can remain shared slices.
                    int prefix = core.splitTrace(slot, i);
                    core.project(prefix, 0, i, group, p);
                    i = 0;
                    if (partial) {
                        core.setStartReliable(slot, true);
                        core.setEndReliable(prefix, true);
                    }
                }
                lastIn = true;
                anyIn = true;
            }
        }
        if (!anyIn && p != 0) {
            core.removeTrace(slot);
        } else {
            core.project(slot, 0, core.getTraceLen(slot), group, p);
            if (partial && removed) core.setEndReliable(slot, true);
        }
    }

    private static int winner(FastIMLog.Core core, int slot, int length, int[] group, int[] votes) {
        Arrays.fill(votes, 0);
        int count = votes.length;
        int best = 0;
        int winner = -1;
        for (int i = 0; i < length; i++) {
            int p = group[IMLogImpl.getActivityIndex(core.getEventRaw(slot, i))];
            if (p < count && ++votes[p] > best) {
                best = votes[p];
                winner = p;
            }
        }
        return winner;
    }

    private static int boundary(FastIMLog.Core core, int slot, int from, int length, int[] group, int p) {
        int cost = 0;
        int least = 0;
        int end = from;
        for (int i = from; i < length; i++) {
            int member = group[IMLogImpl.getActivityIndex(core.getEventRaw(slot, i))];
            if (member < p) continue;
            cost += member == p ? -1 : 1;
            // Keep the earliest minimum, including the empty prefix.
            if (cost < least) {
                least = cost;
                end = i + 1;
            }
        }
        return end;
    }
}
