package com.minersweeper.javaservice.evaluation.discovery.miners;

import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.XLog;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier;
import org.processmining.plugins.inductiveminer2.logs.IMLogImplPartialTraces;
import org.processmining.plugins.inductiveminer2.logs.IMTraceIterator;

/**
 * Drop-in subclass of IMLogImplPartialTraces backed by FastIMLog.Core so partial-trace
 * Inductive Miner splitters/loginfo (which check `instanceof IMLogImplPartialTraces`)
 * get O(1)-amortized removeTrace/splitTrace/removeEvent and copy-on-write clone().
 */
final class FastIMLogPartialTraces extends IMLogImplPartialTraces {
    private static final XLog EMPTY_XLOG = XFactoryRegistry.instance().currentDefault().createLog();

    private final FastIMLog.Core core;

    FastIMLogPartialTraces(XLog xLog, XEventClassifier classifier, XLifeCycleClassifier lifeCycleClassifier) {
        super(EMPTY_XLOG, classifier, lifeCycleClassifier);
        this.core = new FastIMLog.Core(xLog, classifier, lifeCycleClassifier, true);
    }

    private FastIMLogPartialTraces(FastIMLog.Core core, XEventClassifier classifier, XLifeCycleClassifier lifeCycleClassifier) {
        super(EMPTY_XLOG, classifier, lifeCycleClassifier);
        this.core = core;
    }

    FastIMLog.Core core() { return core; }

    @Override public int size() { return core.size(); }
    @Override public IMTraceIterator iterator() { return core.iterator(); }
    @Override public int getNumberOfActivities() { return core.getNumberOfActivities(); }
    @Override public String getActivity(int index) { return core.getActivity(index); }
    @Override public String[] getActivities() { return core.getActivities(); }
    @Override public void setTrace(long[] trace, int index) { core.setTrace(trace, index); }
    @Override public int addActivity(String activityName) { return core.addActivity(activityName); }
    @Override public void removeTrace(int traceIndex) { core.removeTrace(traceIndex); }
    @Override public void removeEvent(int traceIndex, int eventIndex) { core.removeEvent(traceIndex, eventIndex); }
    @Override public int splitTrace(int traceIndex, int eventIndex) { return core.splitTrace(traceIndex, eventIndex); }
    @Override public boolean isStartReliable(int traceIndex) { return core.isStartReliable(traceIndex); }
    @Override public void setStartReliable(int traceIndex, boolean b) { core.setStartReliable(traceIndex, b); }
    @Override public boolean isEndReliable(int traceIndex) { return core.isEndReliable(traceIndex); }
    @Override public void setEndReliable(int traceIndex, boolean b) { core.setEndReliable(traceIndex, b); }

    @Override
    public IMLogImplPartialTraces clone() {
        return new FastIMLogPartialTraces(core.copy(), null, null);
    }

    @Override
    public String toString() {
        return core.formatLog();
    }

    @Override
    protected void toString(StringBuilder result, int traceIndex) {
        core.formatTrace(result, traceIndex);
    }
}
