package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import gnu.trove.map.TObjectIntMap;
import gnu.trove.map.hash.TObjectIntHashMap;
import java.util.Arrays;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.std.XLifecycleExtension.StandardModel;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.processmining.plugins.InductiveMiner.mining.logs.IMLogStartEndComplete;
import org.processmining.plugins.InductiveMiner.mining.logs.LifeCycleClassifier;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier.Transition;
import org.processmining.plugins.inductiveminer2.logs.IMEvent;
import org.processmining.plugins.inductiveminer2.logs.IMEventImpl;
import org.processmining.plugins.inductiveminer2.logs.IMEventIterator;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.logs.IMLogImpl;
import org.processmining.plugins.inductiveminer2.logs.IMTrace;
import org.processmining.plugins.inductiveminer2.logs.IMTraceIterator;

/**
 * O(1)-amortized IMLog implementation replacing IMLogImpl's O(N^2) trace-array copying on
 * removeTrace/splitTrace and O(L^2) event-array copying on removeEvent, plus copy-on-write clone().
 *
 * Original traces reside at stable non-negative IDs 0..baseCount-1; traces prepended by splitTrace
 * reside at stable negative IDs -(prepIndex + 1) and are iterated in LIFO order before base traces,
 * matching IMLogImpl's exact trace and event order.
 */
final class FastIMLog implements IMLog {
    private static final Transition[] LIFECYCLE_TRANSITIONS = Transition.values();
    final Core core;

    FastIMLog(XLog xLog, XEventClassifier classifier, XLifeCycleClassifier lifeCycleClassifier) {
        this.core = new Core(xLog, classifier, lifeCycleClassifier, false);
    }

    private FastIMLog(Core core) {
        this.core = core;
    }

    Core core() { return core; }

    static Core coreOf(IMLog log) {
        if (log instanceof FastIMLog) return ((FastIMLog) log).core;
        if (log instanceof FastIMLogPartialTraces) return ((FastIMLogPartialTraces) log).core();
        return null;
    }

    static Transition lifecycleTransition(long event) {
        // IMLogImpl.getEvent packs the lifecycle ordinal in the low 32 bits.
        return LIFECYCLE_TRANSITIONS[(int) event];
    }

    @Override public int size() { return core.size(); }
    @Override public IMTraceIterator iterator() { return core.iterator(); }
    @Override public int getNumberOfActivities() { return core.getNumberOfActivities(); }
    @Override public String getActivity(int index) { return core.getActivity(index); }
    @Override public String[] getActivities() { return core.getActivities(); }
    @Override public int addActivity(String activityName) { return core.addActivity(activityName); }
    @Override public FastIMLog clone() { return new FastIMLog(core.copy()); }
    @Override public void removeTrace(int traceIndex) {
        int slot = core.slotForTrace(traceIndex);
        if (slot != Core.REMOVED_TRACE) core.removeTrace(slot);
    }
    @Override public void removeEvent(int traceIndex, int eventIndex) { core.removeEvent(core.slotForTrace(traceIndex), eventIndex); }
    @Override public int splitTrace(int traceIndex, int eventIndex) { return core.traceId(core.splitTrace(core.slotForTrace(traceIndex), eventIndex)); }
    @Override public String toString() { return core.formatLog(); }

    /** Reused for all traces of one filter invocation. Unmatched completions are ignored. */
    static final class OpenInstances {
        private final int[] counts;
        private final int[] stamps;
        private int stamp;
        private int total;

        OpenInstances(int activities) {
            counts = new int[activities];
            stamps = new int[activities];
        }

        void reset() {
            if (++stamp == 0) {
                Arrays.fill(stamps, 0);
                stamp++;
            }
            total = 0;
        }

        boolean empty() { return total == 0; }

        void accept(int activity, Transition transition) {
            if (transition == Transition.start) {
                if (stamps[activity] != stamp) {
                    counts[activity] = 0;
                    stamps[activity] = stamp;
                }
                counts[activity]++;
                total++;
            } else if (transition == Transition.complete && stamps[activity] == stamp && counts[activity] > 0) {
                counts[activity]--;
                total--;
            }
        }
    }

