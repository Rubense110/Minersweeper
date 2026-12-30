package com.minersweeper.javaservice.evaluation.io;

import java.util.AbstractList;
import java.util.IdentityHashMap;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;
import org.deckfour.xes.id.XID;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.*;

/** Read-only event selection. Arrays are transferred to the view and must not be mutated. */
public final class PackedDerivedLogView extends PackedView {
    private final XLog base;
    private final PackedLogAccess access;
    private final Selection selection;

    /** Source-independent payload, so a cache entry does not retain its weak source key. */
    public static final class Selection {
        private final int[] traces;
        // null row = unchanged. Negative entries reference ~index in templates and activities.
        private final int[][] refs, templates, activities;
        private final XExtension concept;
        private final long identity = UUID.randomUUID().getMostSignificantBits();

        public Selection(int[] traces, int[][] refs, int[][] templates, int[][] activities, XExtension concept) {
            this.traces = traces;
            this.refs = refs;
            this.templates = templates;
            this.activities = activities;
            this.concept = concept;
        }

        public long estimatedBytes() {
            long bytes = 96L + 4L * traces.length;
            // Many traces can share the same variant plan.
            IdentityHashMap<int[], Boolean> counted = new IdentityHashMap<>();
            for (int[][] rows : new int[][][] {refs, templates, activities}) {
                if (rows == null) continue;
                bytes += 16L + 8L * rows.length;
                for (int[] row : rows) {
                    if (row != null && counted.put(row, Boolean.TRUE) == null) bytes += 20L + 4L * row.length;
                }
            }
            return bytes;
        }
    }

    public PackedDerivedLogView(XLog base, Selection selection, XLog metadata) {
        super(metadata);
        this.base = base;
        this.access = (PackedLogAccess) base;
        this.selection = selection;
    }

    public Selection selection() { return selection; }
    public XLog baseLog() { return base; }
    public long estimatedBytes() { return selection.estimatedBytes(); }
    @Override public int size() { return selection.traces.length; }
    @Override public int traceCount() { return size(); }
    @Override public int activityCount() { return access.activityCount(); }
    @Override public String activityName(int id) { return access.activityName(id); }
    @Override public int lifecycleNameCount() { return access.lifecycleNameCount(); }
    @Override public String lifecycleName(int id) { return access.lifecycleName(id); }
    @Override public int eventCount(int t) {
        int[] row = selection.refs[t];
        return row == null ? access.eventCount(selection.traces[t]) : row.length;
    }
    private int ref(int t, int e) {
        int[] row = selection.refs[t];
        return row == null ? e : row[e];
    }
    private int template(int t, int e) {
        int r = ref(t, e);
        return r >= 0 ? r : selection.templates[t][~r];
    }
    @Override public int eventActivityId(int t, int e) {
        int r = ref(t, e);
        return r >= 0 ? access.eventActivityId(selection.traces[t], r) : selection.activities[t][~r];
    }
    @Override public XExtension eventConceptExtension(int t, int e) {
        int r = ref(t, e);
        return r >= 0 ? access.eventConceptExtension(selection.traces[t], r) : selection.concept;
    }
    @Override public int eventLifecycleNameId(int t, int e) {
        return access.eventLifecycleNameId(selection.traces[t], template(t, e));
    }
    @Override public int eventLifecycleOrdinal(int t, int e) {
        return access.eventLifecycleOrdinal(selection.traces[t], template(t, e));
    }
    @Override public XTrace get(int t) {
        XTrace source = base.get(selection.traces[t]);
        return selection.refs[t] == null ? source : new DerivedTrace(t, source);
    }

    private final class DerivedTrace extends AbstractList<XEvent> implements XTrace, RandomAccess {
        private final int t;
        private final XTrace source;
        DerivedTrace(int t, XTrace source) { this.t = t; this.source = source; }
        @Override public int size() { return selection.refs[t].length; }
        @Override public XEvent get(int e) {
            int r = ref(t, e);
            if (r >= 0) return source.get(r);
            XFactory factory = XFactoryRegistry.instance().currentDefault();
            XAttributeMap attributes = (XAttributeMap) source.get(template(t, e)).getAttributes().clone();
            attributes.remove("concept:name");
            attributes.put("concept:name", factory.createAttributeLiteral("concept:name",
                activityName(selection.activities[t][~r]), selection.concept));
            long index = ((long) t << 32) | (e & 0xffffffffL);
            return factory.createEvent(new XID(selection.identity, index), attributes);
        }
        @Override public XAttributeMap getAttributes() { return source.getAttributes(); }
        @Override public boolean hasAttributes() { return source.hasAttributes(); }
        @Override public Set<XExtension> getExtensions() { return source.getExtensions(); }
        @Override public void setAttributes(XAttributeMap ignored) { throw new UnsupportedOperationException(); }
        @Override public int insertOrdered(XEvent ignored) { throw new UnsupportedOperationException(); }
        @Override public Object clone() {
            XTrace copy = XFactoryRegistry.instance().currentDefault().createTrace((XAttributeMap) getAttributes().clone());
            for (XEvent event : this) copy.add((XEvent) event.clone());
            return copy;
        }
        @Override public void accept(XVisitor visitor, XLog log) {
            visitor.visitTracePre(this, log);
            for (XAttribute attr : getAttributes().values()) attr.accept(visitor, this);
            for (XEvent event : this) event.accept(visitor, this);
            visitor.visitTracePost(this, log);
        }
    }
}
