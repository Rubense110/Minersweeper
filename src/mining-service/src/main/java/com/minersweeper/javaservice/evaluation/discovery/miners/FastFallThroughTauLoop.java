package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.processmining.plugins.InductiveMiner.efficienttree.EfficientTree;
import org.processmining.plugins.InductiveMiner.efficienttree.InlineTree;
import org.processmining.plugins.inductiveminer2.framework.fallthroughs.FallThrough;
import org.processmining.plugins.inductiveminer2.framework.fallthroughs.FallThroughTauLoop;
import org.processmining.plugins.inductiveminer2.framework.fallthroughs.FallThroughTauLoopStrict;
import org.processmining.plugins.inductiveminer2.helperclasses.IntDfg;
import org.processmining.plugins.inductiveminer2.loginfo.IMLogInfo;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.logs.IMLogImpl;
import org.processmining.plugins.inductiveminer2.mining.InductiveMiner;
import org.processmining.plugins.inductiveminer2.mining.MinerState;

final class FastFallThroughTauLoop implements FallThrough {
    private final FallThrough original;
    private final boolean strict;

    private FastFallThroughTauLoop(FallThrough original) {
        this.original = original;
        strict = original instanceof FallThroughTauLoopStrict;
    }

    static List<FallThrough> replace(List<FallThrough> original) {
        List<FallThrough> result = new ArrayList<>(original.size());
        for (FallThrough step : original) {
            result.add(step instanceof FallThroughTauLoopStrict || step instanceof FallThroughTauLoop
                    ? new FastFallThroughTauLoop(step) : step);
        }
        return Collections.unmodifiableList(result);
    }

    @Override public EfficientTree fallThrough(IMLog log, IMLogInfo info, MinerState state) {
        if (FastIMLog.coreOf(log) == null) return original.fallThrough(log, info, state);
        if (info.getDfg().getActivities().setSize() <= 1) return null;
        IMLog sublog = log.clone();
        filter(FastIMLog.coreOf(sublog), info.getDfg(), strict);
        if (sublog.size() == log.size()) return null;
        InductiveMiner.debug(strict ? " fall through: tau loop strict" : " fall through: tau loop", state);
        EfficientTree body = InductiveMiner.mineNode(sublog, state);
        if (state.isCancelled() || body == null) return null;
        return InlineTree.loop(body, InlineTree.tau(), InlineTree.tau());
    }

    static void filter(FastIMLog.Core core, IntDfg dfg, boolean strict) {
        int n = core.getNumberOfActivities();
        FastIMLog.OpenInstances open = new FastIMLog.OpenInstances(n);
        boolean[] starts = new boolean[n];
        boolean[] ends = new boolean[n];
        for (int a = 0; a < n; a++) {
            starts[a] = dfg.getStartActivities().contains(a);
            ends[a] = !strict || dfg.getEndActivities().contains(a);
        }
        for (int slot = core.firstSlot(); slot < core.limit(); slot++) {
            if (!core.live(slot)) continue;
            ExecutionChecks.check();
            open.reset();
            boolean canSplit = false;
            for (int i = 0; i < core.getTraceLen(slot); i++) {
                long event = core.getEventRaw(slot, i);
                int a = IMLogImpl.getActivityIndex(event);
                if (canSplit && starts[a] && open.empty()) {
                    core.splitTrace(slot, i);
                    i = 0; // The current event is now the first event of the suffix.
                }
                open.accept(a, FastIMLog.lifecycleTransition(event));
                canSplit = ends[a];
            }
        }
    }
}