    static final class Core {
        private static final int REMOVED_TRACE = Integer.MIN_VALUE;
        private static final long[] EMPTY_TRACE = new long[0];

        private TObjectIntMap<String> activity2index;
        private String[] index2activity;
        private boolean activitiesShared;

        // Base traces: stable IDs 0 .. baseCount - 1 (null entry = tombstoned/removed)
        private long[][] baseTraces;
        private int[] baseOffsets;
        private int[] baseLens;
        private boolean[] baseOwned;
        private boolean[] baseStartRel;
        private boolean[] baseEndRel;
        private final int baseCount;
        private int[] baseIds;
        private final int baseIdLimit;

        // Prepended traces (from splitTrace): stable IDs -(p + 1) for p = 0 .. prepCount - 1
        private long[][] prepTraces;
        private int[] prepOffsets;
        private int[] prepLens;
        private boolean[] prepOwned;
        private boolean[] prepStartRel;
        private boolean[] prepEndRel;
        private int prepCount;
        private int[] prepIds;
        private int nextPrepId;

        private int activeCount;
        private final boolean trackReliability;

        Core(XLog xLog, XEventClassifier classifier, XLifeCycleClassifier lifeCycleClassifier, boolean trackReliability) {
            this.trackReliability = trackReliability;
            int n = xLog.size();
            this.baseCount = n;
            this.baseIdLimit = n;
            this.activeCount = n;
            this.baseTraces = new long[n][];
            this.baseOffsets = new int[n];
            this.baseLens = new int[n];
            this.baseOwned = null; // null means all base traces are exclusively owned
            if (trackReliability) {
                this.baseStartRel = new boolean[n];
                this.baseEndRel = new boolean[n];
            }
            this.prepTraces = null;
            this.prepCount = 0;

            TObjectIntMap<String> a2i = new TObjectIntHashMap<String>(16, 0.5f, -1);
            String[] i2a = new String[16];
            int numActs = 0;

            if (xLog instanceof PackedLogAccess
                    && classifier.getClass() == XEventNameClassifier.class
                    && lifeCycleClassifier.getClass() == LifeCycleClassifier.class) {
                PackedLogAccess packed = (PackedLogAccess) xLog;
                int[] packedToIm = new int[packed.activityCount()];
                Arrays.fill(packedToIm, -1);
                int completeOrd = StandardModel.COMPLETE.ordinal();
                int startOrd = StandardModel.START.ordinal();
                int unknownOrd = StandardModel.UNKNOWN.ordinal();
                int imComplete = Transition.complete.ordinal();
                int imStart = Transition.start.ordinal();
                int imOther = Transition.other.ordinal();
                for (int t = 0; t < n; t++) {
                    ExecutionChecks.check();
                    int len = packed.eventCount(t);
                    long[] row = len == 0 ? EMPTY_TRACE : new long[len];
                    for (int e = 0; e < len; e++) {
                        if ((e & 255) == 0) ExecutionChecks.check();
                        int pid = packed.eventActivityId(t, e);
                        int actIdx;
                        if (pid >= 0) {
                            actIdx = packedToIm[pid];
                            if (actIdx < 0) {
                                String activity = packed.activityName(pid);
                                actIdx = a2i.putIfAbsent(activity, numActs);
                                if (actIdx == -1) {
                                    actIdx = numActs++;
                                    if (actIdx == i2a.length) i2a = Arrays.copyOf(i2a, i2a.length * 2);
                                    i2a[actIdx] = activity;
                                }
                                packedToIm[pid] = actIdx;
                            }
                        } else {
                            actIdx = a2i.putIfAbsent("", numActs);
                            if (actIdx == -1) {
                                actIdx = numActs++;
                                if (actIdx == i2a.length) i2a = Arrays.copyOf(i2a, i2a.length * 2);
                                i2a[actIdx] = "";
                            }
                        }
                        int lcOrd = packed.eventLifecycleOrdinal(t, e);
                        int imLc;
                        if (lcOrd == completeOrd || (lcOrd < 0 && packed.eventLifecycleNameId(t, e) < 0)) {
                            imLc = imComplete;
                        } else if (lcOrd == startOrd) {
                            imLc = imStart;
                        } else if (lcOrd < 0 || lcOrd == unknownOrd) {
                            imLc = lifeCycleClassifier.getLifeCycleTransition(xLog.get(t).get(e)).ordinal();
                        } else {
                            imLc = imOther;
                        }
                        row[e] = IMLogImpl.getEvent(actIdx, imLc);
                    }
                    this.baseTraces[t] = row;
                    this.baseLens[t] = len;
                    if (trackReliability) {
                        XTrace trace = xLog.get(t);
                        Boolean startComplete = IMLogStartEndComplete.getBooleanAttrFromTrace(trace, "startReliable");
                        this.baseStartRel[t] = startComplete == null || startComplete.booleanValue();
                        Boolean endComplete = IMLogStartEndComplete.getBooleanAttrFromTrace(trace, "endReliable");
                        this.baseEndRel[t] = endComplete == null || endComplete.booleanValue();
                    }
                }
            } else for (int t = 0; t < n; t++) {
                ExecutionChecks.check();
                XTrace trace = xLog.get(t);
                int len = trace.size();
                long[] row = len == 0 ? EMPTY_TRACE : new long[len];
                for (int e = 0; e < len; e++) {
                    XEvent event = trace.get(e);
                    String activity = classifier.getClassIdentity(event);
                    int actIdx = a2i.putIfAbsent(activity, numActs);
                    if (actIdx == -1) {
                        actIdx = numActs++;
                        if (actIdx == i2a.length) {
                            i2a = Arrays.copyOf(i2a, i2a.length * 2);
                        }
                        i2a[actIdx] = activity;
                    }
                    Transition lc = lifeCycleClassifier.getLifeCycleTransition(event);
                    row[e] = IMLogImpl.getEvent(actIdx, lc.ordinal());
                }
                this.baseTraces[t] = row;
                this.baseLens[t] = len;
                if (trackReliability) {
                    Boolean startComplete = IMLogStartEndComplete.getBooleanAttrFromTrace(trace, "startReliable");
                    this.baseStartRel[t] = startComplete == null || startComplete.booleanValue();
                    Boolean endComplete = IMLogStartEndComplete.getBooleanAttrFromTrace(trace, "endReliable");
                    this.baseEndRel[t] = endComplete == null || endComplete.booleanValue();
                }
            }
            this.activity2index = a2i;
            this.index2activity = Arrays.copyOf(i2a, numActs);
            this.activitiesShared = false;
        }

