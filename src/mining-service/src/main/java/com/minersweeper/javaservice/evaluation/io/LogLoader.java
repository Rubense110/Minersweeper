package com.minersweeper.javaservice.evaluation.io;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import com.minersweeper.javaservice.evaluation.conformance.LogReplayStatistics;
import com.minersweeper.javaservice.evaluation.ReproducibilityException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.deckfour.xes.model.XLog;

public class LogLoader {
    private static final String LOG_CACHE_SIZE_ENV = "PROM_LOG_CACHE_MAX_EXPERIMENTS";
    private static final int DEFAULT_LOG_CACHE_SIZE = 1;

    private final Path logsRoot;
    private final boolean packed;
    private final int maxCachedExperiments;
    private final Map<String, CachedLog> logsByExperiment = new LinkedHashMap<String, CachedLog>(16, 0.75f, true);
    private final Map<String, LoadingLog> loadingByExperiment = new LinkedHashMap<String, LoadingLog>();

    public LogLoader(Path logsRoot) {
        this(logsRoot, !"false".equalsIgnoreCase(System.getenv("PROM_PACKED_XES_ENABLED")));
    }

    public LogLoader(Path logsRoot, boolean packed) {
        this.packed = packed;
        this.logsRoot = logsRoot == null ? Paths.get(".") : logsRoot;
        this.maxCachedExperiments = parsePositiveIntEnv(LOG_CACHE_SIZE_ENV, DEFAULT_LOG_CACHE_SIZE);
    }

    public Path resolveLogPath(String rawPath) {
        Path provided = Paths.get(rawPath == null ? "" : rawPath).normalize();
        if (provided.isAbsolute()) {
            return provided;
        }
        return logsRoot.resolve(provided).normalize();
    }

    public XLog loadLog(File file) throws Exception {
        if (!file.exists()) {
            throw new IllegalArgumentException("log not found: " + file.getAbsolutePath());
        }

        return packed ? PackedXes.open(file.toPath(), null) : firstLog(new FastXesXmlParser().parse(file));
    }

    private static XLog loadVerifiedLog(Path path, String expectedSha256) throws Exception {
        return loadVerifiedLog(path, expectedSha256, new FastXesXmlParser());
    }

