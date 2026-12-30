package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;

/** First-seen variants, plus original positions for seeded replay. */
final class VariantLogView {
    final XEventClasses eventClasses;
    final int[][] variantSequences;
    final int[] variantCounts;
    final int[] traceVariants;
    final int totalEvents;

    static VariantLogView build(XLog log, XEventClassifier classifier) {
        return new VariantLogView(log, classifier);
    }

    private VariantLogView(XLog log, XEventClassifier classifier) {
        eventClasses = new XEventClasses(classifier);
        traceVariants = new int[log.size()];
        int[] counts = new int[log.size()];
        Map<IntSeq, Integer> variants = new HashMap<>();
        ArrayList<int[]> sequences = new ArrayList<>();
        int events = 0;
        int t = 0;
        if (log instanceof PackedLogAccess && classifier.getClass() == XEventNameClassifier.class) {
            PackedLogAccess packed = (PackedLogAccess) log;
            int actCount = packed.activityCount();
            int[] packedToClass = new int[actCount];
            Arrays.fill(packedToClass, -1);
            int[] freq = new int[actCount];
            int traceCount = packed.traceCount();
            for (int ti = 0; ti < traceCount; ti++) {
                ExecutionChecks.check();
                int len = packed.eventCount(ti);
                int[] seq = new int[len];
                events += len;
                for (int e = 0; e < len; e++) {
                    if ((e & 255) == 0) ExecutionChecks.check();
                    int pid = packed.eventActivityId(ti, e);
                    if (pid >= 0) {
                        int idx = packedToClass[pid];
                        if (idx < 0) {
                            String name = packed.activityName(pid);
                            eventClasses.register(name);
                            idx = eventClasses.getByIdentity(name).getIndex();
                            packedToClass[pid] = idx;
                        }
                        freq[pid]++;
                        seq[e] = idx;
                    } else {
                        String id = classifier.getClassIdentity(log.get(ti).get(e));
                        XEventClass activity = eventClasses.getByIdentity(id);
                        if (activity == null) {
                            eventClasses.register(id);
                            activity = eventClasses.getByIdentity(id);
                        } else {
                            activity.incrementSize();
                        }
                        seq[e] = activity.getIndex();
                    }
                }
                IntSeq key = new IntSeq(seq);
                Integer index = variants.get(key);
                if (index == null) {
                    index = sequences.size();
                    sequences.add(seq);
                    variants.put(key, index);
                }
                counts[index]++;
                traceVariants[t++] = index;
            }
            for (int pid = 0; pid < actCount; pid++) {
                if (freq[pid] > 0) {
                    eventClasses.getByIdentity(packed.activityName(pid)).setSize(freq[pid]);
                }
            }
        } else for (XTrace trace : log) {
            ExecutionChecks.check();
            int[] seq = new int[trace.size()];
            events += seq.length;
            for (int e = 0; e < seq.length; e++) {
                if ((e & 255) == 0) ExecutionChecks.check();
                String id = classifier.getClassIdentity(trace.get(e));
                XEventClass activity = eventClasses.getByIdentity(id);
                if (activity == null) {
                    eventClasses.register(id);
                    activity = eventClasses.getByIdentity(id);
                } else {
                    activity.incrementSize();
                }
                seq[e] = activity.getIndex();
            }
            IntSeq key = new IntSeq(seq);
            Integer index = variants.get(key);
            if (index == null) {
                index = sequences.size();
                sequences.add(seq);
                variants.put(key, index);
            }
            counts[index]++;
            traceVariants[t++] = index;
        }
        totalEvents = events;
        variantCounts = Arrays.copyOf(counts, sequences.size());
        variantSequences = sequences.toArray(new int[sequences.size()][]);
        String[] ids = new String[eventClasses.size()];
        for (XEventClass activity : eventClasses.getClasses()) ids[activity.getIndex()] = activity.getId();
        eventClasses.harmonizeIndices();
        int[] remap = new int[ids.length];
        for (int i = 0; i < ids.length; i++) remap[i] = eventClasses.getByIdentity(ids[i]).getIndex();
        // The grouping map is no longer queried, so remap its keys in place.
        for (int[] seq : variantSequences) {
            for (int i = 0; i < seq.length; i++) seq[i] = remap[seq[i]];
        }
    }

    private static final class IntSeq {
        final int[] values;
        final int hash;
        IntSeq(int[] values) {
            this.values = values;
            this.hash = Arrays.hashCode(values);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof IntSeq && Arrays.equals(values, ((IntSeq) other).values);
        }
    }
}