        private Core(Core src) {
            this.trackReliability = src.trackReliability;
            this.activity2index = src.activity2index;
            this.index2activity = src.index2activity;
            src.activitiesShared = true;
            this.activitiesShared = true;
            this.activeCount = src.activeCount;
            this.baseIdLimit = src.baseIdLimit;
            this.nextPrepId = src.nextPrepId;

            // Partial-trace setters can restore a tombstoned row by index.
            // Activity-only logs expose only the IDs of live rows.
            boolean compact = !trackReliability && 2L * src.activeCount < (long) src.baseCount + src.prepCount;
            this.baseCount = compact ? countLive(src.baseTraces, src.baseCount) : src.baseCount;
            this.prepCount = compact ? activeCount - baseCount : src.prepCount;
            if (src.baseOwned == null) src.baseOwned = new boolean[src.baseCount];
            else Arrays.fill(src.baseOwned, false);
            this.baseOwned = new boolean[baseCount];
            if (src.prepCount > 0) Arrays.fill(src.prepOwned, 0, src.prepCount, false);
            if (compact) {
                copyLiveRows(src);
            } else {
                this.baseTraces = src.baseTraces.clone();
                this.baseOffsets = src.baseOffsets.clone();
                this.baseLens = src.baseLens.clone();
                this.baseIds = src.baseIds;
                if (trackReliability) {
                    this.baseStartRel = src.baseStartRel.clone();
                    this.baseEndRel = src.baseEndRel.clone();
                }
                if (src.prepCount > 0 || src.prepIds != null) {
                    this.prepTraces = Arrays.copyOf(src.prepTraces, prepCount);
                    this.prepOffsets = Arrays.copyOf(src.prepOffsets, prepCount);
                    this.prepLens = Arrays.copyOf(src.prepLens, prepCount);
                    this.prepOwned = new boolean[prepCount];
                    if (src.prepIds != null) this.prepIds = Arrays.copyOf(src.prepIds, prepCount);
                    if (trackReliability) {
                        this.prepStartRel = Arrays.copyOf(src.prepStartRel, prepCount);
                        this.prepEndRel = Arrays.copyOf(src.prepEndRel, prepCount);
                    }
                }
            }
        }

