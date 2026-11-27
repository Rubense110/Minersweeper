package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.api.dto.PipelineRequest;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifact;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifactFactory;
import com.minersweeper.javaservice.evaluation.ExperimentExecutionRegistry;
import com.minersweeper.javaservice.evaluation.discovery.MinerDiscoverer;
import com.minersweeper.javaservice.evaluation.utils.ParameterReader;
import com.minersweeper.javaservice.evaluation.utils.TextUtils;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.processmining.acceptingpetrinet.models.AcceptingPetriNet;
import org.processmining.contexts.cli.CLIContext;
import org.processmining.contexts.cli.CLIPluginContext;
import org.processmining.framework.packages.PackageManager.Canceller;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.plugins.InductiveMiner.mining.logs.LifeCycleClassifier;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.loginfo.IMLog2IMLogInfo;
import org.processmining.plugins.inductiveminer2.mining.MiningParameters;
import org.processmining.plugins.inductiveminer2.mining.MiningParametersAbstract;
import org.processmining.plugins.inductiveminer2.plugins.InductiveMinerPlugin;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIM;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequent;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequentLifeCycle;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequentPartialTraces;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequentPartialTracesAli;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMLifeCycle;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMPartialTraces;

public final class InductiveMinerDiscoverer implements MinerDiscoverer {
    private final DiscoveryArtifactFactory artifactFactory;
    private final ExperimentExecutionRegistry executionRegistry;

    public InductiveMinerDiscoverer(
        DiscoveryArtifactFactory artifactFactory,
        ExperimentExecutionRegistry executionRegistry
    ) {
        this.artifactFactory = artifactFactory;
        this.executionRegistry = executionRegistry;
    }

    @Override
    public String key() {
        return "inductive";
    }

    @Override
    public DiscoveryArtifact discover(PluginContext context, XLog log, PipelineRequest request) throws Exception {
        MiningParameters params = createInductiveParams(request.pipeline.miner.variant);
        if (params instanceof MiningParametersAbstract) {
            MiningParametersAbstract abstractParams = (MiningParametersAbstract) params;
            abstractParams.setClassifier(new XEventNameClassifier());
            abstractParams.setNoiseThreshold(ParameterReader.floatParam(request.pipeline.miner.parameters, "noise_threshold", 0.2f));
            abstractParams.setDebug(ParameterReader.boolParam(request.pipeline.miner.parameters, "is_debug", false));
            abstractParams.setUseMultithreading(ParameterReader.boolParam(request.pipeline.miner.parameters, "use_multithreading", false)
                && Boolean.parseBoolean(System.getenv("PROM_ALLOW_MINER_MULTITHREADING")));
        }

        XEventClassifier classifier = new XEventNameClassifier();
        XLifeCycleClassifier lifeCycleClassifier = new LifeCycleClassifier();
        boolean usePartialTraces = TextUtils.safe(request.pipeline.miner.variant).toLowerCase().contains("partial traces");
        IMLog imLog = usePartialTraces
            ? new FastIMLogPartialTraces(log, classifier, lifeCycleClassifier)
            : new FastIMLog(log, classifier, lifeCycleClassifier);

        final ExperimentExecutionRegistry.CancellationCheck cancellation = executionRegistry == null
            ? null : executionRegistry.cancellationCheck(request.experiment_id, request.request_id);
        Canceller canceller = new Canceller() {
            @Override
            public boolean isCancelled() {
                return cancellation != null && cancellation.isCancellationRequested();
            }
        };

        AcceptingPetriNet apn = InductiveMinerPlugin.minePetriNet(imLog, params, canceller);
        return artifactFactory.fromResultArray(context, new Object[] { apn });
    }

    static MiningParameters createInductiveParams(String variantLabel) {
        String variant = TextUtils.safe(variantLabel).toLowerCase();
        if (variant.contains("imfpta")) {
            return new MiningParametersIMInfrequentPartialTracesAli() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withFallback(super.getLog2LogInfo(), true);
                }
            };
        }
        if (variant.contains("imfpt")) {
            return new MiningParametersIMInfrequentPartialTraces() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withFallback(super.getLog2LogInfo(), true);
                }
            };
        }
        if (variant.contains("imflc")) {
            return new MiningParametersIMInfrequentLifeCycle() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withLifecycleFallback(super.getLog2LogInfo());
                }
            };
        }
        if (variant.contains("impt")) {
            return new MiningParametersIMPartialTraces() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withFallback(super.getLog2LogInfo(), true);
                }
            };
        }
        if (variant.contains("imlc")) {
            return new MiningParametersIMLifeCycle() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withLifecycleFallback(super.getLog2LogInfo());
                }
            };
        }
        if (variant.contains("imf")) {
            return new MiningParametersIMInfrequent() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withFallback(super.getLog2LogInfo(), false);
                }
            };
        }
        return new MiningParametersIM() {
                @Override public IMLog2IMLogInfo getLog2LogInfo() {
                    return FastIMLogInfo.withFallback(super.getLog2LogInfo(), false);
                }
            };
    }
}
