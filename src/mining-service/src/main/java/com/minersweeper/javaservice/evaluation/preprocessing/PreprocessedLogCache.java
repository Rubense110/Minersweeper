package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedDerivedLogView;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.io.PackedLogSubsetView;
import java.io.*;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.deckfour.xes.classification.XEventAttributeClassifier;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.*;

/** Bounded snapshots for immutable source logs. Deep copies isolate mutating callers; shallow views avoid cloning immutable events for read-only discovery. */
final class PreprocessedLogCache {
    interface Loader { XLog load() throws Exception; }
    private final long maxBytes;
    private final List<Entry> entries = new ArrayList<Entry>();
    private final List<TraceIndexEntry> traceIndexes = new ArrayList<TraceIndexEntry>();
    private long usedBytes;

    PreprocessedLogCache(long maxBytes) { this.maxBytes = Math.max(0L, maxBytes); }

    PreprocessingPipeline.Access get(XLog source, String experiment, String parameters, Loader loader) throws Exception {
        return get(source, experiment, parameters, loader, true);
    }

    PreprocessingPipeline.Access get(XLog source, String experiment, String parameters, Loader loader, boolean deepCopy) throws Exception {
        if (maxBytes == 0L) return uncached(loader.load(), "disabled", deepCopy);
        for (;;) {
            ExecutionChecks.check();
            Entry entry = null;
            boolean owner = false;
            synchronized (entries) {
                purge();
                for (Entry candidate : entries) {
                    if (candidate.source.get() == source && candidate.traceCount == source.size()
                            && Objects.equals(candidate.experiment, experiment) && candidate.parameters.equals(parameters)) {
                        entry = candidate; break;
                    }
                }
                if (entry != null) { entries.remove(entry); entries.add(entry); }
                else {
                    // A bounded number of pending entries also prevents unbounded metadata growth.
                    trim(0L, 31);
                    if (entries.size() < 32) {
                        entry = new Entry(source, experiment, parameters);
                        entries.add(entry);
                        owner = true;
                    }
                }
            }
            if (entry == null) return uncached(loader.load(), "bypass_capacity", deepCopy);
            if (owner) {
                try {
                    XLog output = loader.load();
                    Snapshot snapshot = Snapshot.create(source, output, maxBytes, this, experiment);
                    long bytes = snapshot.bytes;
                    if (bytes > maxBytes) {
                        // Never share the owner's mutable output with waiters when bypassing storage.
                        synchronized (entries) { entries.remove(entry); }
                        entry.future.complete(null);
                        return uncached(output, "bypass_size", deepCopy);
                    }
                    synchronized (entries) {
                        trim(bytes, 31);
                        if (entries.contains(entry)) { entry.bytes = bytes; usedBytes += bytes; }
                        entry.future.complete(snapshot);
                    }
                    return new PreprocessingPipeline.Access(deepCopy ? snapshot.copy(source) : snapshot.shallowCopy(source), "miss");
                } catch (Throwable failure) {
                    synchronized (entries) { remove(entry); }
                    entry.future.completeExceptionally(failure);
                    if (failure instanceof Error) throw (Error) failure;
                    throw (Exception) failure;
                }
            }
            try {
                Snapshot snapshot;
                for (;;) {
                    ExecutionChecks.check();
                    try { snapshot = entry.future.get(100L, TimeUnit.MILLISECONDS); break; }
                    catch (TimeoutException pending) { /* Check cancellation while another request computes. */ }
                }
                if (snapshot == null) return uncached(loader.load(), "bypass_size", deepCopy);
                return new PreprocessingPipeline.Access(deepCopy ? snapshot.copy(source) : snapshot.shallowCopy(source), "hit");
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                // The producer's cancellation belongs to that request. A live waiter may retry.
                if (cause instanceof CancellationException || cause instanceof InterruptedException
                        || cause instanceof ExecutionChecks.DeadlineExceeded) continue;
                if (cause instanceof Error) throw (Error) cause;
                throw (Exception) cause;
            } catch (CancellationException producerCancelled) {
                ExecutionChecks.check();
                continue;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }
    }

    private static PreprocessingPipeline.Access uncached(XLog output, String status, boolean deepCopy) {
        return new PreprocessingPipeline.Access(deepCopy ? copy(output) : output, status);
    }

    void evictExperiment(String experiment) {
        synchronized (entries) {
            for (Iterator<Entry> it = entries.iterator(); it.hasNext();) {
                Entry entry = it.next();
                if (Objects.equals(entry.experiment, experiment)) { usedBytes -= entry.bytes; it.remove(); }
            }
        }
        synchronized (traceIndexes) {
            traceIndexes.removeIf(entry -> entry.source.get() == null || Objects.equals(entry.experiment, experiment));
        }
    }

    long retainedBytes() { synchronized (entries) { purge(); return usedBytes; } }
    int size() { synchronized (entries) { purge(); return entries.size(); } }

    private IdentityHashMap<XTrace, Integer> tracePositions(XLog source, String experiment) {
        synchronized (traceIndexes) {
            for (Iterator<TraceIndexEntry> it = traceIndexes.iterator(); it.hasNext();) {
                TraceIndexEntry entry = it.next();
                XLog cached = entry.source.get();
                IdentityHashMap<XTrace, Integer> positions = entry.positions.get();
                if (cached == null || positions == null) { it.remove(); continue; }
                if (cached == source && entry.traceCount == source.size() && Objects.equals(entry.experiment, experiment)) {
                    return positions;
                }
            }
        }
        int n = source.size();
        IdentityHashMap<XTrace, Integer> positions = new IdentityHashMap<XTrace, Integer>(n + (n >>> 2) + 16);
        for (int i = 0; i < n; i++) {
            if ((i & 255) == 0) ExecutionChecks.check();
            positions.put(source.get(i), Integer.valueOf(i));
        }
        synchronized (traceIndexes) {
            traceIndexes.clear();
            traceIndexes.add(new TraceIndexEntry(source, experiment, positions));
        }
        return positions;
    }

    private void purge() {
        synchronized (traceIndexes) {
            traceIndexes.removeIf(entry -> entry.source.get() == null || entry.positions.get() == null);
        }
        for (Iterator<Entry> it = entries.iterator(); it.hasNext();) {
            Entry entry = it.next();
            if (entry.source.get() == null) { usedBytes -= entry.bytes; it.remove(); }
        }
    }
    private void remove(Entry entry) { if (entries.remove(entry)) usedBytes -= entry.bytes; }
    private void trim(long additionalBytes, int maxEntries) {
        for (Iterator<Entry> it = entries.iterator(); it.hasNext()
                && (usedBytes + additionalBytes > maxBytes || entries.size() > maxEntries);) {
            Entry entry = it.next();
            if (entry.future.isDone()) { usedBytes -= entry.bytes; it.remove(); }
        }
    }

    static XLog copy(XLog source) {
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog output = copyMetadata(source, factory);
        for (XTrace trace : source) output.add(copyTrace(trace, factory));
        return output;
    }

    private static XTrace copyTrace(XTrace trace, XFactory factory) {
        ExecutionChecks.check();
        XTrace copied = factory.createTrace((XAttributeMap) trace.getAttributes().clone());
        for (int i = 0, n = trace.size(); i < n; i++) {
            if ((i & 255) == 0) ExecutionChecks.check();
            copied.add((XEvent) trace.get(i).clone());
        }
        return copied;
    }

    static XLog copyMetadata(XLog source, XFactory factory) {
        XLog output = factory.createLog((XAttributeMap) source.getAttributes().clone());
        output.getExtensions().addAll(source.getExtensions());
        for (XEventClassifier classifier : source.getClassifiers()) output.getClassifiers().add(copyClassifier(classifier));
        for (XAttribute attribute : source.getGlobalTraceAttributes()) output.getGlobalTraceAttributes().add((XAttribute) attribute.clone());
        for (XAttribute attribute : source.getGlobalEventAttributes()) output.getGlobalEventAttributes().add((XAttribute) attribute.clone());
        return output;
    }

    static XEventClassifier copyClassifier(XEventClassifier classifier) {
        // Classifiers have mutable names and key arrays. Fast-path standard concrete types.
        Class<?> type = classifier.getClass();
        if (type == XEventNameClassifier.class) {
            XEventNameClassifier copy = new XEventNameClassifier();
            if (!Objects.equals(copy.name(), classifier.name())) copy.setName(classifier.name());
            return copy;
        }
        if (type == XEventAttributeClassifier.class) {
            String[] keys = classifier.getDefiningAttributeKeys();
            return new XEventAttributeClassifier(classifier.name(), keys == null ? new String[0] : keys.clone());
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream writer = new ObjectOutputStream(bytes)) { writer.writeObject(classifier); }
            try (ObjectInputStream reader = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                return (XEventClassifier) reader.readObject();
            }
        } catch (IOException | ClassNotFoundException failure) {
            throw new IllegalArgumentException("cannot copy log classifier: " + classifier.getClass().getName(), failure);
        }
    }