        private static int countLive(long[][] rows, int count) {
            int live = 0;
            for (int i = 0; i < count; i++) {
                ExecutionChecks.check();
                if (rows[i] != null) live++;
            }
            return live;
        }

        private void copyLiveRows(Core src) {
            baseTraces = new long[baseCount][];
            baseOffsets = new int[baseCount];
            baseLens = new int[baseCount];
            baseIds = new int[baseCount];
            int out = 0;
            for (int i = 0; i < src.baseCount; i++) {
                ExecutionChecks.check();
                if (src.baseTraces[i] == null) continue;
                baseTraces[out] = src.baseTraces[i];
                baseOffsets[out] = src.baseOffsets[i];
                baseLens[out] = src.baseLens[i];
                baseIds[out++] = src.traceId(i);
            }
            prepTraces = new long[prepCount][];
            prepOffsets = new int[prepCount];
            prepLens = new int[prepCount];
            prepOwned = new boolean[prepCount];
            prepIds = new int[prepCount];
            out = 0;
            for (int i = 0; i < src.prepCount; i++) {
                ExecutionChecks.check();
                if (src.prepTraces[i] == null) continue;
                prepTraces[out] = src.prepTraces[i];
                prepOffsets[out] = src.prepOffsets[i];
                prepLens[out] = src.prepLens[i];
                prepIds[out++] = ~src.traceId(~i);
            }
        }

        private int traceId(int slot) {
            if (slot >= 0) return baseIds == null || slot >= baseCount ? slot : baseIds[slot];
            return prepIds == null || slot == REMOVED_TRACE ? slot : ~prepIds[~slot];
        }

        private int slotForTrace(int traceId) {
            if (traceId >= 0 && baseIds != null) {
                if (traceId >= baseIdLimit) throw new ArrayIndexOutOfBoundsException(traceId);
                int slot = Arrays.binarySearch(baseIds, traceId);
                return slot >= 0 ? slot : REMOVED_TRACE;
            }
            if (traceId < 0 && prepIds != null) {
                if (~traceId >= nextPrepId) throw new ArrayIndexOutOfBoundsException(traceId);
                int slot = Arrays.binarySearch(prepIds, 0, prepCount, ~traceId);
                return slot >= 0 ? ~slot : REMOVED_TRACE;
            }
            return traceId;
        }

        interface TraceVisitor {
            void addTrace(long[] row, int offset, int length, boolean startReliable, boolean endReliable);
        }

        void visitTraces(TraceVisitor summary) {
            for (int i = prepCount - 1; i >= 0; i--) {
                if (prepTraces[i] != null) {
                    summary.addTrace(prepTraces[i], prepOffsets[i], prepLens[i],
                            !trackReliability || prepStartRel[i], !trackReliability || prepEndRel[i]);
                }
            }
            for (int i = 0; i < baseCount; i++) {
                if (baseTraces[i] != null) {
                    summary.addTrace(baseTraces[i], baseOffsets[i], baseLens[i],
                            !trackReliability || baseStartRel[i], !trackReliability || baseEndRel[i]);
                }
            }
        }

        Core copy() {
            ExecutionChecks.check();
            return new Core(this);
        }

        int size() {
            return activeCount;
        }

