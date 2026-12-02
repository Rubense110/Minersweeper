import com.minersweeper.javaservice.evaluation.io.LogLoader;
import com.minersweeper.javaservice.evaluation.ReproducibilityException;
import java.io.IOException;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.Test;
import static com.minersweeper.javaservice.testing.TestThreads.*;
import org.deckfour.xes.model.XLog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class LogLoaderCacheTest {

    @Test
    public void verifiedLogStaysBoundToItsBytesAcrossReplacementAndReload() throws Exception {
        Path root = Files.createTempDirectory("log-loader-verified");
        try {
            Path log = TestFixtures.createTinyLog(root, "sample.xes");
            Files.write(log, new byte[]{' ', '\n'}, StandardOpenOption.APPEND);
            StringBuilder digest = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(log))) {
                digest.append(String.format("%02x", value & 255));
            }
            String expected = digest.toString();
            LogLoader loader = new LogLoader(root);
            LogLoader.LogAccess original = loader.loadForExperiment("warm", "sample.xes", expected);
            assertFalse(original.cacheHit());
            assertEquals(loader.loadLog(log.toFile()).size(), original.log().size());

            Files.write(log, new byte[]{' '}, StandardOpenOption.APPEND);
            assertSame(original.log(), loader.loadForExperiment("warm", "sample.xes", expected).log());
            assertFalse(loader.loadForExperiment("warm", "sample.xes").cacheHit());
            try {
                loader.loadForExperiment("cold", "sample.xes", expected);
                org.junit.Assert.fail("Expected the replacement digest to be rejected");
            } catch (ReproducibilityException error) {
                assertEquals("REPRODUCIBILITY_XES_MISMATCH", error.code);
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void failedParseCanBeRetriedWithoutEvictingExperiment() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-retry");
        try {
            Path log = TestFixtures.createTinyLog(tempDir, "retry.xes");
            AtomicInteger calls = new AtomicInteger();
            LogLoader loader = new LogLoader(tempDir) {
                @Override public XLog loadLog(File file) throws Exception {
                    if (calls.incrementAndGet() == 1) throw new IOException("temporary read failure");
                    return super.loadLog(file);
                }
            };
            try { loader.loadForExperiment("retry", log.getFileName().toString()); org.junit.Assert.fail(); }
            catch (IOException expected) { }
            assertFalse(loader.loadForExperiment("retry", log.getFileName().toString()).cacheHit());
            assertTrue(loader.loadForExperiment("retry", log.getFileName().toString()).cacheHit());
            assertEquals(2, calls.get());
        } finally { deleteRecursively(tempDir); }
    }

    @Test
    public void sameExperimentAndPathHitsCacheOnSecondCall() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-cache-test");
        try {
            Path log = TestFixtures.createTinyLog(tempDir, "sample.xes");
            LogLoader loader = new LogLoader(tempDir);

            LogLoader.LogAccess first = loader.loadForExperiment("run_1", log.getFileName().toString());
            LogLoader.LogAccess second = loader.loadForExperiment("run_1", log.getFileName().toString());

            assertFalse(first.cacheHit());
            assertTrue(second.cacheHit());
            assertSame(first.log(), second.log());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    @Test
    public void sameExperimentWithDifferentPathReloadsLog() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-path-change-test");
        try {
            Path logA = TestFixtures.createTinyLog(tempDir, "a.xes");
            Path logB = TestFixtures.createTinyLog(tempDir, "b.xes");
            LogLoader loader = new LogLoader(tempDir);

            LogLoader.LogAccess first = loader.loadForExperiment("run_1", logA.getFileName().toString());
            LogLoader.LogAccess second = loader.loadForExperiment("run_1", logB.getFileName().toString());

            assertFalse(first.cacheHit());
            assertFalse(second.cacheHit());
            assertNotSame(first.log(), second.log());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    @Test
    public void evictExperimentForcesReload() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-evict-test");
        try {
            Path log = TestFixtures.createTinyLog(tempDir, "sample.xes");
            LogLoader loader = new LogLoader(tempDir);

            LogLoader.LogAccess first = loader.loadForExperiment("run_1", log.getFileName().toString());
            LogLoader.LogAccess second = loader.loadForExperiment("run_1", log.getFileName().toString());
            loader.evictExperiment("run_1");
            LogLoader.LogAccess third = loader.loadForExperiment("run_1", log.getFileName().toString());

            assertFalse(first.cacheHit());
            assertTrue(second.cacheHit());
            assertFalse(third.cacheHit());
            assertNotSame(second.log(), third.log());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    @Test
    public void secondExperimentEvictsFirstWhenCacheSizeIsOne() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-size-one-test");
        try {
            Path log = TestFixtures.createTinyLog(tempDir, "sample.xes");
            LogLoader loader = new LogLoader(tempDir);

            LogLoader.LogAccess firstRunFirstLoad = loader.loadForExperiment("run_1", log.getFileName().toString());
            LogLoader.LogAccess secondRunLoad = loader.loadForExperiment("run_2", log.getFileName().toString());
            LogLoader.LogAccess firstRunReload = loader.loadForExperiment("run_1", log.getFileName().toString());

            assertFalse(firstRunFirstLoad.cacheHit());
            assertFalse(secondRunLoad.cacheHit());
            assertFalse(firstRunReload.cacheHit());
            assertNotSame(firstRunFirstLoad.log(), firstRunReload.log());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    @Test(timeout = 15000)
    public void concurrentLoadsForSameExperimentShareSingleParse() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-concurrent-test");
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        Thread first = null, second = null;
        try {
            Path log = TestFixtures.createTinyLog(tempDir, "sample.xes");
            final CountDownLatch enteredLoad = new CountDownLatch(1);
            final AtomicInteger loadCalls = new AtomicInteger(0);

            LogLoader loader = new LogLoader(tempDir) {
                @Override
                public XLog loadLog(File file) throws Exception {
                    loadCalls.incrementAndGet();
                    enteredLoad.countDown();
                    await(releaseLoad);
                    return super.loadLog(file);
                }
            };

            final LogLoader.LogAccess[] results = new LogLoader.LogAccess[2];
            final Throwable[] failures = new Throwable[2];

            first = new Thread(() -> runLoad(loader, log, results, failures, 0));
            second = new Thread(() -> runLoad(loader, log, results, failures, 1));

            first.start();
            await(enteredLoad);
            second.start();
            Thread waiter = second;
            until(() -> waiter.getState() == Thread.State.WAITING);
            releaseLoad.countDown();
            join(first);
            join(second);
            assertNoFailure(failures[0]);
            assertNoFailure(failures[1]);

            assertEquals(1, loadCalls.get());
            assertSame(results[0].log(), results[1].log());
            assertFalse(results[0].cacheHit() && results[1].cacheHit());
            assertTrue(results[0].cacheHit() || results[1].cacheHit());
        } finally {
            releaseLoad.countDown();
            if (first != null) join(first);
            if (second != null) join(second);
            deleteRecursively(tempDir);
        }
    }

    @Test(timeout = 10000)
    public void evictionDuringLoadStillPublishesTheCompletedLog() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-evict-loading");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        XLog[] parsed = new XLog[2];
        LogLoader loader = blockingFirstLoad(tempDir, entered, release, calls, parsed);
        LogLoader.LogAccess[] results = new LogLoader.LogAccess[1];
        Throwable[] failures = new Throwable[1];
        Path log = TestFixtures.createTinyLog(tempDir, "sample.xes");
        Thread worker = new Thread(() -> runLoad(loader, log, results, failures, 0));
        try {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            loader.evictExperiment("run_1");
            release.countDown();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertNoFailure(failures[0]);

            LogLoader.LogAccess cached = loader.loadForExperiment("run_1", log.getFileName().toString());
            assertFalse(results[0].cacheHit());
            assertTrue(cached.cacheHit());
            assertSame(results[0].log(), cached.log());
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            worker.join(5000);
            deleteRecursively(tempDir);
        }
    }

    @Test(timeout = 10000)
    public void olderParseUsesTheReplacementCachedLogAfterEviction() throws Exception {
        Path tempDir = Files.createTempDirectory("log-loader-replaced-loading");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        XLog[] parsed = new XLog[2];
        LogLoader loader = blockingFirstLoad(tempDir, entered, release, calls, parsed);
        LogLoader.LogAccess[] results = new LogLoader.LogAccess[1];
        Throwable[] failures = new Throwable[1];
        Path log = TestFixtures.createTinyLog(tempDir, "sample.xes");
        Thread worker = new Thread(() -> runLoad(loader, log, results, failures, 0));
        try {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            loader.evictExperiment("run_1");
            LogLoader.LogAccess replacement = loader.loadForExperiment("run_1", log.getFileName().toString());
            release.countDown();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertNoFailure(failures[0]);

            assertFalse(replacement.cacheHit());
            assertFalse(results[0].cacheHit());
            assertNotSame(parsed[0], replacement.log());
            assertSame(replacement.log(), results[0].log());
            assertSame(replacement.log(), loader.loadForExperiment("run_1", log.getFileName().toString()).log());
            assertEquals(2, calls.get());
        } finally {
            release.countDown();
            worker.join(5000);
            deleteRecursively(tempDir);
        }
    }

    private static LogLoader blockingFirstLoad(Path root, CountDownLatch entered, CountDownLatch release,
        AtomicInteger calls, XLog[] parsed) {
        return new LogLoader(root) {
            @Override public XLog loadLog(File file) throws Exception {
                int index = calls.getAndIncrement();
                if (index == 0) {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("load was not released");
                }
                parsed[index] = super.loadLog(file);
                return parsed[index];
            }
        };
    }

    private static void runLoad(
        LogLoader loader,
        Path log,
        LogLoader.LogAccess[] results,
        Throwable[] failures,
        int index
    ) {
        try {
            results[index] = loader.loadForExperiment("run_1", log.getFileName().toString());
        } catch (Throwable error) {
            failures[index] = error;
        }
    }

    private static void assertNoFailure(Throwable failure) throws Exception {
        if (failure == null) {
            return;
        }
        if (failure instanceof Exception) {
            throw (Exception) failure;
        }
        throw new RuntimeException(failure);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(path)) {
            stream.sorted((a, b) -> b.compareTo(a))
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
        }
    }
}