    private static final class Snapshot {
        final XLog log;
        final int[] sourceTraces;
        final XTrace[] customTraces;
        final long bytes;
        final Deque<PackedDerivedLogView.Selection> selections;

        Snapshot(XLog log, int[] sourceTraces, XTrace[] customTraces, long bytes) {
            this(log, sourceTraces, customTraces, bytes, null);
        }

        Snapshot(XLog log, int[] sourceTraces, XTrace[] customTraces, long bytes,
                 Deque<PackedDerivedLogView.Selection> selections) {
            this.selections = selections;
            this.log = log;
            this.sourceTraces = sourceTraces;
            this.customTraces = customTraces;
            this.bytes = bytes;
        }

        static Snapshot create(XLog source, XLog output, long limit, PreprocessedLogCache owner, String experiment) {
            if (output instanceof PackedDerivedLogView || (output instanceof PackedLogSubsetView
                    && ((PackedLogSubsetView) output).baseLog() != source)) {
                Deque<PackedDerivedLogView.Selection> chain = new ArrayDeque<>();
                XLog current = output;
                long bytes = metadataBytes(output, limit);
                while (current != source) {
                    ExecutionChecks.check();
                    if (current instanceof PackedDerivedLogView) {
                        PackedDerivedLogView view = (PackedDerivedLogView) current;
                        chain.addFirst(view.selection());
                        bytes += view.estimatedBytes();
                        current = view.baseLog();
                    } else if (current instanceof PackedLogSubsetView) {
                        PackedLogSubsetView subset = (PackedLogSubsetView) current;
                        chain.addFirst(new PackedDerivedLogView.Selection(subset.copyTraceIndices(),
                            new int[subset.size()][], null, null, null));
                        bytes += chain.getFirst().estimatedBytes();
                        current = subset.baseLog();
                    } else break;
                }
                if (current == source && !chain.isEmpty()) {
                    XLog metadata = copyMetadata(output, XFactoryRegistry.instance().currentDefault());
                    return new Snapshot(metadata, null, null, bytes, chain);
                }
            }
            // Whole original traces are represented by indices. Modified traces are retained in customTraces
            // so partially modified logs (RepairLogFilter, ProjectionFilter) do not pin unmodified events.
            int srcSize = source.size();
            int outSize = output.size();
            int[] selected = new int[outSize];
            List<XTrace> customList = null;
            long customBytes = 0L;
            IdentityHashMap<XTrace, Integer> positions = null;
            int srcCursor = 0;

            XFactory factory = XFactoryRegistry.instance().currentDefault();
            long metaBytes = metadataBytes(output, limit);
            long baseBytes = metaBytes + 64L + 4L * outSize;

            if (output instanceof PackedLogSubsetView && ((PackedLogSubsetView) output).baseLog() == source) {
                ExecutionChecks.check();
                if (baseBytes > limit) {
                    return new Snapshot(output, null, null, baseBytes);
                }
                XLog metadata = copyMetadata(output, factory);
                return new Snapshot(metadata, ((PackedLogSubsetView) output).copyTraceIndices(), null, baseBytes);
            }

            for (int i = 0; i < outSize; i++) {
                if ((i & 255) == 0) ExecutionChecks.check();
                XTrace trace = output.get(i);
                int matched = -1;
                if (i < srcSize && source.get(i) == trace) {
                    matched = i;
                    srcCursor = i + 1;
                } else if (srcCursor < srcSize && source.get(srcCursor) == trace) {
                    matched = srcCursor++;
                } else {
                    if (positions == null) positions = owner.tracePositions(source, experiment);
                    Integer position = positions.get(trace);
                    if (position != null) {
                        matched = position.intValue();
                        srcCursor = matched + 1;
                    }
                }
                if (matched >= 0) {
                    selected[i] = matched;
                } else {
                    if (customList == null) customList = new ArrayList<XTrace>();
                    customList.add(trace);
                    selected[i] = -customList.size();
                    long overhead = baseBytes + 16L * customList.size();
                    customBytes += estimateTraceBytes(trace, limit - overhead - customBytes);
                    if (overhead + customBytes > limit) {
                        return new Snapshot(output, null, null, overhead + customBytes);
                    }
                }
            }

            if (customList == null) {
                XLog metadata = copyMetadata(output, factory);
                return new Snapshot(metadata, selected, null, baseBytes);
            }
            if (customList.size() == outSize) {
                // Every trace is custom (e.g., full deep clone); keep exact payload accounting without index overhead.
                return new Snapshot(output, null, null, metaBytes + customBytes);
            }
            XLog metadata = copyMetadata(output, factory);
            XTrace[] customArr = customList.toArray(new XTrace[customList.size()]);
            long totalBytes = baseBytes + 16L * customArr.length + customBytes;
            return new Snapshot(metadata, selected, customArr, totalBytes);
        }

