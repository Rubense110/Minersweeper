package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.Arrays;
import java.util.Random;
import org.processmining.models.heuristics.HeuristicsNet;
import org.processmining.models.heuristics.impl.HNSet;
import org.processmining.models.heuristics.impl.HNSubSet;

/** Single-individual ProM replay for a one-to-one mapping of at most 64 activities. */
final class FastImprovedContinuousSemantics {
    private final Random random = new Random(Long.MAX_VALUE);
    private final HeuristicsNet net;
    private final long[][] inputs;
    private final long[] predecessors;
    private final int[][][] places;
    private final int[] offsets;
    private final int[] tokens;
    private final long[][] frames;
    private final long[] copy;
    private final HNSubSet[] singleton;
    private long best;
    private int bestMissing;
    private int balance;
    private boolean start, end, drew;

    FastImprovedContinuousSemantics(HeuristicsNet net, int n) {
        this.net = net;
        singleton = new HNSubSet[n];
        inputs = new long[n][];
        predecessors = new long[n];
        places = new int[n][n][];
        offsets = new int[n + 1];
        int width = 0;
        for (int a = 0; a < n; a++) {
            singleton[a] = new HNSubSet();
            singleton[a].add(a);
            HNSet in = net.getInputSet(a);
            inputs[a] = new long[in.size()];
            width = Math.max(width, in.size());
            for (int i = 0; i < in.size(); i++) {
                HNSubSet group = in.get(i);
                for (int j = 0; j < group.size(); j++) inputs[a][i] |= 1L << group.get(j);
                predecessors[a] |= inputs[a][i];
            }
            HNSet out = net.getOutputSet(a);
            offsets[a + 1] = offsets[a] + out.size();
            for (int b = 0; b < n; b++) {
                int count = 0;
                for (int i = 0; i < out.size(); i++) if (out.get(i).contains(b)) count++;
                if (count == 0) continue;
                int[] related = places[b][a] = new int[count];
                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).contains(b)) related[--count] = offsets[a] + i;
                }
            }
        }
        tokens = new int[offsets[n]];
        copy = new long[width];
        frames = new long[Math.min(n, width) + 1][width];
    }

    void calculate(VariantLogView log) {
        net.resetActivitiesActualFiring();
        net.resetArcUsage();
        double parsed = 0, missing = 0, extra = 0, missingCases = 0, extraCases = 0;
        boolean[] done = new boolean[log.variantCounts.length];
        for (int v : log.traceVariants) {
            ExecutionChecks.check();
            if (done[v]) continue;
            Arrays.fill(tokens, 0);
            start = true;
            end = drew = false;
            balance = 1;
            int lost = 0, success = 0;
            int[] trace = log.variantSequences[v];
            for (int a : trace) {
                int needed = fire(a);
                lost += needed;
                if (needed == 0) success++;
            }
            // Even a singleton input consumes nextInt(1). Only a trace with no
            // draws can be collapsed, and such a trace used no incoming arcs.
            int weight = drew ? 1 : log.variantCounts[v];
            done[v] = !drew;
            for (int a : trace) net.increaseElementActualFiring(a, weight);
            parsed += (double) success * weight;
            if (lost > 0) {
                missingCases += weight;
                missing += (double) lost * weight;
            }
            int left = balance - (end ? 1 : 0);
            if (left > 0) {
                extraCases += weight;
                extra += (double) left * weight;
            }
        }
        double cases = log.traceVariants.length;
        net.setFitness((parsed - (missing / (cases - missingCases + 1)
            + extra / (cases - extraCases + 1))) / log.totalEvents);
    }

    private int fire(int a) {
        int missing = 0;
        if (inputs[a].length == 0) {
            if (start) balance--;
            else missing++;
            start = false;
        } else {
            long available = 0;
            for (long p = predecessors[a]; p != 0; p &= p - 1) {
                int[] related = places[a][Long.numberOfTrailingZeros(p)];
                if (related == null) continue;
                boolean marked = true;
                for (int place : related) if (tokens[place] == 0) marked = false;
                if (marked) available |= Long.lowestOneBit(p);
            }
            int size = 0;
            for (long group : inputs[a]) {
                long live = group & available;
                if (live == 0) missing++;
                else size = insert(frames[0], size, live);
            }
            if (size > 0) {
                drew = true;
                best = 0;
                bestMissing = 0;
                search(0, size, 0, 0, 0);
                missing += bestMissing;
                for (long p = best; p != 0; p &= p - 1) {
                    int from = Long.numberOfTrailingZeros(p);
                    for (int place : places[a][from]) {
                        tokens[place]--;
                        balance--;
                    }
                    net.increaseArcUsage(a, singleton[from], 1);
                }
            }
        }
        int outputs = offsets[a + 1] - offsets[a];
        if (outputs == 0) end = true;
        balance += Math.max(1, outputs);
        for (int i = offsets[a]; i < offsets[a + 1]; i++) tokens[i]++;
        return missing;
    }

    // MarkingHeuristicsNet.findBestCombination mutates each sibling's subset
    // after recursion. Pruned siblings still draw, in ascending member order.
    private void search(int depth, int size, long chosen, long treated, int missing) {
        long[] groups = frames[depth];
        for (int i = 0; i < size; i++) {
            while (groups[i] != 0) {
                long candidates = groups[i];
                int rank = random.nextInt(Long.bitCount(candidates));
                while (rank-- > 0) candidates &= candidates - 1;
                long task = Long.lowestOneBit(candidates);
                if (best == 0 || bestMissing > missing) {
                    long[] child = frames[depth + 1];
                    int marked = 0;
                    long excluded = treated;
                    for (int j = 0; j < size; j++) {
                        if ((groups[j] & task) != 0) {
                            marked = insert(child, marked, groups[j]);
                            excluded |= groups[j];
                        }
                    }
                    // HNSet.removeAll uses binary search even after earlier
                    // siblings have shrunk in place and disturbed the ordering.
                    System.arraycopy(groups, 0, copy, 0, size);
                    int left = size;
                    for (int j = 0; j < marked; j++) left = remove(copy, left, child[j]);
                    if (left == 0) {
                        best = chosen | task;
                        bestMissing = missing;
                    } else {
                        int count = 0, lost = missing;
                        for (int j = 0; j < left; j++) {
                            long live = copy[j] & ~excluded;
                            if (live == 0) lost++;
                            else count = insert(child, count, live);
                        }
                        if (count != 0) search(depth + 1, count, chosen | task, treated, lost);
                    }
                }
                treated |= task;
                groups[i] ^= task;
            }
        }
    }

    private static int compare(long a, long b) {
        int delta = Long.bitCount(a) - Long.bitCount(b);
        if (delta != 0 || a == b) return delta;
        return (a & Long.lowestOneBit(a ^ b)) != 0 ? -1 : 1;
    }

    private static int insert(long[] groups, int size, long group) {
        int i = size;
        while (i > 0 && compare(groups[i - 1], group) > 0) i--;
        if (i > 0 && groups[i - 1] == group) return size;
        System.arraycopy(groups, i, groups, i + 1, size - i);
        groups[i] = group;
        return size + 1;
    }

    private static int remove(long[] groups, int size, long group) {
        int lo = 0, hi = size - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = compare(groups[mid], group);
            if (cmp < 0) lo = mid + 1;
            else if (cmp > 0) hi = mid - 1;
            else {
                System.arraycopy(groups, mid + 1, groups, mid, size - mid - 1);
                return size - 1;
            }
        }
        return size;
    }
}
