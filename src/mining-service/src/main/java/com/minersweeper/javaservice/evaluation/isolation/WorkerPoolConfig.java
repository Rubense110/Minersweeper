package com.minersweeper.javaservice.evaluation.isolation;

import static com.minersweeper.javaservice.evaluation.utils.TextUtils.envTrimmed;

/** All budgets belong to the mining service, not to callers or campaign clients. */
public final class WorkerPoolConfig {
    public final int workers, packedWorkers;
    public final long workerBudgetBytes;
    public final String heap;
    public final long evaluationMs, graceMs, startupMs, queueMs, killMs;
    public final String workerMain;
    public final String sizingProfile, sizingReason;
    public final boolean adaptiveHeap;
    public final int effectiveCpus;
    public final long effectiveMemoryBytes;
    public final long coordinatorHeapBytes, workerNativeReserveBytes, coordinatorNativeReserveBytes, processMarginBytes;
    public final long otherServicesReserveBytes;

    public WorkerPoolConfig(int workers, String heap, long evaluationMs, long graceMs,
                            long startupMs, long queueMs, long killMs, String workerMain) {
        this(workers, heap, evaluationMs, graceMs, startupMs, queueMs, killMs, workerMain,
            "manual", "manual overrides", ResourceSizing.detect().cpus, ResourceSizing.detect().memoryBytes,
            256L * ResourceSizing.MIB, ResourceSizing.GIB, 512L * ResourceSizing.MIB, 0, 0, false);
    }

    public WorkerPoolConfig(int workers, String heap, long evaluationMs, long graceMs,
                            long startupMs, long queueMs, long killMs, String workerMain,
                            String sizingProfile, String sizingReason, int effectiveCpus, long effectiveMemoryBytes,
                            long coordinatorHeapBytes, long workerNativeReserveBytes,
                            long coordinatorNativeReserveBytes, long processMarginBytes, long otherServicesReserveBytes, boolean adaptiveHeap) {
        this(workers, heap, evaluationMs, graceMs, startupMs, queueMs, killMs, workerMain,
            sizingProfile, sizingReason, effectiveCpus, effectiveMemoryBytes, coordinatorHeapBytes,
            workerNativeReserveBytes, coordinatorNativeReserveBytes, processMarginBytes,
            otherServicesReserveBytes, adaptiveHeap, workers);
    }

    public WorkerPoolConfig(int workers, String heap, long evaluationMs, long graceMs,
                            long startupMs, long queueMs, long killMs, String workerMain,
                            String sizingProfile, String sizingReason, int effectiveCpus, long effectiveMemoryBytes,
                            long coordinatorHeapBytes, long workerNativeReserveBytes,
                            long coordinatorNativeReserveBytes, long processMarginBytes, long otherServicesReserveBytes, boolean adaptiveHeap, int packedConcurrencyLimit) {
        this.workerBudgetBytes = effectiveMemoryBytes - coordinatorHeapBytes - coordinatorNativeReserveBytes
            - processMarginBytes - otherServicesReserveBytes;
        this.packedWorkers = adaptiveHeap ? ResourceSizing.packedWorkers(workers, effectiveCpus,
            packedConcurrencyLimit, workerBudgetBytes, workerNativeReserveBytes) : workers;
        if (workers < 1 || workers > 32 || evaluationMs <= 0 || graceMs < 0 || startupMs <= 0 || queueMs <= 0 || killMs <= 0)
            throw new IllegalArgumentException("Invalid process pool limits");
        parseMemory(heap);
        this.workers = workers; this.heap = heap; this.evaluationMs = evaluationMs;
        this.graceMs = graceMs; this.startupMs = startupMs; this.queueMs = queueMs;
        this.killMs = killMs; this.workerMain = workerMain;
        this.adaptiveHeap = adaptiveHeap;
        this.sizingProfile = sizingProfile; this.sizingReason = sizingReason;
        this.effectiveCpus = effectiveCpus; this.effectiveMemoryBytes = effectiveMemoryBytes;
        this.coordinatorHeapBytes = coordinatorHeapBytes; this.workerNativeReserveBytes = workerNativeReserveBytes;
        this.coordinatorNativeReserveBytes = coordinatorNativeReserveBytes; this.processMarginBytes = processMarginBytes;
        this.otherServicesReserveBytes = otherServicesReserveBytes;
    }