        XLog copy(XLog source) {
            XFactory factory = XFactoryRegistry.instance().currentDefault();
            if (selections != null) return PreprocessedLogCache.copy(shallowCopy(source));
            if (sourceTraces == null) return PreprocessedLogCache.copy(log);
            XLog output = copyMetadata(log, factory);
            for (int position : sourceTraces) {
                XTrace trace = position >= 0 ? source.get(position) : customTraces[-(position + 1)];
                output.add(copyTrace(trace, factory));
            }
            return output;
        }

        XLog shallowCopy(XLog source) {
            XFactory factory = XFactoryRegistry.instance().currentDefault();
            XLog output = copyMetadata(log, factory);
            if (selections != null) {
                XLog result = source;
                for (PackedDerivedLogView.Selection selection : selections) {
                    result = new PackedDerivedLogView(result, selection, output);
                }
                return result;
            }
            if (sourceTraces == null) {
                output.addAll(log);
                return output;
            }
            if (customTraces == null && source instanceof PackedLogAccess) {
                return new PackedLogSubsetView(source, sourceTraces, output);
            }
            for (int i = 0, n = sourceTraces.length; i < n; i++) {
                if ((i & 4095) == 0) ExecutionChecks.check();
                int position = sourceTraces[i];
                output.add(position >= 0 ? source.get(position) : customTraces[-(position + 1)]);
            }
            return output;
        }
    }

