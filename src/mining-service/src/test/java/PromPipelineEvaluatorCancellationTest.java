import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.minersweeper.javaservice.artifacts.ArtifactStore;
import com.minersweeper.javaservice.evaluation.ExperimentCancelledException;
import com.minersweeper.javaservice.evaluation.ExperimentExecutionRegistry;
import com.minersweeper.javaservice.evaluation.PromPipelineEvaluator;
import java.lang.reflect.Method;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

public class PromPipelineEvaluatorCancellationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void normalizeCancellationFailureMapsInterruptedErrorsToCancelled() throws Exception {
        Path tmp = temporary.newFolder().toPath();
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        PromPipelineEvaluator evaluator = new PromPipelineEvaluator(new ArtifactStore(tmp.toString()), tmp, registry);
        Method method = PromPipelineEvaluator.class.getDeclaredMethod(
            "normalizeCancellationFailure",
            String.class,
            String.class,
            Exception.class
        );
        method.setAccessible(true);

        registry.requestCancel("run_cancelled");
        Thread.currentThread().interrupt();

        Exception normalized = (Exception) method.invoke(
            evaluator,
            "run_cancelled",
            "req_1",
            new ClosedByInterruptException()
        );

        assertTrue(normalized instanceof ExperimentCancelledException);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    public void normalizeCancellationFailurePreservesRegularErrors() throws Exception {
        Path tmp = temporary.newFolder().toPath();
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        PromPipelineEvaluator evaluator = new PromPipelineEvaluator(new ArtifactStore(tmp.toString()), tmp, registry);
        Method method = PromPipelineEvaluator.class.getDeclaredMethod(
            "normalizeCancellationFailure",
            String.class,
            String.class,
            Exception.class
        );
        method.setAccessible(true);

        IllegalStateException error = new IllegalStateException("boom");
        Exception normalized = (Exception) method.invoke(evaluator, "run_regular", "req_1", error);

        assertSame(error, normalized);
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
