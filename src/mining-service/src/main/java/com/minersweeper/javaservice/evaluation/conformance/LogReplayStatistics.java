package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import java.lang.ref.WeakReference;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;

/** Immutable statistics of a read-only original log, shared by candidate nets. */
public final class LogReplayStatistics {
    private static final int MAX_ENTRIES = 4;
    private static final long MAX_CACHE_BYTES = 64L * 1024L * 1024L;
    // Identity lookup avoids XLog's mutable and expensive List.hashCode().
    // Values never refer back to the log, so these weak references can expire.
    private static final List<CacheEntry> CACHE = new ArrayList<CacheEntry>();
    final int[] firstChild, nextSibling;
    final int[][] variantActivityIds;
    final int[] variantCounts, normalizedIds;
    final Map<String, Integer> normalizedLabels;
    final int maxDepth;
    final int[] nodeActivities;
    final long[] nodeCounts;
    final List<String> activities;
    final XEventClasses eventClasses;
    private Map<List<String>, Integer> variants;
    final long prefixCount;
    final long estimatedBytes;
    final int prefixNodes;

    private LogReplayStatistics(XLog log, XEventClassifier classifier) {
        eventClasses = new XEventClasses(classifier);
        Map<String, Integer> symbols = new LinkedHashMap<String, Integer>();
        Map<IntSequence, Integer> counts = new LinkedHashMap<IntSequence, Integer>();
        if (log instanceof PackedLogAccess && classifier.getClass() == XEventNameClassifier.class) {
            PackedLogAccess packed = (PackedLogAccess) log;
            int actCount = packed.activityCount();
            int[] packedToSymbol = new int[actCount];
            Arrays.fill(packedToSymbol, -1);
            int[] symFreq = new int[actCount + 1];
            int emptySymbol = -1;
            int traceCount = packed.traceCount();
            for (int t = 0; t < traceCount; t++) {
                ExecutionChecks.check();
                int len = packed.eventCount(t);
                int[] sequence = new int[len];
                for (int e = 0; e < len; e++) {
                    if ((e & 255) == 0) ExecutionChecks.check();
                    int id = packed.eventActivityId(t, e);
                    int sym;
                    if (id < 0) {
                        sym = emptySymbol;
                        if (sym < 0) {
                            sym = symbols.size();
                            symbols.put("", sym);
                            eventClasses.register("");
                            emptySymbol = sym;
                        }
                    } else {
                        sym = packedToSymbol[id];
                        if (sym < 0) {
                            String name = packed.activityName(id);
                            if (name.isEmpty() && emptySymbol >= 0) {
                                sym = emptySymbol;
                            } else {
                                sym = symbols.size();
                                symbols.put(name, sym);
                                eventClasses.register(name);
                                if (name.isEmpty()) emptySymbol = sym;
                            }
                            packedToSymbol[id] = sym;
                        }
                    }
                    symFreq[sym]++;
                    sequence[e] = sym;
                }
                IntSequence key = new IntSequence(sequence);
                Integer previous = counts.get(key);
                counts.put(key, previous == null ? 1 : previous + 1);
            }
            for (Map.Entry<String, Integer> entry : symbols.entrySet()) {
                int sym = entry.getValue().intValue();
                XEventClass ec = eventClasses.getByIdentity(entry.getKey());
                if (ec != null) ec.setSize(symFreq[sym]);
            }
        } else if (log != null) for (XTrace trace : log) {
            ExecutionChecks.check();
            int[] sequence = new int[trace.size()];
            int size = 0;
            for (XEvent event : trace) {
                ExecutionChecks.check();
                String activity = classifier.getClassIdentity(event);
                if (activity == null) continue;
                eventClasses.register(activity);
                Integer symbol = symbols.get(activity);
                if (symbol == null) { symbol = symbols.size(); symbols.put(activity, symbol); }
                sequence[size++] = symbol.intValue();
            }
            IntSequence key = new IntSequence(size == sequence.length ? sequence : Arrays.copyOf(sequence, size));
            Integer previous = counts.get(key);
            counts.put(key, previous == null ? 1 : previous + 1);
        }
        eventClasses.harmonizeIndices();
        activities = Collections.unmodifiableList(new ArrayList<String>(symbols.keySet()));
        normalizedIds = new int[activities.size()];
        Map<String, Integer> labels = new LinkedHashMap<>();
        for (int i = 0; i < activities.size(); i++) {
            ExecutionChecks.check();
            String label = normalize(activities.get(i));
            normalizedIds[i] = labels.computeIfAbsent(label, ignored -> labels.size());
        }
        normalizedLabels = Collections.unmodifiableMap(labels);
        variantActivityIds = new int[counts.size()][];
        variantCounts = new int[counts.size()];
        int variant = 0, depth = 0;
        long prefixes = 0L;
        long bytes = 128L + 160L * activities.size();
        Trie trie = new Trie();
        for (Map.Entry<IntSequence, Integer> entry : counts.entrySet()) {
            ExecutionChecks.check();
            int[] sequence = entry.getKey().ids;
            int multiplicity = entry.getValue();
            variantActivityIds[variant] = sequence;
            variantCounts[variant++] = multiplicity;
            depth = Math.max(depth, sequence.length);
            prefixes += ((long) sequence.length + 1L) * multiplicity;
            bytes += 120L + 4L * sequence.length;
            int node = 0;
            trie.count[node] += multiplicity;
            for (int symbol : sequence) {
                ExecutionChecks.check();
                node = trie.child(node, symbol);
                trie.count[node] += multiplicity;
            }
        }
        maxDepth = depth;
        firstChild = trie.first;
        nextSibling = trie.next;
        nodeActivities = trie.activity;
        nodeCounts = trie.count;
        prefixCount = prefixes;
        prefixNodes = trie.size;
        estimatedBytes = bytes + 20L * firstChild.length;
    }