        int getNumberOfActivities() {
            return index2activity.length;
        }

        String getActivity(int index) {
            return index2activity[index];
        }

        String[] getActivities() {
            return index2activity.clone();
        }

        int addActivity(String activityName) {
            int existing = activity2index.get(activityName);
            if (existing != -1) {
                return existing;
            }
            if (activitiesShared) {
                TObjectIntMap<String> fresh = new TObjectIntHashMap<String>(activity2index.size() * 2 + 4, 0.5f, -1);
                fresh.putAll(activity2index);
                activity2index = fresh;
                activitiesShared = false;
            }
            int idx = index2activity.length;
            activity2index.put(activityName, idx);
            index2activity = Arrays.copyOf(index2activity, idx + 1);
            index2activity[idx] = activityName;
            return idx;
        }

        void setTrace(long[] trace, int traceId) {
            if (traceId >= 0) {
                if (baseTraces[traceId] == null && trace != null) activeCount++;
                else if (baseTraces[traceId] != null && trace == null) activeCount--;
                baseTraces[traceId] = trace;
                baseOffsets[traceId] = 0;
                baseLens[traceId] = trace == null ? 0 : trace.length;
                if (baseOwned != null) baseOwned[traceId] = true;
            } else {
                int p = -traceId - 1;
                if (prepTraces[p] == null && trace != null) activeCount++;
                else if (prepTraces[p] != null && trace == null) activeCount--;
                prepTraces[p] = trace;
                prepOffsets[p] = 0;
                prepLens[p] = trace == null ? 0 : trace.length;
                if (prepOwned != null) prepOwned[p] = true;
            }
        }

        void removeTrace(int traceId) {
            if (traceId >= 0) {
                if (baseTraces[traceId] != null) {
                    baseTraces[traceId] = null;
                    baseLens[traceId] = 0;
                    activeCount--;
                }
            } else {
                int p = -traceId - 1;
                if (prepTraces[p] != null) {
                    prepTraces[p] = null;
                    prepLens[p] = 0;
                    activeCount--;
                }
            }
        }

        // Physical slots are stable during splitting. New prefixes precede the current slot.
        int firstSlot() { return -prepCount; }
        int limit() { return baseCount; }
        boolean live(int slot) { return slot < 0 ? prepTraces[~slot] != null : baseTraces[slot] != null; }

        // Retain a contiguous slice by reference. Only a gap between retained events needs storage.
        void project(int slot, int from, int to, int[] group, int target) {
            while (from < to && group[IMLogImpl.getActivityIndex(getEventRaw(slot, from))] != target) from++;
            while (from < to && group[IMLogImpl.getActivityIndex(getEventRaw(slot, to - 1))] != target) to--;
            int kept = 0;
            for (int i = from; i < to; i++) {
                if (group[IMLogImpl.getActivityIndex(getEventRaw(slot, i))] == target) kept++;
            }
            if (kept == 0) {
                setTrace(EMPTY_TRACE, slot);
            } else if (kept == to - from) {
                if (slot >= 0) {
                    baseOffsets[slot] += from;
                    baseLens[slot] = kept;
                } else {
                    prepOffsets[~slot] += from;
                    prepLens[~slot] = kept;
                }
            } else {
                long[] row = new long[kept];
                int out = 0;
                for (int i = from; i < to; i++) {
                    long event = getEventRaw(slot, i);
                    if (group[IMLogImpl.getActivityIndex(event)] == target) row[out++] = event;
                }
                setTrace(row, slot);
            }
        }

