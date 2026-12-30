package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.info.impl.XLogInfoImpl;
import org.deckfour.xes.model.XAttribute;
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
    private static final long MAX_CACHE_BYTES = 64L * 1024 * 1024;
    private static final int MAX_CACHE_ENTRIES = 16;
    private static final List<CacheEntry> CACHE = new ArrayList<CacheEntry>();

    final String attrKey;
    final String[] activities;
    final int activitiesSize;
    final int logSize;
    final int[] traceVariants;
    final int[][] variantSequences;
    final int[] variantCounts;
    final long estimatedBytes;

    private IndexedActivityLog(
        String attrKey,
        String[] activities,
        int logSize,
        int[] traceVariants,
        int[][] variantSequences,
        int[] variantCounts,
        long estimatedBytes
    ) {
        this.attrKey = attrKey;
        this.activities = activities;
        this.activitiesSize = activities.length;
        this.logSize = logSize;
        this.traceVariants = traceVariants;
        this.variantSequences = variantSequences;
        this.variantCounts = variantCounts;
        this.estimatedBytes = estimatedBytes;
    }

    static IndexedActivityLog forLog(XLog log, String attrKey, String experiment) {
        if (log == null) {
            return build(log, attrKey);
        }
        String exp = experiment == null ? "" : experiment;
        synchronized (CACHE) {
            for (Iterator<CacheEntry> it = CACHE.iterator(); it.hasNext();) {
                CacheEntry entry = it.next();
                XLog cached = entry.source.get();
                if (cached == null) {
                    it.remove();
                    continue;
                }
                if (cached == log
                    && entry.indexed.logSize == log.size()
                    && attrKey.equals(entry.indexed.attrKey)
                    && Objects.equals(entry.experiment, exp)) {
                    return entry.indexed;
                }
            }
        }
        IndexedActivityLog built = build(log, attrKey);
        if (built.estimatedBytes <= MAX_CACHE_BYTES) {
            synchronized (CACHE) {
                long used = 0L;
                for (Iterator<CacheEntry> it = CACHE.iterator(); it.hasNext();) {
                    CacheEntry entry = it.next();
                    if (entry.source.get() == null) {
                        it.remove();
                    } else {
                        used += entry.indexed.estimatedBytes;
                    }
                }
                while (!CACHE.isEmpty() && (used + built.estimatedBytes > MAX_CACHE_BYTES || CACHE.size() >= MAX_CACHE_ENTRIES)) {
                    used -= CACHE.remove(0).indexed.estimatedBytes;
                }
                CACHE.add(new CacheEntry(log, exp, built));
            }
        }
        return built;
    }

    static void evictExperiment(String experiment) {
        String exp = experiment == null ? "" : experiment;
        synchronized (CACHE) {
            CACHE.removeIf(entry -> entry.source.get() == null || Objects.equals(entry.experiment, exp));
        }
    }

    static IndexedActivityLog build(XLog log, String attrKey) {
        if ("concept:name".equals(attrKey) && log instanceof PackedLogAccess) {
            IndexedActivityLog fast = buildPacked((PackedLogAccess) log, attrKey);
            if (fast != null) return fast;
        }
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
        long estimatedBytes = 128L + 4L * traceCount + 4L * numVariants + 64L * activities.length;
        for (int i = 0; i < numVariants; i++) {
            variantCounts[i] = counts.get(i).intValue();
            estimatedBytes += 24L + 4L * variantSequences[i].length;
        }
        return new IndexedActivityLog(attrKey, activities, traceCount, traceVariants, variantSequences, variantCounts, estimatedBytes);
    }

    private static IndexedActivityLog buildPacked(PackedLogAccess packed, String attrKey) {
        int traceCount = packed.traceCount();
        int actCount = packed.activityCount();
        int[] freq = new int[actCount];
        for (int t = 0; t < traceCount; t++) {
            ExecutionChecks.check();
            int len = packed.eventCount(t);
            if (len == 0) throw new ArrayIndexOutOfBoundsException(0);
            for (int e = 0; e < len; e++) {
                if ((e & 255) == 0) ExecutionChecks.check();
                int id = packed.eventActivityId(t, e);
                if (id < 0) return null; // Fall back to exact OpenXES handling for missing concept:name.
                freq[id]++;
            }
        }
        XEventClasses nameClasses = new XEventClasses(XLogInfoImpl.NAME_CLASSIFIER);
        for (int id = 0; id < actCount; id++) {
            if (freq[id] > 0) {
                String name = packed.activityName(id);
                nameClasses.register(name);
                nameClasses.getByIdentity(name).setSize(freq[id]);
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
        int[] packedToAct = new int[actCount];
        for (int id = 0; id < actCount; id++) {
            Integer idx = activityIndex.get(packed.activityName(id));
            packedToAct[id] = idx == null ? -1 : idx.intValue();
        }
        int[] traceVariants = new int[traceCount];
        Map<IntSequence, Integer> variantMap = new HashMap<IntSequence, Integer>();
        List<int[]> sequences = new ArrayList<int[]>();
        List<Integer> counts = new ArrayList<Integer>();
        for (int t = 0; t < traceCount; t++) {
            ExecutionChecks.check();
            int len = packed.eventCount(t);
            int[] seq = new int[len];
            for (int e = 0; e < len; e++) {
                if ((e & 255) == 0) ExecutionChecks.check();
                seq[e] = packedToAct[packed.eventActivityId(t, e)];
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
        long estimatedBytes = 128L + 4L * traceCount + 4L * numVariants + 64L * activities.length;
        for (int i = 0; i < numVariants; i++) {
            variantCounts[i] = counts.get(i).intValue();
            estimatedBytes += 24L + 4L * variantSequences[i].length;
        }
        return new IndexedActivityLog(attrKey, activities, traceCount, traceVariants, variantSequences, variantCounts, estimatedBytes);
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

    private static final class CacheEntry {
        final WeakReference<XLog> source;
        final String experiment;
        final IndexedActivityLog indexed;

        CacheEntry(XLog source, String experiment, IndexedActivityLog indexed) {
            this.source = new WeakReference<XLog>(source);
            this.experiment = experiment;
            this.indexed = indexed;
        }
    }
}