    /** Conservative payload estimate, not an RSS cap; stop as soon as the entry is too large. */
    static long estimateBytes(XLog log, long limit) {
        long bytes = metadataBytes(log, limit);
        if (log instanceof PackedDerivedLogView) return bytes + ((PackedDerivedLogView) log).estimatedBytes();
        if (bytes > limit) return bytes;
        for (XTrace trace : log) {
            ExecutionChecks.check();
            bytes += estimateTraceBytes(trace, limit - bytes);
            if (bytes > limit) return bytes;
        }
        return bytes;
    }

    private static long metadataBytes(XLog log, long limit) {
        long bytes = 256L + attributesBytes(log.getAttributes().values(), limit);
        bytes += attributesBytes(log.getGlobalTraceAttributes(), limit);
        bytes += attributesBytes(log.getGlobalEventAttributes(), limit);
        bytes += 16L * log.getExtensions().size();
        for (XEventClassifier classifier : log.getClassifiers()) {
            bytes += 224L + 4L * classifier.name().length();
            for (String key : classifier.getDefiningAttributeKeys()) bytes += 64L + 4L * key.length();
        }
        return bytes;
    }

    private static long estimateTraceBytes(XTrace trace, long remainingLimit) {
        long bytes = 192L + 16L * trace.size() + attributesBytes(trace.getAttributes().values(), remainingLimit);
        if (bytes > remainingLimit) return bytes;
        for (int i = 0, n = trace.size(); i < n; i++) {
            if ((i & 255) == 0) ExecutionChecks.check();
            XEvent event = trace.get(i);
            bytes += 192L + attributesBytes(event.getAttributes().values(), remainingLimit - bytes);
            if (bytes > remainingLimit) return bytes;
        }
        return bytes;
    }