        void removeEvent(int traceId, int eventIndex) {
            int index = traceId < 0 ? ~traceId : traceId;
            int[] offsets = traceId < 0 ? prepOffsets : baseOffsets;
            int[] lengths = traceId < 0 ? prepLens : baseLens;
            int remaining = --lengths[index];
            if (eventIndex == 0) {
                offsets[index]++;
            } else if (eventIndex != remaining) {
                long[][] rows = traceId < 0 ? prepTraces : baseTraces;
                boolean[] owned = traceId < 0 ? prepOwned : baseOwned;
                long[] row = rows[index];
                int off = offsets[index];
                if (owned != null && !owned[index]) {
                    long[] copy = new long[remaining];
                    System.arraycopy(row, off, copy, 0, eventIndex);
                    System.arraycopy(row, off + eventIndex + 1, copy, eventIndex, remaining - eventIndex);
                    rows[index] = copy;
                    offsets[index] = 0;
                    owned[index] = true;
                } else if (eventIndex < remaining - eventIndex) {
                    System.arraycopy(row, off, row, off + 1, eventIndex);
                    offsets[index]++;
                } else {
                    System.arraycopy(row, off + eventIndex + 1, row, off + eventIndex, remaining - eventIndex);
                }
            }
        }

        int splitTrace(int traceId, int eventIndex) {
            long[] data;
            int off;
            int len;
            boolean owned;
            boolean sRel = false;
            boolean eRel = false;
            if (traceId >= 0) {
                data = baseTraces[traceId];
                off = baseOffsets[traceId];
                len = baseLens[traceId];
                baseOffsets[traceId] = off + eventIndex;
                baseLens[traceId] = len - eventIndex;
                // Prefix and suffix are disjoint. Both inherit the source slice's ownership.
                owned = baseOwned == null || baseOwned[traceId];
                if (trackReliability) {
                    sRel = baseStartRel[traceId];
                    eRel = baseEndRel[traceId];
                }
            } else {
                int p = -traceId - 1;
                data = prepTraces[p];
                off = prepOffsets[p];
                len = prepLens[p];
                prepOffsets[p] = off + eventIndex;
                prepLens[p] = len - eventIndex;
                owned = prepOwned[p];
                if (trackReliability) {
                    sRel = prepStartRel[p];
                    eRel = prepEndRel[p];
                }
            }

            ensurePrepCapacity(prepCount + 1);
            int pIdx = prepCount++;
            if (prepIds != null) prepIds[pIdx] = nextPrepId;
            nextPrepId++;
            prepTraces[pIdx] = data;
            prepOffsets[pIdx] = off;
            prepLens[pIdx] = eventIndex;
            prepOwned[pIdx] = owned;
            if (trackReliability) {
                prepStartRel[pIdx] = sRel;
                prepEndRel[pIdx] = eRel;
            }
            activeCount++;
            return -(pIdx + 1);
        }

        boolean isStartReliable(int traceId) {
            return traceId >= 0 ? baseStartRel[traceId] : prepStartRel[-traceId - 1];
        }

        void setStartReliable(int traceId, boolean value) {
            if (traceId >= 0) baseStartRel[traceId] = value;
            else prepStartRel[-traceId - 1] = value;
        }

        boolean isEndReliable(int traceId) {
            return traceId >= 0 ? baseEndRel[traceId] : prepEndRel[-traceId - 1];
        }

        void setEndReliable(int traceId, boolean value) {
            if (traceId >= 0) baseEndRel[traceId] = value;
            else prepEndRel[-traceId - 1] = value;
        }

        private void ensureBaseOwned(int idx) {
            if (baseOwned == null || baseOwned[idx]) {
                return;
            }
            int len = baseLens[idx];
            long[] copy = new long[len];
            System.arraycopy(baseTraces[idx], baseOffsets[idx], copy, 0, len);
            baseTraces[idx] = copy;
            baseOffsets[idx] = 0;
            baseOwned[idx] = true;
        }

        private void ensurePrepOwned(int p) {
            if (prepOwned[p]) {
                return;
            }
            int len = prepLens[p];
            long[] copy = new long[len];
            System.arraycopy(prepTraces[p], prepOffsets[p], copy, 0, len);
            prepTraces[p] = copy;
            prepOffsets[p] = 0;
            prepOwned[p] = true;
        }

