package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.info.impl.XLogInfoImpl;
import org.deckfour.xes.model.XAttribute;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;

/**
 * Compact integer-indexed view of an XLog's activity sequences grouped by variant.
 *
 * Preserves the exact activity ordering produced by XLogInfoFactory.createLogInfo(...).getNameClasses()
 * copied into a HashSet and converted via toArray, so integer pattern keys (chCount) and tie-breaking
 * match LogFiltering's FilterBasedOnRelationMatrixK and RepairBasedOnWindows identically.
 */
final class IndexedActivityLog {
    final String attrKey;
    final String[] activities;
    final int activitiesSize;
    final int logSize;
    final int[] traceVariants;
    final int[][] variantSequences;
    final int[] variantCounts;

    private IndexedActivityLog(
        String attrKey,
        String[] activities,
        int logSize,
        int[] traceVariants,
        int[][] variantSequences,
        int[] variantCounts
    ) {
        this.attrKey = attrKey;
        this.activities = activities;
        this.activitiesSize = activities.length;
        this.logSize = logSize;
        this.traceVariants = traceVariants;
        this.variantSequences = variantSequences;
        this.variantCounts = variantCounts;
    }

    static IndexedActivityLog build(XLog log, String attrKey) {
        // Build XEventClasses using the exact same NAME_CLASSIFIER and HashMap insertion order as XLogInfoImpl.
        XEventClasses nameClasses = new XEventClasses(XLogInfoImpl.NAME_CLASSIFIER);
        int traceCount = log.size();
        for (int t = 0; t < traceCount; t++) {
            ExecutionChecks.check();
            XTrace trace = log.get(t);
            for (int e = 0, n = trace.size(); e < n; e++) {
                ExecutionChecks.check();
                nameClasses.register(trace.get(e));
            }
        }
        nameClasses.harmonizeIndices();

        Set<String> activitySet = new HashSet<String>();
        for (XEventClass clazz : nameClasses.getClasses()) {
            activitySet.add(clazz.toString());
        }
        String[] activities = activitySet.toArray(new String[activitySet.size()]);
        Map<String, Integer> activityIndex = new HashMap<String, Integer>(activities.length * 2 + 1);
        for (int i = 0; i < activities.length; i++) {
            activityIndex.put(activities[i], Integer.valueOf(i));
        }

        int[] traceVariants = new int[traceCount];
        Map<IntSequence, Integer> variantMap = new HashMap<IntSequence, Integer>();
        List<int[]> sequences = new ArrayList<int[]>();
        List<Integer> counts = new ArrayList<Integer>();

        for (int t = 0; t < traceCount; t++) {
            ExecutionChecks.check();
            XTrace trace = log.get(t);
            int len = trace.size();
            int[] seq = new int[len];
            for (int e = 0; e < len; e++) {
                ExecutionChecks.check();
                XAttribute attr = trace.get(e).getAttributes().get(attrKey);
                String name = attr.toString();
                Integer idx = activityIndex.get(name);
                seq[e] = idx == null ? -1 : idx.intValue();
            }
            if (len == 0) {
                // Match original Event1[0] access on empty traces.
                throw new ArrayIndexOutOfBoundsException(0);
            }
            IntSequence key = new IntSequence(seq);
            Integer vid = variantMap.get(key);
            if (vid == null) {
                vid = Integer.valueOf(sequences.size());
                variantMap.put(key, vid);
                sequences.add(seq);
                counts.add(Integer.valueOf(1));
            } else {
                int index = vid.intValue();
                counts.set(index, Integer.valueOf(counts.get(index).intValue() + 1));
            }
            traceVariants[t] = vid.intValue();
        }

        int numVariants = sequences.size();
        int[][] variantSequences = sequences.toArray(new int[numVariants][]);
        int[] variantCounts = new int[numVariants];
        for (int i = 0; i < numVariants; i++) {
            variantCounts[i] = counts.get(i).intValue();
        }
        return new IndexedActivityLog(attrKey, activities, traceCount, traceVariants, variantSequences, variantCounts);
    }

    static double[] powers(int base, int maxLen) {
        double[] pow = new double[maxLen + 1];
        for (int j = 0; j <= maxLen; j++) {
            pow[j] = Math.pow(base, j);
        }
        return pow;
    }

    static int chCount(int[] seq, int start, int len, double[] powA) {
        int ch = 0;
        for (int j = len - 1; j >= 0; j--) {
            ch = (int) (ch + (seq[start + j] + 1) * powA[j]);
        }
        return ch;
    }

    private static final class IntSequence {
        final int[] values;
        final int hash;

        IntSequence(int[] values) {
            this.values = values;
            this.hash = Arrays.hashCode(values);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IntSequence && Arrays.equals(values, ((IntSequence) other).values);
        }
    }
}