    static XLog loadVerifiedLog(Path path, String expectedSha256, FastXesXmlParser parser) throws Exception {
        if (!parser.canParse(path.toFile())) {
            throw new IllegalArgumentException("Parser cannot handle this file!");
        }
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream source = new DigestInputStream(new FileInputStream(path.toFile()), sha256)) {
            InputStream parserInput = new FilterInputStream(source) {
                @Override public void close() {
                    // OpenXES owns its buffers. This method owns the underlying source.
                }

                @Override public long skip(long bytes) throws IOException {
                    return bytes <= 0 ? 0 : Math.max(0, read(new byte[(int) Math.min(bytes, 8192)]));
                }
            };
            List<XLog> logs = null;
            Exception parseError = null;
            try {
                logs = parser.parse(parserInput);
            } catch (Exception error) {
                parseError = error;
            }
            byte[] remaining = new byte[8192];
            while (source.read(remaining) != -1) {
                // Include any bytes OpenXES did not consume.
            }
            StringBuilder actualSha256 = new StringBuilder(64);
            for (byte value : sha256.digest()) actualSha256.append(String.format("%02x", value & 255));
            if (!expectedSha256.contentEquals(actualSha256)) {
                throw new ReproducibilityException("REPRODUCIBILITY_XES_MISMATCH");
            }
            if (parseError != null) throw parseError;
            return firstLog(logs);
        } catch (IOException error) {
            ReproducibilityException failure = new ReproducibilityException("REPRODUCIBILITY_XES_UNREADABLE");
            failure.initCause(error);
            throw failure;
        }
    }

    private static XLog firstLog(List<XLog> logs) {
        if (logs == null || logs.isEmpty()) {
            throw new IllegalStateException("XES parser returned empty log list");
        }
        return logs.get(0);
    }

    public LogAccess loadForExperiment(String experimentId, String rawPath) throws Exception {
        return loadForExperiment(experimentId, rawPath, null);
    }

    public LogAccess loadForExperiment(String experimentId, String rawPath, String expectedSha256) throws Exception {
        Path resolvedPath = resolveLogPath(rawPath).toAbsolutePath().normalize();
        String key = normalizeExperimentId(experimentId);
        LoadingLog loading = null;
        boolean shouldRun = false;

        synchronized (this) {
            CachedLog cached = logsByExperiment.get(key);
            if (cached != null && cached.matches(resolvedPath, expectedSha256)) {
                return LogAccess.hit(cached.log, resolvedPath);
            }
            loading = loadingByExperiment.get(key);
            if (loading == null || !loading.matches(resolvedPath, expectedSha256)) {
                loading = new LoadingLog(
                    resolvedPath,
                    expectedSha256,
                    new FutureTask<XLog>(() -> expectedSha256 == null ? loadLog(resolvedPath.toFile())
                        : packed
                        ? PackedXes.open(resolvedPath, expectedSha256)
                        : loadVerifiedLog(resolvedPath, expectedSha256))
                );
                loadingByExperiment.put(key, loading);
                shouldRun = true;
            }
        }

        if (shouldRun) {
            loading.task.run();
        }

        XLog loaded;
        try {
            loaded = loading.task.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw error;
        } catch (ExecutionException error) {
            synchronized (this) {
                if (loadingByExperiment.get(key) == loading) loadingByExperiment.remove(key);
            }
            Throwable cause = error.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new RuntimeException(cause);
        }

        synchronized (this) {
            try {
                CachedLog cached = logsByExperiment.get(key);
                if (cached != null && cached.matches(resolvedPath, expectedSha256)) {
                    // A waiter can publish first; the thread that parsed still reports a miss.
                    return shouldRun ? LogAccess.miss(cached.log, resolvedPath) : LogAccess.hit(cached.log, resolvedPath);
                }
                // The monitor keeps the cache unchanged since the lookup above.
                // A completed parse is still published if its loading entry was evicted or replaced.
                logsByExperiment.put(key, new CachedLog(resolvedPath, expectedSha256, loaded));
                trimToMaxSize();
                return shouldRun ? LogAccess.miss(loaded, resolvedPath) : LogAccess.hit(loaded, resolvedPath);
            } finally {
                if (loadingByExperiment.get(key) == loading) {
                    loadingByExperiment.remove(key);
                }
            }
        }
    }

    public synchronized void evictExperiment(String experimentId) {
        String normalized = normalizeExperimentId(experimentId);
        CachedLog evicted = logsByExperiment.remove(normalized);
        if (evicted != null) LogReplayStatistics.evict(evicted.log);
        loadingByExperiment.remove(normalized);
    }

    private void trimToMaxSize() {
        while (logsByExperiment.size() > maxCachedExperiments) {
            Iterator<Map.Entry<String, CachedLog>> iterator = logsByExperiment.entrySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            CachedLog evicted = iterator.next().getValue();
            iterator.remove();
            LogReplayStatistics.evict(evicted.log);
        }
    }

    private static String normalizeExperimentId(String experimentId) {
        String normalized = experimentId == null ? "" : experimentId.trim();
        return normalized.isEmpty() ? "__default__" : normalized;
    }

    private static int parsePositiveIntEnv(String key, int fallback) {
        String raw = System.getenv(key);
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static final class CachedLog {
        private final Path path;
        private final String expectedSha256;
        private final XLog log;

        private CachedLog(Path path, String expectedSha256, XLog log) {
            this.path = path;
            this.expectedSha256 = expectedSha256;
            this.log = log;
        }

        private boolean matches(Path path, String expectedSha256) {
            return this.path.equals(path) && Objects.equals(this.expectedSha256, expectedSha256);
        }
    }

    private static final class LoadingLog {
        private final Path path;
        private final String expectedSha256;
        private final FutureTask<XLog> task;

        private LoadingLog(Path path, String expectedSha256, FutureTask<XLog> task) {
            this.path = path;
            this.expectedSha256 = expectedSha256;
            this.task = task;
        }

        private boolean matches(Path path, String expectedSha256) {
            return this.path.equals(path) && Objects.equals(this.expectedSha256, expectedSha256);
        }
    }

    public static final class LogAccess {
        private final XLog log;
        private final Path path;
        private final boolean cacheHit;

        private LogAccess(XLog log, Path path, boolean cacheHit) {
            this.log = log;
            this.path = path;
            this.cacheHit = cacheHit;
        }

        public XLog log() {
            return log;
        }

        public Path path() {
            return path;
        }

        public boolean cacheHit() {
            return cacheHit;
        }

        private static LogAccess hit(XLog log, Path path) {
            return new LogAccess(log, path, true);
        }

        private static LogAccess miss(XLog log, Path path) {
            return new LogAccess(log, path, false);
        }
    }
}
