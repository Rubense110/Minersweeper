import com.minersweeper.javaservice.evaluation.ExperimentCancelledException;
import com.minersweeper.javaservice.evaluation.ExperimentExecutionRegistry;
import org.junit.Test;
import static com.minersweeper.javaservice.testing.TestThreads.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ExperimentExecutionRegistryTest {

    @Test
    public void cachedCancellationCheckObservesIndividualAndExperimentCancellation() throws Exception {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        ExperimentExecutionRegistry.CancellationCheck first = registry.cancellationCheck(" run ", " first ");
        ExperimentExecutionRegistry.CancellationCheck second = registry.cancellationCheck("run", "second");
        ExperimentExecutionRegistry.CancellationCheck other = registry.cancellationCheck("other", "first");
        ExperimentExecutionRegistry.CancellationCheck experimentOnly = registry.cancellationCheck("run", " ");

        assertFalse(first.isCancellationRequested());
        registry.requestCancelEvaluation("run", "first");
        assertTrue(first.isCancellationRequested());
        assertFalse(second.isCancellationRequested());
        assertFalse(other.isCancellationRequested());
        assertFalse(experimentOnly.isCancellationRequested());

        registry.requestCancel("run");
        assertTrue(second.isCancellationRequested());
        assertTrue(experimentOnly.isCancellationRequested());
        assertFalse(other.isCancellationRequested());
        registry.cleanupExperiment("run");
        assertFalse(first.isCancellationRequested());
        assertFalse(second.isCancellationRequested());
    }

    @Test
    public void cachedCancellationCheckSeesCancellationRequestedBeforeItsCreation() {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        registry.requestCancelEvaluation("run", "first");
        assertTrue(registry.cancellationCheck(" run ", " first ").isCancellationRequested());
        assertFalse(registry.cancellationCheck("run", null).isCancellationRequested());
        registry.requestCancel("run");
        assertTrue(registry.cancellationCheck("run", null).isCancellationRequested());
    }

    @Test
    public void cachedCancellationCheckObservesCancellationFromAnotherThread() throws Exception {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        ExperimentExecutionRegistry.CancellationCheck check = registry.cancellationCheck("run", "request");
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread polling = new Thread(() -> {
            try {
                assertFalse(check.isCancellationRequested());
                started.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!check.isCancellationRequested() && System.nanoTime() < deadline) Thread.yield();
                assertTrue(check.isCancellationRequested());
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        polling.start();
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            // The polling thread is deliberately not registered: observe the state
            // through the callback rather than through Thread.interrupt().
            registry.requestCancelEvaluation("run", "request");
        } finally {
            polling.join(3000L);
        }
        assertFalse(polling.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    @Test
    public void requestCancelMarksExperimentAsCancelled() {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();

        registry.requestCancel("run_cancel");

        assertTrue(registry.isCancellationRequested("run_cancel"));
        try {
            registry.throwIfCancellationRequested("run_cancel");
            fail("Expected ExperimentCancelledException");
        } catch (ExperimentCancelledException expected) {
            // expected
        }
    }

    @Test
    public void cleanupExperimentClearsCancelledState() throws Exception {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        registry.requestCancel("run_cleanup");

        registry.cleanupExperiment("run_cleanup");

        assertTrue(!registry.isCancellationRequested("run_cleanup"));
    }

    @Test
    public void onlyDirectRegistryRetainsClosedExperimentHistory() throws Exception {
        ExperimentExecutionRegistry direct = new ExperimentExecutionRegistry();
        ExperimentExecutionRegistry worker = ExperimentExecutionRegistry.forIsolatedWorker();
        for (ExperimentExecutionRegistry registry : new ExperimentExecutionRegistry[] {direct, worker}) {
            try (ExperimentExecutionRegistry.EvaluationLease ignored = registry.registerEvaluation("run", "evaluation")) {
                assertFalse(registry.terminationConfirmed("run", "evaluation"));
            }
            registry.cleanupExperiment("run");
        }
        assertTrue(direct.terminationConfirmed("run", "evaluation"));
        assertNull(worker.terminationConfirmed("run", "evaluation"));
    }

    @Test(timeout = 15000)
    public void cleanupExperimentWaitsForActiveEvaluations() throws Exception {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (RegisteredThread worker = new RegisteredThread(registry, "run_wait", "request", true)) {
            registry.requestCancel("run_wait");
            await(worker.interrupted);
            Thread cleanup = new Thread(() -> {
                try { registry.cleanupExperiment("run_wait"); }
                catch (Throwable error) { failure.set(error); }
            });
            cleanup.start();
            try {
                until(() -> cleanup.getState() == Thread.State.WAITING);
                assertTrue(registry.isCancellationRequested("run_wait"));
            } finally {
                worker.release.countDown();
                join(cleanup);
            }
            assertFalse(registry.isCancellationRequested("run_wait"));
            if (failure.get() != null) throw new AssertionError(failure.get());
        }
    }

    @Test(timeout = 15000)
    public void requestCancelInterruptsRegisteredThread() throws Exception {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        try (RegisteredThread worker = new RegisteredThread(registry, "run_interrupt", "request", false)) {
            registry.requestCancel("run_interrupt");
            await(worker.interrupted);
        }
    }

    @Test(timeout = 15000)
    public void requestCancelEvaluationInterruptsOnlyMatchingThread() throws Exception {
        ExperimentExecutionRegistry registry = new ExperimentExecutionRegistry();
        try (RegisteredThread first = new RegisteredThread(registry, "run_eval", "req_1", false);
             RegisteredThread second = new RegisteredThread(registry, "run_eval", "req_2", false)) {
            registry.requestCancelEvaluation("run_eval", "req_1");
            await(first.interrupted);
            assertTrue(second.thread.isAlive());
            assertTrue(second.interrupted.getCount() == 1);
            registry.requestCancel("run_eval");
            await(second.interrupted);
        }
    }

    private static final class RegisteredThread implements AutoCloseable {
        final CountDownLatch interrupted = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread thread;

        RegisteredThread(ExperimentExecutionRegistry registry, String experiment, String request,
                         boolean holdLeaseAfterInterrupt) throws Exception {
            CountDownLatch started = new CountDownLatch(1);
            thread = new Thread(() -> {
                try (ExperimentExecutionRegistry.EvaluationLease ignored = registry.registerEvaluation(experiment, request)) {
                    started.countDown();
                    try { await(release); }
                    catch (InterruptedException expected) {
                        interrupted.countDown();
                        if (holdLeaseAfterInterrupt) await(release);
                    }
                } catch (Throwable error) { failure.set(error); }
            }, "registered-evaluation-" + request);
            thread.start();
            await(started);
        }

        @Override public void close() throws Exception {
            release.countDown();
            join(thread);
            if (failure.get() != null) throw new AssertionError(failure.get());
        }
    }
}