        private void ensurePrepCapacity(int needed) {
            if (prepTraces == null) {
                int cap = Math.max(16, needed);
                prepTraces = new long[cap][];
                prepOffsets = new int[cap];
                prepLens = new int[cap];
                prepOwned = new boolean[cap];
                if (trackReliability) {
                    prepStartRel = new boolean[cap];
                    prepEndRel = new boolean[cap];
                }
                return;
            }
            if (needed <= prepTraces.length) {
                return;
            }
            int newCap = Math.max(needed, prepTraces.length * 2);
            prepTraces = Arrays.copyOf(prepTraces, newCap);
            prepOffsets = Arrays.copyOf(prepOffsets, newCap);
            prepLens = Arrays.copyOf(prepLens, newCap);
            prepOwned = Arrays.copyOf(prepOwned, newCap);
            if (prepIds != null) prepIds = Arrays.copyOf(prepIds, newCap);
            if (trackReliability) {
                prepStartRel = Arrays.copyOf(prepStartRel, newCap);
                prepEndRel = Arrays.copyOf(prepEndRel, newCap);
            }
        }

        long getEventRaw(int traceId, int eventIndex) {
            if (traceId >= 0) {
                return baseTraces[traceId][baseOffsets[traceId] + eventIndex];
            }
            int p = -traceId - 1;
            return prepTraces[p][prepOffsets[p] + eventIndex];
        }

        void setEventRaw(int traceId, int eventIndex, long value) {
            if (traceId >= 0) {
                ensureBaseOwned(traceId);
                baseTraces[traceId][baseOffsets[traceId] + eventIndex] = value;
            } else {
                int p = -traceId - 1;
                ensurePrepOwned(p);
                prepTraces[p][prepOffsets[p] + eventIndex] = value;
            }
        }

        int getTraceLen(int traceId) {
            return traceId >= 0 ? baseLens[traceId] : prepLens[-traceId - 1];
        }

        IMTraceIterator iterator() {
            return new FastTraceIterator();
        }

        String formatLog() {
            StringBuilder sb = new StringBuilder();
            int shown = 0;
            IMTraceIterator it = iterator();
            while (it.hasNext() && shown < 10) {
                it.nextFast();
                formatTrace(sb, slotForTrace(it.getTraceIndex()));
                sb.append('\n');
                shown++;
            }
            if (activeCount > 10) {
                sb.append(" ...\n");
            }
            return sb.toString();
        }

        void formatTrace(StringBuilder result, int traceId) {
            if (trackReliability) {
                result.append(isStartReliable(traceId));
            }
            result.append(" <");
            int len = getTraceLen(traceId);
            for (int e = 0; e < len; e++) {
                long raw = getEventRaw(traceId, e);
                int act = IMLogImpl.getActivityIndex(raw);
                result.append(act).append(' ').append(getActivity(act)).append(' ');
                result.append(lifecycleTransition(raw) == Transition.complete ? "co" : "st");
                if (e < len - 1) {
                    result.append(", ");
                }
            }
            result.append('>');
            if (trackReliability) {
                result.append(isEndReliable(traceId));
            }
        }

        private final class FastTraceIterator implements IMTraceIterator {
            // Walk prepTraces[prepCursor] down to 0, then baseTraces[baseCursor] up to baseCount - 1.
            private int prepCursor = prepCount - 1;
            private int baseCursor = 0;
            private int curTraceId = Integer.MIN_VALUE;
            private int nowEvent = -1;

            private void advanceToNextLive() {
                while (prepCursor >= 0 && prepTraces[prepCursor] == null) {
                    prepCursor--;
                }
                if (prepCursor >= 0) {
                    return;
                }
                while (baseCursor < baseCount && baseTraces[baseCursor] == null) {
                    baseCursor++;
                }
            }

            @Override
            public void reset() {
                prepCursor = prepCount - 1;
                baseCursor = 0;
                curTraceId = Integer.MIN_VALUE;
                nowEvent = -1;
            }

            @Override
            public boolean hasNext() {
                advanceToNextLive();
                return prepCursor >= 0 || baseCursor < baseCount;
            }

            @Override
            public void nextFast() {
                advanceToNextLive();
                if (prepCursor >= 0) {
                    curTraceId = -(prepCursor + 1);
                    prepCursor--;
                } else {
                    curTraceId = baseCursor;
                    baseCursor++;
                }
                nowEvent = -1;
            }

