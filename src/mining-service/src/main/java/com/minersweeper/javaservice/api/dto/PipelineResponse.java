package com.minersweeper.javaservice.api.dto;

import java.util.Map;
import java.util.List;

public class PipelineResponse extends EvaluationResult {
    public PipelineResponse() {}

    public PipelineResponse(String experiment_id, String evaluation_id, String fingerprint, Map<String, Double> metrics) {
        this(experiment_id, evaluation_id, fingerprint, metrics, null, null, null, null);
    }

    public PipelineResponse(
        String experiment_id,
        String evaluation_id,
        String fingerprint,
        Map<String, Double> metrics,
        Integer visible_transition_count,
        Boolean is_feasible,
        List<String> constraint_violations
    ) {
        this(
            experiment_id, evaluation_id, fingerprint, metrics, null,
            visible_transition_count, is_feasible, constraint_violations
        );
    }

    public PipelineResponse(
        String experiment_id,
        String evaluation_id,
        String fingerprint,
        Map<String, Double> metrics,
        Integer model_schema_version,
        Integer visible_transition_count,
        Boolean is_feasible,
        List<String> constraint_violations
    ) {
        super(
            experiment_id, evaluation_id, fingerprint, metrics, model_schema_version,
            visible_transition_count, is_feasible, constraint_violations
        );
    }
}
