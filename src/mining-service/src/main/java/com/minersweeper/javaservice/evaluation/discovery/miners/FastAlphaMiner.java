package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.processmining.alphaminer.abstractions.AlphaClassicAbstraction;
import org.processmining.alphaminer.abstractions.impl.AlphaClassicAbstractionImpl;
import org.processmining.alphaminer.abstractions.impl.AlphaPlusAbstractionImpl;
import org.processmining.alphaminer.abstractions.impl.AlphaRobustAbstractionImpl;
import org.processmining.alphaminer.algorithms.AlphaMiner;
import org.processmining.alphaminer.algorithms.AlphaMinerFactory;
import org.processmining.alphaminer.parameters.AlphaMinerParameters;
import org.processmining.alphaminer.parameters.AlphaPlusMinerParameters;
import org.processmining.alphaminer.parameters.AlphaRobustMinerParameters;
import org.processmining.alphaminer.parameters.AlphaVersion;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.framework.util.Pair;
import org.processmining.logabstractions.factories.ActivityCountAbstractionFactory;
import org.processmining.logabstractions.factories.DirectlyFollowsAbstractionFactory;
import org.processmining.logabstractions.factories.LoopAbstractionFactory;
import org.processmining.logabstractions.factories.StartEndActivityFactory;
import org.processmining.logabstractions.util.XEventClassUtils;

/** Build ProM's abstractions from integer variants. Place search and net construction stay in ProM. */
final class FastAlphaMiner {
    private FastAlphaMiner() {}

    static AlphaMiner<?, ?, ?> create(PluginContext context, XLog log, AlphaMinerParameters parameters) {
        VariantLogView view = VariantLogView.build(log, new XEventNameClassifier());
        XEventClass[] classes = XEventClassUtils.toArray(view.eventClasses);
        int n = classes.length;
        boolean robust = parameters.getVersion() == AlphaVersion.ROBUST;
        double[][] follows = new double[n][n];
        double[] starts = new double[n], ends = new double[n], loops = new double[n], counts = new double[n];
        for (int v = 0; v < view.variantSequences.length; v++) {
            ExecutionChecks.check();
            int[] trace = view.variantSequences[v];
            if (trace.length == 0) continue;
            int weight = view.variantCounts[v];
            starts[trace[0]] += weight;
            ends[trace[trace.length - 1]] += weight;
            // ProM Robust counts activities only while processing pairs.
            if (robust && trace.length > 1) counts[trace[0]] += weight;
            for (int i = 1; i < trace.length; i++) {
                int a = trace[i - 1], b = trace[i];
                if (robust) {
                    follows[a][b] += weight;
                    counts[b] += weight;
                } else follows[a][b] = 1;
                if (a == b) loops[a] = 1;
            }
        }
        if (robust) {
            AlphaRobustMinerParameters p = (AlphaRobustMinerParameters) parameters;
            return AlphaMinerFactory.createAlphaRobustMiner(context, p, new AlphaRobustAbstractionImpl<>(classes,
                DirectlyFollowsAbstractionFactory.constructDirectlyFollowsAbstraction(classes, follows, 1),
                StartEndActivityFactory.constructStartActivityAbstraction(classes, starts, 1),
                StartEndActivityFactory.constructEndActivityAbstraction(classes, ends, 1),
                LoopAbstractionFactory.constructLengthOneLoopAbstraction(classes, loops, 1),
                ActivityCountAbstractionFactory.constructActivityCountAbstraction(classes, counts, 1),
                p.getCausalThreshold(), p.getNoiseThresholdLeastFreq(), p.getNoiseThresholdMostFreq()));
        }
        AlphaClassicAbstraction<XEventClass> classic = new AlphaClassicAbstractionImpl<>(classes,
            DirectlyFollowsAbstractionFactory.constructDirectlyFollowsAbstraction(classes, follows, 1),
            StartEndActivityFactory.constructStartActivityAbstraction(classes, starts, 1),
            StartEndActivityFactory.constructEndActivityAbstraction(classes, ends, 1),
            LoopAbstractionFactory.constructLengthOneLoopAbstraction(classes, loops, 1));
        if (parameters.getVersion() == AlphaVersion.CLASSIC) {
            return AlphaMinerFactory.createAlphaClassicMiner(context, parameters, classic);
        }
        if (parameters.getVersion() != AlphaVersion.PLUS) throw new IllegalArgumentException("Invalid Alpha version");
        Pair<XEventClass[], int[]> reduced = XEventClassUtils.stripLengthOneLoops(classes,
            classic.getLengthOneLoopAbstraction());
        XEventClass[] kept = reduced.getFirst();
        int k = kept.length;
        double[][] pairs = new double[n][n], reducedPairs = new double[k][k], edges = new double[k][k];
        double[] first = new double[k], last = new double[k];
        for (int[] trace : view.variantSequences) {
            ExecutionChecks.check();
            int prev = -1, prev2 = -1;
            for (int i = 0; i < trace.length; i++) {
                int a = trace[i];
                if (i >= 2 && trace[i - 2] == a) pairs[a][trace[i - 1]] = 1;
                if (loops[a] != 0) continue;
                int b = reduced.getSecond()[a];
                if (prev == -1) first[b] = 1;
                else edges[prev][b] = 1;
                if (prev2 == b) reducedPairs[b][prev] = 1;
                prev2 = prev;
                prev = b;
            }
            if (prev != -1) last[prev] = 1;
        }
        return AlphaMinerFactory.createAlphaPlusMiner(context, new AlphaPlusMinerParameters(AlphaVersion.PLUS),
            new AlphaPlusAbstractionImpl<>(classic,
                LoopAbstractionFactory.constructLengthTwoLoopAbstraction(classes, pairs, 1), reduced,
                DirectlyFollowsAbstractionFactory.constructDirectlyFollowsAbstraction(kept, edges, 1),
                StartEndActivityFactory.constructStartActivityAbstraction(kept, first, 1),
                StartEndActivityFactory.constructEndActivityAbstraction(kept, last, 1),
                LoopAbstractionFactory.constructLengthTwoLoopAbstraction(kept, reducedPairs, 1)));
    }
}