    static String normalize(String label) {
        return label.endsWith("+complete") ? label.substring(0, label.length() - "+complete".length()) : label;
    }

    public XEventClasses eventClasses() { return eventClasses; }

    public static synchronized LogReplayStatistics forLog(XLog log, XEventClassifier classifier) {
        ExecutionChecks.check();
        String key = classifier.getClass().getName() + "|" + classifier.name()
            + "|" + Arrays.toString(classifier.getDefiningAttributeKeys());
        for (Iterator<CacheEntry> it = CACHE.iterator(); it.hasNext();) {
            ExecutionChecks.check();
            CacheEntry entry = it.next();
            XLog cached = entry.log.get();
            if (cached == null || cached.size() != entry.traceCount) { it.remove(); continue; }
            if (cached == log && entry.classifier.equals(key)) return entry.statistics;
        }
        LogReplayStatistics built = new LogReplayStatistics(log, classifier);
        // Only cache standard attribute-based classifiers. Custom classifiers can
        // have private state not described by their name and attribute keys.
        boolean standard = classifier.getClass().getName().startsWith("org.deckfour.xes.classification.");
        if (log != null && standard && built.estimatedBytes <= MAX_CACHE_BYTES) {
            long bytes = built.estimatedBytes;
            for (CacheEntry entry : CACHE) bytes += entry.statistics.estimatedBytes;
            while (!CACHE.isEmpty() && (CACHE.size() >= MAX_ENTRIES || bytes > MAX_CACHE_BYTES)) {
                bytes -= CACHE.remove(0).statistics.estimatedBytes;
            }
            CACHE.add(new CacheEntry(log, key, built));
        }
        return built;
    }

    public static synchronized void evict(XLog log) {
        CACHE.removeIf(entry -> entry.log.get() == null || entry.log.get() == log);
    }
    public synchronized Map<List<String>, Integer> variants() {
        if (variants == null) {
            Map<List<String>, Integer> weighted = new LinkedHashMap<>();
            for (int i = 0; i < variantCounts.length; i++) {
                ExecutionChecks.check();
                final int[] sequence = variantActivityIds[i];
                weighted.put(Collections.unmodifiableList(new AbstractList<String>() {
                    @Override public String get(int index) { return activities.get(sequence[index]); }
                    @Override public int size() { return sequence.length; }
                }), variantCounts[i]);
            }
            variants = Collections.unmodifiableMap(weighted);
        }
        return variants;
    }
    public int prefixNodeCount() { return prefixNodes; }

    // Zero denotes both the root and the end of a sibling chain. Append to
    // preserve first-seen child order for callers that override prefix replay.
    private static final class Trie {
        int size = 1;
        int[] first = new int[16], next = new int[16], activity = new int[16];
        long[] count = new long[16];

        int child(int parent, int symbol) {
            int last = 0;
            for (int node = first[parent]; node != 0; node = next[node]) {
                if (activity[node] == symbol) return node;
                last = node;
            }
            if (size == first.length) {
                int capacity = size + size / 2;
                first = Arrays.copyOf(first, capacity);
                next = Arrays.copyOf(next, capacity);
                activity = Arrays.copyOf(activity, capacity);
                count = Arrays.copyOf(count, capacity);
            }
            if (last == 0) first[parent] = size;
            else next[last] = size;
            activity[size] = symbol;
            return size++;
        }
    }

    private static final class IntSequence {
        final int[] ids;
        final int hash;
        IntSequence(int[] ids) { this.ids = ids; hash = Arrays.hashCode(ids); }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof IntSequence && Arrays.equals(ids, ((IntSequence) other).ids);
        }
    }
    private static final class CacheEntry {
        final WeakReference<XLog> log;
        final int traceCount;
        final String classifier;
        final LogReplayStatistics statistics;
        CacheEntry(XLog log, String classifier, LogReplayStatistics statistics) {
            this.log = new WeakReference<XLog>(log); traceCount = log.size();
            this.classifier = classifier; this.statistics = statistics;
        }
    }
}
