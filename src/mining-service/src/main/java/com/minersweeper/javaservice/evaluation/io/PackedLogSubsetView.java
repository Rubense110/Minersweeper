package com.minersweeper.javaservice.evaluation.io;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import org.deckfour.xes.classification.XEventAttributeClassifier;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.info.XLogInfo;
import org.deckfour.xes.model.XAttribute;
import org.deckfour.xes.model.XAttributeMap;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.deckfour.xes.model.XVisitor;

/** Trace-subset view over a read-only PackedLogAccess XLog, preserving allocation-free access across trace filters. */
public final class PackedLogSubsetView extends AbstractList<XTrace> implements XLog, PackedLogAccess, RandomAccess {
    private final XLog baseLog;
    private final PackedLogAccess baseAccess;
    private final int[] traceIndices;
    private final XLog meta;

    public PackedLogSubsetView(XLog base, int[] traceIndices, XLog metadataShell) {
        if (!(base instanceof PackedLogAccess)) {
            throw new IllegalArgumentException("PackedLogSubsetView requires a PackedLogAccess base log");
        }
        if (traceIndices == null || metadataShell == null) {
            throw new IllegalArgumentException("traceIndices and metadataShell must not be null");
        }
        if (base instanceof PackedLogSubsetView) {
            PackedLogSubsetView parent = (PackedLogSubsetView) base;
            int[] composed = new int[traceIndices.length];
            for (int i = 0; i < traceIndices.length; i++) {
                composed[i] = parent.traceIndices[traceIndices[i]];
            }
            this.baseLog = parent.baseLog;
            this.baseAccess = parent.baseAccess;
            this.traceIndices = composed;
        } else {
            this.baseLog = base;
            this.baseAccess = (PackedLogAccess) base;
            this.traceIndices = traceIndices;
        }
        this.meta = metadataShell;
    }

    public XLog baseLog() {
        return baseLog;
    }

    public int[] copyTraceIndices() {
        return traceIndices.clone();
    }

    @Override public int size() { return traceIndices.length; }
    @Override public XTrace get(int index) { return baseLog.get(traceIndices[index]); }

    @Override public int traceCount() { return traceIndices.length; }
    @Override public int eventCount(int trace) { return baseAccess.eventCount(traceIndices[trace]); }
    @Override public int activityCount() { return baseAccess.activityCount(); }
    @Override public String activityName(int activityId) { return baseAccess.activityName(activityId); }
    @Override public int eventActivityId(int trace, int event) { return baseAccess.eventActivityId(traceIndices[trace], event); }
    @Override public int eventLifecycleOrdinal(int trace, int event) { return baseAccess.eventLifecycleOrdinal(traceIndices[trace], event); }

    @Override public XAttributeMap getAttributes() { return meta.getAttributes(); }
    @Override public void setAttributes(XAttributeMap attributes) { meta.setAttributes(attributes); }
    @Override public boolean hasAttributes() { return meta.hasAttributes(); }
    @Override public Set<XExtension> getExtensions() { return meta.getExtensions(); }
    @Override public List<XEventClassifier> getClassifiers() { return meta.getClassifiers(); }
    @Override public List<XAttribute> getGlobalTraceAttributes() { return meta.getGlobalTraceAttributes(); }
    @Override public List<XAttribute> getGlobalEventAttributes() { return meta.getGlobalEventAttributes(); }
    @Override public XLogInfo getInfo(XEventClassifier classifier) { return meta.getInfo(classifier); }
    @Override public void setInfo(XEventClassifier classifier, XLogInfo info) { meta.setInfo(classifier, info); }

    @Override public Object clone() {
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog copy = factory.createLog((XAttributeMap) meta.getAttributes().clone());
        copy.getExtensions().addAll(meta.getExtensions());
        for (XEventClassifier c : meta.getClassifiers()) {
            copy.getClassifiers().add(cloneClassifier(c));
        }
        for (XAttribute attr : meta.getGlobalTraceAttributes()) {
            copy.getGlobalTraceAttributes().add((XAttribute) attr.clone());
        }
        for (XAttribute attr : meta.getGlobalEventAttributes()) {
            copy.getGlobalEventAttributes().add((XAttribute) attr.clone());
        }
        for (int i = 0; i < traceIndices.length; i++) {
            copy.add((XTrace) baseLog.get(traceIndices[i]).clone());
        }
        return copy;
    }

    private static XEventClassifier cloneClassifier(XEventClassifier classifier) {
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
        return classifier;
    }

    @Override public boolean accept(XVisitor visitor) {
        if (!visitor.precondition()) return false;
        visitor.init(this);
        visitor.visitLogPre(this);
        for (XExtension ext : getExtensions()) ext.accept(visitor, this);
        for (XEventClassifier c : getClassifiers()) c.accept(visitor, this);
        for (XAttribute attr : getAttributes().values()) attr.accept(visitor, this);
        for (XTrace trace : this) trace.accept(visitor, this);
        visitor.visitLogPost(this);
        return true;
    }
}