    public static WorkerPoolConfig fromEnvironment() {
        String workerCountSetting = envTrimmed("PROM_WORKER_COUNT", "1");
        String workerHeapSetting = envTrimmed("PROM_WORKER_XMX", "8g");
        ResourceSizing.Limits limits = ResourceSizing.detect();
        long coordinatorHeap = parseMemory(envTrimmed("PROM_COORDINATOR_XMX", "256m"));
        long workerNative = parseMemory(envTrimmed("PROM_WORKER_NATIVE_RESERVE", "1g"));
        long coordinatorNative = parseMemory(envTrimmed("PROM_COORDINATOR_NATIVE_RESERVE", "512m"));
        long otherServicesReserve = limits.memorySource.startsWith("/sys/fs/cgroup/")
            ? 0 : parseMemory(envTrimmed("PROM_OTHER_SERVICES_RESERVE", "2g"));
        boolean autoWorkers = "auto".equalsIgnoreCase(workerCountSetting);
        boolean autoHeap = "auto".equalsIgnoreCase(workerHeapSetting);
        ResourceSizing.Choice choice = null;
        int workerCount;
        String heap;
        if (autoWorkers || autoHeap) {
            choice = ResourceSizing.choose(limits, autoWorkers ? 0 : Integer.parseInt(workerCountSetting),
                autoHeap ? null : Long.valueOf(parseMemory(workerHeapSetting)), coordinatorHeap, workerNative,
                coordinatorNative, otherServicesReserve, integer("PROM_MAX_CONCURRENT_EVALUATIONS", 4));
            workerCount = choice.workers;
            heap = autoHeap ? choice.heap() : workerHeapSetting;
        } else {
            workerCount = Integer.parseInt(workerCountSetting);
            heap = workerHeapSetting;
        }
        String profile = choice == null ? "manual" : ResourceSizing.PROFILE;
        String reason = choice == null
            ? "manual overrides; worker, coordinator, shared-service and process reserves checked against effective memory limit"
            : choice.reason;
        long processMargin = 256L * ResourceSizing.MIB;
        int packedLimit = autoWorkers && autoHeap && ResourceSizing.PACKED_XES_ENABLED
            ? integer("PROM_MAX_CONCURRENT_EVALUATIONS", 4) : workerCount;
        WorkerPoolConfig config = new WorkerPoolConfig(workerCount, heap,
            seconds("PROM_EVALUATION_TIMEOUT_SECONDS", 300), seconds("PROM_CANCEL_GRACE_SECONDS", 10),
            seconds("PROM_WORKER_STARTUP_SECONDS", 120), seconds("PROM_WORKER_QUEUE_SECONDS", 30),
            seconds("PROM_WORKER_KILL_SECONDS", 10), IsolatedWorkerMain.class.getName(), profile, reason,
            limits.cpus, limits.memoryBytes, coordinatorHeap, workerNative, coordinatorNative,
            processMargin, otherServicesReserve, autoHeap, packedLimit);
        long budget = config.workers * (parseMemory(config.heap) + workerNative) + coordinatorHeap + coordinatorNative
            + otherServicesReserve + processMargin;
        if (config.effectiveMemoryBytes > 0 && budget > config.effectiveMemoryBytes)
            throw new IllegalArgumentException("Worker heaps + per-JVM native reserves + coordinator/shared-service reserves exceed "
                + "effective memory limit; reduce PROM_WORKER_COUNT or PROM_WORKER_XMX");
        return config;
    }

    public long httpTimeoutSeconds() {
        // Covers queued admission, cold start, a task, forced shutdown and replacement.
        return (queueMs + 3 * startupMs + evaluationMs + graceMs + killMs + 999) / 1000 + 15;
    }

    public static long parseMemory(String value) {
        String text = value.trim().toLowerCase(java.util.Locale.ROOT);
        long multiplier = 1;
        if (text.endsWith("g")) { multiplier = 1024L*1024*1024; text = text.substring(0,text.length()-1); }
        else if (text.endsWith("m")) { multiplier = 1024L*1024; text = text.substring(0,text.length()-1); }
        else if (text.endsWith("k")) { multiplier = 1024L; text = text.substring(0,text.length()-1); }
        long result = Math.multiplyExact(Long.parseLong(text), multiplier);
        if (result < 16L*1024*1024) throw new IllegalArgumentException("Worker heap/reserve must be at least 16 MiB");
        return result;
    }

    private static int integer(String name, int fallback) { return Integer.parseInt(envTrimmed(name, Integer.toString(fallback))); }
    private static long seconds(String name, int fallback) { return Math.multiplyExact(Long.parseLong(envTrimmed(name, Integer.toString(fallback))), 1000L); }
}
