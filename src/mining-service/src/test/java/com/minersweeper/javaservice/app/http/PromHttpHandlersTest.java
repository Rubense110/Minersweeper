package com.minersweeper.javaservice.app.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minersweeper.javaservice.api.dto.EvaluationResult;
import com.minersweeper.javaservice.artifacts.ArtifactStore;
import com.minersweeper.javaservice.evaluation.ExperimentCancelledException;
import com.minersweeper.javaservice.evaluation.PipelineEvaluator;
import com.minersweeper.javaservice.evaluation.isolation.WorkerPoolEvaluator;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PromHttpHandlersTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void handlePipelineReturnsInvalidJsonForMalformedBody() throws Exception {
        PromHttpHandlers handlers = new PromHttpHandlers(
            new ObjectMapper(),
            new NoopPipelineEvaluator(),
            new ArtifactStore(temporary.newFolder().toPath().toString()),
            false
        );

        FakeResponse response = new FakeResponse();
        Object payload = handlers.handlePipeline(new FakeRequest("{"), response);

        assertEquals(400, response.status());
        assertEquals("application/json", response.type());
        assertTrue(String.valueOf(payload).contains("\"error\":\"invalid_json\""));
    }

    @Test
    public void handlePipelineMapsCancellationToConflict() throws Exception {
        PromHttpHandlers handlers = new PromHttpHandlers(
            new ObjectMapper(),
            new PipelineEvaluator() {
                @Override
                public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) throws Exception {
                    throw new ExperimentCancelledException("experiment cancelled");
                }

                @Override
                public void cancelExperiment(String experimentId) {}

                @Override
                public void cleanupExperiment(String experimentId) {}
            },
            new ArtifactStore(temporary.newFolder().toPath().toString()),
            false
        );

        FakeResponse response = new FakeResponse();
        Object payload = handlers.handlePipeline(new FakeRequest(validPipelineJson()), response);

        assertEquals(409, response.status());
        assertEquals("application/json", response.type());
        assertTrue(String.valueOf(payload).contains("\"error\":\"experiment_cancelled\""));
    }

    @Test
    public void handleArtifactsBulkMapsMissingEvaluationToNotFound() throws Exception {
        Path tmp = temporary.newFolder().toPath();
        PromHttpHandlers handlers = new PromHttpHandlers(
            new ObjectMapper(),
            new NoopPipelineEvaluator(),
            new ArtifactStore(tmp.toString()),
            false
        );

        FakeResponse response = new FakeResponse();
        Object payload = handlers.handleArtifactsBulk(
            new FakeRequest("{\"experiment_id\":\"run_1\",\"evaluation_ids\":[\"missing\"],\"include_pnml\":true}"),
            response
        );

        assertEquals(404, response.status());
        assertEquals("application/json", response.type());
        assertTrue(String.valueOf(payload).contains("\"error\":\"not_found\""));
    }

    @Test
    public void handleCleanupReturnsDeletedMetadata() throws Exception {
        final String[] cleanedExperiment = new String[1];
        PromHttpHandlers handlers = new PromHttpHandlers(
            new ObjectMapper(),
            new PipelineEvaluator() {
                @Override
                public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) {
                    return null;
                }

                @Override
                public void cancelExperiment(String experimentId) {}

                @Override
                public void cleanupExperiment(String experimentId) {
                    cleanedExperiment[0] = experimentId;
                }
            },
            new ArtifactStore(temporary.newFolder().toPath().toString()),
            false
        );

        FakeResponse response = new FakeResponse();
        Object payload = handlers.handleCleanup(new FakeRequest("", "run_cleanup"), response);

        assertEquals(200, response.status());
        assertEquals("application/json", response.type());
        assertEquals("run_cleanup", cleanedExperiment[0]);
        assertTrue(String.valueOf(payload).contains("\"experiment_id\":\"run_cleanup\""));
        assertTrue(String.valueOf(payload).contains("\"deleted_paths\":0"));
    }

    @Test
    public void safetyCutoffReturnsExplicitReproducibilityError() throws Exception {
        PromHttpHandlers handlers = new PromHttpHandlers(new ObjectMapper(), new NoopPipelineEvaluator() {
            @Override public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) {
                throw new com.minersweeper.javaservice.evaluation.ExecutionChecks.DeadlineExceeded();
            }
        }, new ArtifactStore(temporary.newFolder().toPath().toString()), false);
        FakeResponse response = new FakeResponse();
        Object payload = handlers.handlePipeline(new FakeRequest(validPipelineJson()), response);
        assertEquals(503, response.status());
        assertTrue(payload.toString().contains("REPRODUCIBILITY_TIME_LIMIT"));
    }

    @Test
    public void successfulPipelinePreservesScientificMetadataAndUnmeasuredMetrics() throws Exception {
        for (boolean feasible : new boolean[]{true, false}) {
            PromHttpHandlers handlers = handlers(new NoopPipelineEvaluator() {
                @Override public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) throws Exception {
                    EvaluationResult result = super.evaluate(request);
                    if (!feasible) result.metrics.clear();
                    result.model_schema_version = 3;
                    result.visible_transition_count = 2;
                    result.is_feasible = feasible;
                    result.constraint_violations = feasible ? Collections.emptyList() : Collections.singletonList("FINAL_NOT_REACHABLE");
                    result.metrics_status = feasible ? "computed" : "skipped_infeasible";
                    result.evaluation_policy_version = "policy-fixture";
                    result.model_semantic_sha256 = "semantic-fixture";
                    result.evaluation_environment = Collections.<String,String>singletonMap("java_version", "fixture");
                    result.discovery_metadata = Collections.<String,String>singletonMap("route", "standard");
                    return result;
                }
            });
            FakeResponse response = new FakeResponse();
            JsonNode body = json(handlers.handlePipeline(new FakeRequest(validPipelineJson()), response));
            assertEquals(200, response.status());
            assertEquals("application/json", response.type());
            assertEquals("run_1", body.get("experiment_id").asText());
            assertEquals("eval_1", body.get("evaluation_id").asText());
            assertEquals("fp_1", body.get("fingerprint").asText());
            assertEquals(3, body.get("model_schema_version").asInt());
            assertEquals(2, body.get("visible_transition_count").asInt());
            assertEquals(feasible, body.get("is_feasible").asBoolean());
            assertEquals(feasible ? 0 : 1, body.get("constraint_violations").size());
            assertEquals(feasible ? "computed" : "skipped_infeasible", body.get("metrics_status").asText());
            assertEquals(feasible ? 1 : 0, body.get("metrics").size());
            if (feasible) assertEquals(1., body.get("metrics").get("fitness").asDouble(), 0);
            assertEquals("policy-fixture", body.get("evaluation_policy_version").asText());
            assertEquals("semantic-fixture", body.get("model_semantic_sha256").asText());
            assertEquals("fixture", body.get("evaluation_environment").get("java_version").asText());
            assertEquals("standard", body.get("discovery_metadata").get("route").asText());
        }
    }

    @Test
    public void workerFailuresKeepTheirStatusCodeAndMessage() throws Exception {
        Object[][] cases = {{"invalid_request",400}, {"experiment_cancelled",409},
            {"evaluation_timeout",504}, {"REPRODUCIBILITY_ORDER_LIMIT",503}, {"evaluation_failed",500}};
        for (Object[] row : cases) {
            String code = (String)row[0];
            PromHttpHandlers handlers = handlers(new NoopPipelineEvaluator() {
                @Override public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) throws Exception {
                    throw new WorkerPoolEvaluator.TaskFailure(code, "worker fixture");
                }
            });
            FakeResponse response = new FakeResponse();
            JsonNode body = json(handlers.handlePipeline(new FakeRequest(validPipelineJson()), response));
            assertEquals(code, ((Integer)row[1]).intValue(), response.status());
            assertEquals(code, body.get("error").asText());
            assertEquals("worker fixture", body.get("message").asText());
        }
    }

    @Test
    public void unavailableInfrastructureIsExplicitlyFatal() throws Exception {
        PromHttpHandlers handlers = handlers(new NoopPipelineEvaluator() {
            @Override public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) throws Exception {
                throw new WorkerPoolEvaluator.Unavailable("replacement failed", null);
            }
        });
        FakeResponse response = new FakeResponse();
        JsonNode body = json(handlers.handlePipeline(new FakeRequest(validPipelineJson()), response));
        assertEquals(503, response.status());
        assertEquals("evaluation_infrastructure_unavailable", body.get("error").asText());
    }

    @Test
    public void evaluationCancelAndStatusReturnTheMatchingIdentityAndConfirmation() throws Exception {
        final String[] cancelled = new String[2];
        PromHttpHandlers handlers = handlers(new NoopPipelineEvaluator() {
            @Override public void cancelEvaluation(String experiment, String request) {
                cancelled[0] = experiment; cancelled[1] = request;
            }
            @Override public Boolean terminationConfirmed(String experiment, String request) {
                assertEquals("run_1", experiment); assertEquals("req_1", request);
                return Boolean.TRUE;
            }
        });
        for (boolean cancel : new boolean[]{true, false}) {
            FakeResponse response = new FakeResponse();
            FakeRequest request = new FakeRequest("", "run_1", "req_1");
            JsonNode body = json(cancel ? handlers.handleEvaluationCancel(request, response) : handlers.handleEvaluationStatus(request, response));
            assertEquals(200, response.status());
            assertEquals("run_1", body.get("experiment_id").asText());
            assertEquals("req_1", body.get("request_id").asText());
            assertTrue(body.get("termination_confirmed").asBoolean());
            if (cancel) assertTrue(body.get("cancel_requested").asBoolean());
        }
        assertEquals("run_1", cancelled[0]); assertEquals("req_1", cancelled[1]);
    }

    private PromHttpHandlers handlers(PipelineEvaluator evaluator) throws Exception {
        return new PromHttpHandlers(new ObjectMapper(), evaluator, new ArtifactStore(temporary.newFolder().toString()), false);
    }

    private static JsonNode json(Object payload) throws Exception {
        return new ObjectMapper().readTree(String.valueOf(payload));
    }

    private static String validPipelineJson() {
        return "{"
            + "\"experiment_id\":\"run_1\","
            + "\"log_path\":\"/tmp/log.xes\","
            + "\"pipeline\":{"
            +   "\"preprocessing\":{\"key\":\"matrix_filter\",\"method\":\"Matrix Filtering\",\"variant\":\"Conditional Probabilities (MF)\",\"parameters\":{}},"
            +   "\"miner\":{\"key\":\"inductive\",\"family\":\"inductive\",\"variant\":\"Inductive Miner (IM)\",\"parameters\":{}}"
            + "},"
            + "\"metrics\":[\"fitness\"]"
            + "}";
    }

    private static class NoopPipelineEvaluator implements PipelineEvaluator {
        @Override
        public EvaluationResult evaluate(com.minersweeper.javaservice.api.dto.PipelineRequest request) throws Exception {
            Map<String, Double> metrics = new LinkedHashMap<String, Double>();
            metrics.put("fitness", Double.valueOf(1.0));
            return new EvaluationResult("run_1", "eval_1", "fp_1", metrics);
        }

        @Override
        public void cancelExperiment(String experimentId) {}

        @Override
        public void cleanupExperiment(String experimentId) {}
    }

    private static final class FakeRequest extends spark.Request {
        private final String body;
        private final Map<String, String> params;

        FakeRequest(String body) {
            this(body, null);
        }

        FakeRequest(String body, String experimentId) {
            this(body, experimentId, null);
        }

        FakeRequest(String body, String experimentId, String requestId) {
            super();
            this.body = body;
            this.params = new LinkedHashMap<String, String>();
            if (experimentId != null) {
                this.params.put(":experimentId", experimentId);
            }
            if (requestId != null) this.params.put(":requestId", requestId);
        }

        @Override
        public String body() {
            return body;
        }

        @Override
        public String params(String param) {
            return params.get(param);
        }

        @Override
        public Map<String, String> params() {
            return Collections.unmodifiableMap(params);
        }
    }

    private static final class FakeResponse extends spark.Response {
        private int status;
        private String type;

        FakeResponse() {
            super();
        }

        @Override
        public void status(int statusCode) {
            this.status = statusCode;
        }

        @Override
        public int status() {
            return status;
        }

        @Override
        public void type(String contentType) {
            this.type = contentType;
        }

        @Override
        public String type() {
            return type;
        }
    }
}
