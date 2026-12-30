package com.minersweeper.javaservice.evaluation.discovery.miners;

import gnu.trove.set.TIntSet;
import java.util.List;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.model.XLog;
import org.processmining.plugins.InductiveMiner.efficienttree.EfficientTreeReduceParameters;
import org.processmining.plugins.InductiveMiner.mining.cuts.IMc.probabilities.Probabilities;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier;
import org.processmining.plugins.inductiveminer2.framework.basecases.BaseCaseFinder;
import org.processmining.plugins.inductiveminer2.framework.cutfinders.CutFinder;
import org.processmining.plugins.inductiveminer2.framework.fallthroughs.FallThrough;
import org.processmining.plugins.inductiveminer2.framework.postprocessor.PostProcessor;
import org.processmining.plugins.inductiveminer2.loginfo.IMLog2IMLogInfo;
import org.processmining.plugins.inductiveminer2.loginfo.IMLog2IMLogInfoPartialTraces;
import org.processmining.plugins.inductiveminer2.loginfo.IMLogInfo;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.mining.MinerState;
import org.processmining.plugins.inductiveminer2.mining.MiningParametersAbstract;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIM;

/** Share the fast paths while retaining each ProM variant's cut finders and post-processors. */
final class FastIMParameters extends MiningParametersAbstract {
    private final MiningParametersIM original;
    private final List<FallThrough> fallThroughs;
    private final boolean partial;

    FastIMParameters(MiningParametersIM original) {
        this.original = original;
        partial = original.getLog2LogInfo() instanceof IMLog2IMLogInfoPartialTraces;
        fallThroughs = FastFallThroughTauLoop.replace(original.getFallThroughs());
    }

    @Override public List<FallThrough> getFallThroughs() { return fallThroughs; }
    @Override public IMLog2IMLogInfo getLog2LogInfo() {
        return isRepairLifeCycles() ? FastIMLogInfo.withLifecycleFallback(original.getLog2LogInfo())
                : FastIMLogInfo.withFallback(original.getLog2LogInfo(), partial);
    }

    @Override public IMLog[] splitLogSequence(IMLog log, IMLogInfo info, List<TIntSet> parts, MinerState state) {
        if (FastIMLog.coreOf(log) == null || partial && !(log instanceof FastIMLogPartialTraces)) {
            return original.splitLogSequence(log, info, parts, state);
        }
        return FastIMLogSplitter.split(log, parts, state, FastIMLogSplitter.Mode.SEQUENCE, partial);
    }

    @Override public IMLog[] splitLogConcurrent(IMLog log, IMLogInfo info, List<TIntSet> parts, MinerState state) {
        if (FastIMLog.coreOf(log) == null) return original.splitLogConcurrent(log, info, parts, state);
        return FastIMLogSplitter.split(log, parts, state, FastIMLogSplitter.Mode.CONCURRENT, false);
    }

    @Override public IMLog[] splitLogXor(IMLog log, IMLogInfo info, List<TIntSet> parts, MinerState state) {
        if (FastIMLog.coreOf(log) == null) return original.splitLogXor(log, info, parts, state);
        return FastIMLogSplitter.split(log, parts, state, FastIMLogSplitter.Mode.XOR, false);
    }

    @Override public IMLog[] splitLogLoop(IMLog log, IMLogInfo info, List<TIntSet> parts, MinerState state) {
        if (FastIMLog.coreOf(log) == null || partial && !(log instanceof FastIMLogPartialTraces)) {
            return original.splitLogLoop(log, info, parts, state);
        }
        return FastIMLogSplitter.split(log, parts, state, FastIMLogSplitter.Mode.LOOP, partial);
    }

    @Override public IMLog[] splitLogInterleaved(IMLog log, IMLogInfo info, List<TIntSet> parts, MinerState state) {
        return original.splitLogInterleaved(log, info, parts, state);
    }

    @Override public IMLog[] splitLogOr(IMLog log, IMLogInfo info, List<TIntSet> parts, MinerState state) {
        return original.splitLogOr(log, info, parts, state);
    }

    @Override public void setClassifier(XEventClassifier classifier) {
        super.setClassifier(classifier);
        original.setClassifier(classifier);
    }

    @Override public void setNoiseThreshold(float noiseThreshold) {
        super.setNoiseThreshold(noiseThreshold);
        original.setNoiseThreshold(noiseThreshold);
    }

    @Override public void setDebug(boolean debug) {
        super.setDebug(debug);
        original.setDebug(debug);
    }

    @Override public void setUseMultithreading(boolean useMultithreading) {
        super.setUseMultithreading(useMultithreading);
        original.setUseMultithreading(useMultithreading);
    }

    @Override public IMLog getIMLog(XLog log) { return original.getIMLog(log); }
    @Override public boolean hasNoise() { return original.hasNoise(); }
    @Override public boolean isRepairLifeCycles() { return original.isRepairLifeCycles(); }
    @Override public XLifeCycleClassifier getLifeCycleClassifier() { return original.getLifeCycleClassifier(); }
    @Override public List<BaseCaseFinder> getBaseCaseFinders() { return original.getBaseCaseFinders(); }
    @Override public List<CutFinder> getCutFinders() { return original.getCutFinders(); }
    @Override public List<PostProcessor> getPostProcessors() { return original.getPostProcessors(); }
    @Override public Probabilities getSatProbabilities() { return original.getSatProbabilities(); }
    @Override public EfficientTreeReduceParameters getReduceParameters() { return original.getReduceParameters(); }
    @Override public String toString() { return original.toString(); }
}
