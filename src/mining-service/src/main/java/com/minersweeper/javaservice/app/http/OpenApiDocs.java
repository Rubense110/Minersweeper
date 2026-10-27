package com.minersweeper.javaservice.app.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public final class OpenApiDocs {
    private OpenApiDocs() {}

    public static Map<String, Object> buildSpec(String serverUrl) {
        return fields(
            "openapi", "3.1.0",
            "info", fields(
                "title", "Minersweeper Mining API",
                "version", "0.1.0",
                "description", "HTTP API for pipeline evaluation, artifact retrieval, experiment cancellation and cleanup."
            ),
            "servers", Arrays.<Object>asList(fields("url", normalizeServerUrl(serverUrl))),
            "tags", new ArrayList<Object>(Arrays.<Object>asList(
                fields("name", "system", "description", "Operational endpoints"),
                fields("name", "evaluation", "description", "Pipeline evaluation and conformance metrics"),
                fields("name", "artifacts", "description", "Stored PNML and evaluation artifacts"),
                fields("name", "experiments", "description", "Experiment cancellation and cleanup")
            )),
            "paths", paths(),
            "components", components()
        );
    }

    public static String swaggerUiHtml(String openapiUrl) {
        return "<!doctype html>\n"
            + "<html lang=\"en\">\n"
            + "  <head>\n"
            + "    <meta charset=\"utf-8\" />\n"
            + "    <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\" />\n"
            + "    <title>Minersweeper Mining API Docs</title>\n"
            + "    <link rel=\"stylesheet\" href=\"https://unpkg.com/swagger-ui-dist@5/swagger-ui.css\" />\n"
            + "    <style>\n"
            + "      body { margin: 0; background: #f5f7fb; }\n"
            + "      .topbar { display: none; }\n"
            + "    </style>\n"
            + "  </head>\n"
            + "  <body>\n"
            + "    <div id=\"swagger-ui\"></div>\n"
            + "    <script src=\"https://unpkg.com/swagger-ui-dist@5/swagger-ui-bundle.js\"></script>\n"
            + "    <script>\n"
            + "      window.ui = SwaggerUIBundle({\n"
            + "        url: " + quoteJs(openapiUrl) + ",\n"
            + "        dom_id: '#swagger-ui',\n"
            + "        deepLinking: true,\n"
            + "        displayRequestDuration: true,\n"
            + "        persistAuthorization: false\n"
            + "      });\n"
            + "    </script>\n"
            + "  </body>\n"
            + "</html>\n";
    }

    private static Map<String, Object> paths() {
        return fields(
            "/health", endpoint(
                "get", "system", "getHealth", "Service health",
                "responses", fields(
                    "200", response(
                        "Coordinator available; returns isolated worker capacity and transport budget",
                        object(
                            required("status"),
                            "status", schema("string"),
                            "mode", schema("string"),
                            "workers", schema("integer"),
                            "http_timeout_seconds", schema("integer")
                        )
                    ),
                    "503", response("Worker recovery unavailable; admission closed", ref("ErrorResponse"))
                )
            ),
            "/pipeline", endpoint(
                "post", "evaluation", "evaluatePipeline", "Evaluate a mining pipeline",
                "description", "Runs one pipeline in a reusable isolated JVM. A deadline triggers cancellation and verified process replacement before a recoverable timeout response. Discovers a Petri net and checks feasibility. Rejected models return empty metrics and metrics_status=skipped_infeasible; admitted models compute requested metrics.",
                "requestBody", body(ref("PipelineRequest"), true),
                "responses", fields(
                    "200", response("Pipeline evaluation completed", ref("PipelineResponse")),
                    "504", response(
                        "Evaluation timed out; worker stopped and replaced; candidate may be penalized",
                        ref("ErrorResponse")
                    ),
                    "503", response("Capacity or recovery failure; not a candidate quality result", ref("ErrorResponse")),
                    "400", response("Invalid JSON or invalid request payload", ref("ErrorResponse")),
                    "409", response("Experiment was cancelled while the evaluation was running", ref("ErrorResponse")),
                    "500", response("Unexpected evaluation failure", ref("ErrorResponse"))
                )
            ),
            "/artifacts/bulk", endpoint(
                "post", "artifacts", "fetchArtifactsBulk", "Fetch stored artifacts for one or more evaluations",
                "requestBody", body(ref("ArtifactBulkRequest"), true),
                "responses", fields(
                    "200", response("Artifacts found", ref("ArtifactBulkResponse")),
                    "400", response("Invalid JSON or invalid request payload", ref("ErrorResponse")),
                    "404", response("One or more evaluation ids were not found", ref("ErrorResponse")),
                    "500", response("Artifact loading failed", ref("ErrorResponse"))
                )
            ),
            "/experiments/{experimentId}/cancel", endpoint(
                "post", "experiments", "cancelExperiment", "Request cancellation of an experiment",
                "parameters", Arrays.<Object>asList(
                    pathParameter("experimentId", "Experiment identifier used to group evaluation artifacts.")
                ),
                "responses", fields(
                    "200", response("Cancellation request accepted", ref("ExperimentCancelResponse")),
                    "400", response("Invalid experiment id", ref("ErrorResponse")),
                    "500", response("Cancellation request failed", ref("ErrorResponse"))
                )
            ),
            "/experiments/{experimentId}/evaluations/{requestId}/cancel", endpoint(
                "post", "experiments", "cancelEvaluation", "Request cancellation of one evaluation",
                "parameters", Arrays.<Object>asList(
                    pathParameter("experimentId", "Experiment identifier used to group evaluation artifacts."),
                    pathParameter("requestId", "Client-side evaluation request identifier.")
                ),
                "responses", fields(
                    "200", response("Cancellation request accepted", ref("EvaluationCancelResponse")),
                    "400", response("Invalid experiment or request id", ref("ErrorResponse")),
                    "500", response("Cancellation request failed", ref("ErrorResponse"))
                )
            ),
            "/experiments/{experimentId}/evaluations/{requestId}/status", endpoint(
                "get", "experiments", "getEvaluationStatus", "Check whether a registered evaluation has terminated",
                "parameters", Arrays.<Object>asList(
                    pathParameter("experimentId", "Experiment identifier used to group evaluation artifacts."),
                    pathParameter("requestId", "Client-side evaluation request identifier.")
                ),
                "responses", fields(
                    "200", response(
                        "True only after execution has left its registered scope; null means unknown",
                        object(
                            required("experiment_id", "request_id", "termination_confirmed"),
                            "experiment_id", schema("string"),
                            "request_id", schema("string"),
                            "termination_confirmed", fields("type", Arrays.<Object>asList("boolean", "null"))
                        )
                    ),
                    "400", response("Invalid identifiers", ref("ErrorResponse"))
                )
            ),
            "/experiments/{experimentId}/cleanup", endpoint(
                "post", "experiments", "cleanupExperiment", "Delete persisted artifacts for an experiment",
                "parameters", Arrays.<Object>asList(
                    pathParameter("experimentId", "Experiment identifier used to group evaluation artifacts.")
                ),
                "responses", fields(
                    "200", response("Cleanup completed", ref("ExperimentCleanupResponse")),
                    "400", response("Invalid experiment id", ref("ErrorResponse")),
                    "500", response("Cleanup failed", ref("ErrorResponse"))
                )
            )
        );
    }

    private static Map<String, Object> components() {
        return fields(
            "schemas", fields(
                "HealthResponse", object(
                    required("status"),
                    "status", schema("string"),
                    "mode", schema("string"),
                    "workers", schema("integer"),
                    "http_timeout_seconds", schema("integer")
                ),
                "ErrorResponse", object(required("error", "message"), "error", schema("string"), "message", schema("string")),
                "PipelineRequest", object(
                    required("experiment_id", "log_path", "pipeline", "metrics"),
                    "experiment_id", schema("string"),
                    "request_id", schema("string"),
                    "log_path", schema("string"),
                    "conformance_mode", fields(
                        "type", "string",
                        "enum", strings("alignment", "replay", "replay-token"),
                        "default", "replay-token"
                    ),
                    "pipeline", ref("PipelineConfig"),
                    "metrics", array(schema("string")),
                    "excluded_miners", array(schema("string"))
                ),
                "PipelineResponse", object(
                    required(
                        "experiment_id",
                        "evaluation_id",
                        "fingerprint",
                        "metrics",
                        "model_schema_version",
                        "visible_transition_count",
                        "is_feasible",
                        "constraint_violations"
                    ),
                    "experiment_id", schema("string"),
                    "evaluation_id", schema("string"),
                    "fingerprint", schema("string"),
                    "evaluation_policy_version", schema("string"),
                    "model_semantic_sha256", schema("string"),
                    "evaluation_environment", schema("object"),
                    "discovery_metadata", schema("object"),
                    "metrics", fields("type", "object", "additionalProperties", schema("number", "double")),
                    "metrics_status", fields("type", "string", "enum", strings("computed", "skipped_infeasible")),
                    "model_schema_version", schema("integer", "int32"),
                    "visible_transition_count", schema("integer", "int32"),
                    "is_feasible", schema("boolean"),
                    "constraint_violations", array(schema("string"))
                ),
                "ArtifactBulkRequest", object(
                    required("experiment_id", "evaluation_ids"),
                    "experiment_id", schema("string"),
                    "evaluation_ids", array(schema("string")),
                    "include_pnml", schema("boolean")
                ),
                "ArtifactBulkResponse", object(
                    required("experiment_id", "artifacts"),
                    "experiment_id", schema("string"),
                    "artifacts", array(ref("ArtifactEntry"))
                ),
                "ArtifactEntry", object(
                    required(
                        "experiment_id",
                        "evaluation_id",
                        "fingerprint",
                        "log_path",
                        "created_at_epoch_ms",
                        "metrics",
                        "pipeline",
                        "model_schema_version",
                        "visible_transition_count",
                        "is_feasible",
                        "constraint_violations",
                        "initial_marking",
                        "final_marking",
                        "final_markings",
                        "transitions"
                    ),
                    "experiment_id", schema("string"),
                    "evaluation_id", schema("string"),
                    "fingerprint", schema("string"),
                    "log_path", schema("string"),
                    "created_at_epoch_ms", schema("integer", "int64"),
                    "metrics", fields("type", "object", "additionalProperties", schema("number", "double")),
                    "metrics_status", fields("type", "string", "enum", strings("computed", "skipped_infeasible")),
                    "pipeline", ref("PipelineConfig"),
                    "model_schema_version", schema("integer", "int32"),
                    "visible_transition_count", schema("integer", "int32"),
                    "is_feasible", schema("boolean"),
                    "constraint_violations", array(schema("string")),
                    "initial_marking", array(ref("MarkingEntry")),
                    "final_marking", array(ref("MarkingEntry")),
                    "final_markings", array(array(ref("MarkingEntry"))),
                    "transitions", array(ref("TransitionEntry")),
                    "pnml", schema("string")
                ),
                "MarkingEntry", object(required("place_id", "tokens"), "place_id", schema("string"), "tokens", schema("integer")),
                "TransitionEntry", object(
                    required("id", "invisible"),
                    "id", schema("string"),
                    "label", schema("string"),
                    "invisible", schema("boolean")
                ),
                "ExperimentCancelResponse", object(
                    required("experiment_id", "cancel_requested"),
                    "experiment_id", schema("string"),
                    "cancel_requested", schema("boolean")
                ),
                "EvaluationCancelResponse", object(
                    required("experiment_id", "request_id", "cancel_requested"),
                    "experiment_id", schema("string"),
                    "request_id", schema("string"),
                    "termination_confirmed", fields("type", Arrays.<Object>asList("boolean", "null")),
                    "cancel_requested", schema("boolean")
                ),
                "ExperimentCleanupResponse", object(
                    required("experiment_id", "deleted_paths", "deleted"),
                    "experiment_id", schema("string"),
                    "deleted_paths", schema("integer", "int32"),
                    "deleted", schema("boolean")
                ),
                "PipelineConfig", object(
                    required("miner"),
                    "preprocessing", ref("PreprocessingConfig"),
                    "preprocessings", array(ref("PreprocessingConfig")),
                    "miner", ref("MinerConfig")
                ),
                "PreprocessingConfig", object(
                    required("key"),
                    "key", schema("string"),
                    "method", schema("string"),
                    "variant", schema("string"),
                    "parameters", fields("type", "object", "additionalProperties", true)
                ),
                "MinerConfig", object(
                    required("key"),
                    "key", schema("string"),
                    "family", schema("string"),
                    "variant", schema("string"),
                    "parameters", fields("type", "object", "additionalProperties", true)
                )
            )
        );
    }

    private static Map<String, Object> endpoint(String method, String tag, String id, String summary,
        Object... details) {
        Map<String, Object> operation = fields("tags", Arrays.<Object>asList(tag), "summary", summary, "operationId", id);
        operation.putAll(fields(details));
        return fields(method, operation);
    }

    /** Ordered map literals: each call owns its data, including nested schemas. */
    private static Map<String, Object> fields(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
        return result;
    }

    private static Map<String, Object> response(String description, Object schema) {
        return fields("description", description, "content", fields("application/json", fields("schema", schema)));
    }
    private static Map<String, Object> body(Object schema, boolean required) {
        return fields("required", required, "content", fields("application/json", fields("schema", schema)));
    }
    private static Map<String, Object> schema(String type) { return fields("type", type); }
    private static Map<String, Object> schema(String type, String format) {
        return fields("type", type, "format", format);
    }
    private static Map<String, Object> ref(String name) { return fields("$ref", "#/components/schemas/" + name); }
    private static Map<String, Object> array(Object items) { return fields("type", "array", "items", items); }
    private static Map<String, Object> object(String[] required, Object... properties) {
        if (required.length == 0) return fields("type", "object", "properties", fields(properties));
        return fields("type", "object", "required", Arrays.<Object>asList(required), "properties", fields(properties));
    }
    private static String[] required(String... names) { return names; }
    private static List<Object> strings(String... values) { return Arrays.<Object>asList(values); }
    private static Map<String, Object> pathParameter(String name, String description) {
        return fields("name", name, "in", "path", "required", true, "description", description, "schema", schema("string"));
    }

    private static String normalizeServerUrl(String serverUrl) {
        String value = serverUrl == null ? "" : serverUrl.trim();
        if (value.isEmpty()) {
            return "/";
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.isEmpty() ? "/" : value;
    }

    private static String quoteJs(String value) {
        String safe = value == null ? "" : value.replace("\\", "\\\\").replace("'", "\\'");
        return "'" + safe + "'";
    }
}
