package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.api.dto.PipelineRequest;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifact;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifactFactory;
import com.minersweeper.javaservice.evaluation.discovery.MinerDiscoverer;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import com.minersweeper.javaservice.evaluation.utils.ParameterReader;
import com.minersweeper.javaservice.evaluation.utils.TextUtils;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.models.heuristics.HeuristicsNet;
import org.processmining.models.heuristics.impl.HNSet;
import org.processmining.models.heuristics.impl.HNSubSet;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.heuristicsnet.AnnotatedHeuristicsNet;
import org.processmining.plugins.heuristicsnet.miner.heuristics.converter.HeuristicsNetToPetriNetConverter;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.settings.HeuristicsMinerSettings;

public final class HeuristicsMinerDiscoverer implements MinerDiscoverer {
    private final DiscoveryArtifactFactory artifactFactory;

    public HeuristicsMinerDiscoverer(DiscoveryArtifactFactory artifactFactory) {
        this.artifactFactory = artifactFactory;
    }

    @Override
    public String key() {
        return "heuristics";
    }

    @Override
    public DiscoveryArtifact discover(PluginContext context, XLog log, PipelineRequest request) throws Exception {
        HeuristicsMinerSettings settings = new HeuristicsMinerSettings();
        settings.setClassifier(new XEventNameClassifier());
        settings.setRelativeToBestThreshold(ParameterReader.doubleParam(request.pipeline.miner.parameters, "relative_to_best_threshold", 0.05));
        settings.setPositiveObservationThreshold(ParameterReader.intParam(request.pipeline.miner.parameters, "positive_observation_threshold", 1));
        settings.setDependencyThreshold(ParameterReader.doubleParam(request.pipeline.miner.parameters, "dependency_threshold", 0.90));
        settings.setL1lThreshold(ParameterReader.doubleParam(request.pipeline.miner.parameters, "l1l_threshold", 0.90));
        settings.setL2lThreshold(ParameterReader.doubleParam(request.pipeline.miner.parameters, "l2l_threshold", 0.90));
        settings.setLongDistanceThreshold(ParameterReader.doubleParam(request.pipeline.miner.parameters, "long_distance_threshold", 0.90));
        settings.setDependencyDivisor(ParameterReader.intParam(request.pipeline.miner.parameters, "dependency_divisor", 1));
        settings.setAndThreshold(ParameterReader.doubleParam(request.pipeline.miner.parameters, "and_threshold", 0.10));
        settings.setExtraInfo(ParameterReader.boolParam(request.pipeline.miner.parameters, "extra_info", false));
        settings.setUseAllConnectedHeuristics(ParameterReader.boolParam(request.pipeline.miner.parameters, "use_all_connected_heuristics", true));
        settings.setUseLongDistanceDependency(ParameterReader.boolParam(request.pipeline.miner.parameters, "use_long_distance_dependency", false));
        settings.setCheckBestAgainstL2L(ParameterReader.boolParam(request.pipeline.miner.parameters, "check_best_against_l2l", true));

        boolean flexible = TextUtils.safe(request.pipeline.miner.variant).toLowerCase().contains("flexible");
        HeuristicsNet heuristicsNet = FastHeuristicsMiner.run(context, log, settings, flexible);

        if (!(heuristicsNet instanceof AnnotatedHeuristicsNet)) checkClassicConversionSize(heuristicsNet);
        Object[] result = HeuristicsNetToPetriNetConverter.converter(context, heuristicsNet);
        Petrinet net = (Petrinet) result[0];
        Marking initial = (Marking) result[1];
        HeuristicsFinalMarkingPolicy.Result semantics =
            new HeuristicsFinalMarkingPolicy().choose(net, initial, log);
        Object[] acceptingResult = new Object[2 + semantics.finalMarkings.size()];
        acceptingResult[0] = net;
        acceptingResult[1] = initial;
        for (int i = 0; i < semantics.finalMarkings.size(); i++) {
            acceptingResult[i + 2] = semantics.finalMarkings.get(i);
        }
        return artifactFactory.fromResultArray(context, acceptingResult);
    }

    static void checkClassicConversionSize(HeuristicsNet net) {
        int activities = net.getActivitiesMappingStructures().getActivitiesMapping().length;
        long vertices = 3L * activities;
        for (int activity = 0; activity < activities && vertices <= CanonicalNetOrder.MAX_VERTICES; activity++) {
            ExecutionChecks.check();
            vertices += conjunctionCount(net, net.getInputSet(activity), true);
            vertices += conjunctionCount(net, net.getOutputSet(activity), false);
        }
        if (vertices > CanonicalNetOrder.MAX_VERTICES) {
            throw new IllegalStateException("HEURISTICS_CONVERSION_SIZE_LIMIT: Classic Heuristics Miner "
                + "would generate a Petri net above " + CanonicalNetOrder.MAX_VERTICES + " vertices");
        }
    }

    // ProM emits one silent transition per eligible tuple of the Cartesian
    // product, even when two tuples produce the same weighted incidence.
    private static long conjunctionCount(HeuristicsNet net, HNSet set, boolean input) {
        if (set.size() == 0) return 0;
        long count = 1;
        for (int i = 0; i < set.size(); i++) {
            HNSubSet options = set.get(i);
            int eligible = 0;
            for (int j = 0; j < options.size(); j++) {
                ExecutionChecks.check();
                int other = options.get(j);
                // Match the converter's strict input and inclusive output tests.
                if (input ? net.getOutputSet(other).size() < set.size()
                          : net.getInputSet(other).size() <= set.size()) {
                    eligible++;
                }
            }
            if (eligible == 0) return 0;
            count = Math.min(CanonicalNetOrder.MAX_VERTICES + 1L, count * eligible);
        }
        return count;
    }
}