    private static long attributesBytes(Iterable<XAttribute> attributes, long limit) {
        long bytes = 64L;
        Deque<Iterator<XAttribute>> pending = null;
        for (XAttribute attribute : attributes) {
            bytes += 224L + 4L * attribute.getKey().length();
            if (attribute instanceof XAttributeLiteral) bytes += 4L * ((XAttributeLiteral) attribute).getValue().length();
            if (bytes > limit) return bytes;
            if (attribute.hasAttributes()) {
                if (pending == null) pending = new ArrayDeque<Iterator<XAttribute>>();
                pending.push(attribute.getAttributes().values().iterator());
            }
            if (attribute instanceof XAttributeCollection) {
                if (pending == null) pending = new ArrayDeque<Iterator<XAttribute>>();
                pending.push(((XAttributeCollection) attribute).getCollection().iterator());
            }
        }
        if (pending != null) {
            while (!pending.isEmpty()) {
                ExecutionChecks.check();
                Iterator<XAttribute> current = pending.peek();
                if (!current.hasNext()) { pending.pop(); continue; }
                XAttribute attribute = current.next();
                bytes += 224L + 4L * attribute.getKey().length();
                if (attribute instanceof XAttributeLiteral) bytes += 4L * ((XAttributeLiteral) attribute).getValue().length();
                if (bytes > limit) return bytes;
                if (attribute.hasAttributes()) pending.push(attribute.getAttributes().values().iterator());
                if (attribute instanceof XAttributeCollection) pending.push(((XAttributeCollection) attribute).getCollection().iterator());
            }
        }
        return bytes;
    }

    private static final class Entry {
        final WeakReference<XLog> source;
        final int traceCount;
        final String experiment, parameters;
        final CompletableFuture<Snapshot> future = new CompletableFuture<Snapshot>();
        long bytes;
        Entry(XLog source, String experiment, String parameters) {
            this.source = new WeakReference<XLog>(source); this.traceCount = source.size();
            this.experiment = experiment; this.parameters = parameters;
        }
    }

    private static final class TraceIndexEntry {
        final WeakReference<XLog> source;
        final int traceCount;
        final String experiment;
        // A cached index must not keep the source's trace/event graph alive.
        final WeakReference<IdentityHashMap<XTrace, Integer>> positions;
        TraceIndexEntry(XLog source, String experiment, IdentityHashMap<XTrace, Integer> positions) {
            this.source = new WeakReference<XLog>(source);
            this.traceCount = source.size();
            this.experiment = experiment;
            this.positions = new WeakReference<>(positions);
        }
    }
}