            @Override
            public IMTrace next() {
                nextFast();
                return new FastTrace(curTraceId);
            }

            @Override
            public int getTraceIndex() {
                return traceId(curTraceId);
            }

            @Override
            public void itEventReset() {
                nowEvent = -1;
            }

            @Override
            public void itEventResetEnd() {
                nowEvent = getTraceLen(curTraceId);
            }

            @Override
            public void itEventNext() {
                nowEvent++;
            }

            @Override
            public boolean itEventHasNext() {
                return nowEvent < getTraceLen(curTraceId) - 1;
            }

            @Override
            public void itEventPrevious() {
                nowEvent--;
            }

            @Override
            public boolean itEventHasPrevious() {
                return nowEvent > 0;
            }

            @Override
            public int itEventGetActivityIndex() {
                return IMLogImpl.getActivityIndex(getEventRaw(curTraceId, nowEvent));
            }

            @Override
            public Transition itEventGetLifeCycleTransition() {
                return lifecycleTransition(getEventRaw(curTraceId, nowEvent));
            }

            @Override
            public boolean isEmpty() {
                return getTraceLen(curTraceId) == 0;
            }

            @Override
            public void remove() {
                removeTrace(curTraceId);
            }

            @Override
            public void itEventRemove() {
                removeEvent(curTraceId, nowEvent);
                nowEvent--;
            }

            @Override
            public int itEventSplit() {
                int newTraceId = splitTrace(curTraceId, nowEvent);
                nowEvent = 0;
                return traceId(newTraceId);
            }

            @Override
            public IMTraceIterator clone() throws CloneNotSupportedException {
                return (IMTraceIterator) super.clone();
            }

            @Override
            public void itEventSetActivityIndex(int activity) {
                long raw = getEventRaw(curTraceId, nowEvent);
                setEventRaw(curTraceId, nowEvent,
                    IMLogImpl.getEvent(activity, lifecycleTransition(raw).ordinal()));
            }

            @Override
            public void itEventSetLifeCycleTransition(Transition transition) {
                long raw = getEventRaw(curTraceId, nowEvent);
                setEventRaw(curTraceId, nowEvent,
                    IMLogImpl.getEvent(IMLogImpl.getActivityIndex(raw), transition.ordinal()));
            }

            @Override
            public int itEventGetEventIndex() {
                return nowEvent;
            }
        }

        private final class FastTrace implements IMTrace {
            private final int traceId;

            FastTrace(int traceId) {
                this.traceId = traceId;
            }

            @Override
            public IMEventIterator iterator() {
                return new IMEventIterator() {
                    private int now = -1;

                    @Override
                    public boolean hasNext() {
                        return now < getTraceLen(traceId) - 1;
                    }

                    @Override
                    public IMEvent next() {
                        now++;
                        return new IMEventImpl(getEventRaw(traceId, now));
                    }

                    @Override
                    public int getActivityIndex() {
                        return IMLogImpl.getActivityIndex(getEventRaw(traceId, now));
                    }

                    @Override
                    public Transition getLifeCycleTransition() {
                        return lifecycleTransition(getEventRaw(traceId, now));
                    }

                    @Override
                    public void nextFast() {
                        now++;
                    }

                    @Override
                    public void remove() {
                        removeEvent(traceId, now);
                        now--;
                    }

                    @Override
                    public int split() {
                        int newTraceId = splitTrace(traceId, now);
                        now = 0;
                        return traceId(newTraceId);
                    }
                };
            }

            @Override
            public int size() {
                return getTraceLen(traceId);
            }

            @Override
            public int getTraceIndex() {
                return traceId(traceId);
            }

            @Override
            public int getActivityIndex(int eventIndex) {
                return IMLogImpl.getActivityIndex(getEventRaw(traceId, eventIndex));
            }

            @Override
            public boolean isEmpty() {
                return getTraceLen(traceId) == 0;
            }
        }
    }
}
