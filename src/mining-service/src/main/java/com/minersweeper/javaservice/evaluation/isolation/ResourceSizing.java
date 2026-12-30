package com.minersweeper.javaservice.evaluation.isolation;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.lang.management.ManagementFactory;

/** Reads the effective Linux container budget and provides a deliberately conservative sizing rule. */
public final class ResourceSizing {
    public static final long MIB = 1024L * 1024L;
    public static final long GIB = 1024L * MIB;
    public static final boolean PACKED_XES_ENABLED =
        !"false".equalsIgnoreCase(System.getenv("PROM_PACKED_XES_ENABLED"));
    public static final long PACKED_HEAP = 1536L * MIB;
    public static final String PROFILE = "bounded-adaptive-pool-v2";

    public static final class Limits {
        public final int cpus;
        public final long memoryBytes;
        public final String cpuSource;
        public final String memorySource;

        public Limits(int cpus, long memoryBytes, String cpuSource, String memorySource) {
            this.cpus = Math.max(1, cpus);
            this.memoryBytes = memoryBytes;
            this.cpuSource = cpuSource;
            this.memorySource = memorySource;
        }
    }

    public static final class Choice {
        public final int workers;
        public final long heapBytes;
        public final String reason;
        Choice(int workers, long heapBytes, String reason) {
            this.workers = workers;
            this.heapBytes = heapBytes;
            this.reason = reason;
        }
        public String heap() { return Math.max(1, heapBytes / MIB) + "m"; }
    }

    private ResourceSizing() { }

    public static Limits detect() {
        int cpus = Runtime.getRuntime().availableProcessors();
        String cpuSource = "JVM availableProcessors";
        int cpuset = countCpuSet(read("/sys/fs/cgroup/cpuset.cpus.effective"));
        if (cpuset <= 0) cpuset = countCpuSet(read("/sys/fs/cgroup/cpuset/cpuset.cpus"));
        if (cpuset > 0) { cpus = Math.min(cpus, cpuset); cpuSource = "cgroup cpuset.cpus.effective"; }
        String[] quotas = read("/sys/fs/cgroup/cpu.max").split("\\s+");
        if (quotas.length == 2 && !"max".equals(quotas[0])) {
            try {
                long quota = Long.parseLong(quotas[0]), period = Long.parseLong(quotas[1]);
                if (quota > 0 && period > 0) {
                    int quotaCpus = (int)Math.max(1, quota / period);
                    if (quotaCpus < cpus) { cpus = quotaCpus; cpuSource = "cgroup v2 cpu.max"; }
                }
            } catch (RuntimeException ignored) { }
        } else {
            try {
                long quota = Long.parseLong(read("/sys/fs/cgroup/cpu/cpu.cfs_quota_us"));
                long period = Long.parseLong(read("/sys/fs/cgroup/cpu/cpu.cfs_period_us"));
                if (quota > 0 && period > 0) {
                    int quotaCpus = (int)Math.max(1, quota / period);
                    if (quotaCpus < cpus) { cpus = quotaCpus; cpuSource = "cgroup v1 CPU quota"; }
                }
            } catch (RuntimeException ignored) { }
        }

        long memory = ((com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean()).getTotalPhysicalMemorySize();
        String memorySource = "physical memory";
        if (memory <= 0) { memory = 2L * GIB; memorySource = "conservative 2 GiB fallback"; }
        for (String file : new String[]{"/sys/fs/cgroup/memory.max", "/sys/fs/cgroup/memory/memory.limit_in_bytes"}) {
            try {
                String value = read(file);
                if (!value.isEmpty() && !"max".equals(value)) {
                    long candidate = Long.parseLong(value);
                    if (candidate > 0 && candidate < (1L << 60)) {
                        // Container-aware JVMs may already report this cgroup limit.
                        if (candidate <= memory) {
                            memory = candidate;
                            memorySource = file;
                        }
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        return new Limits(cpus, memory, cpuSource, memorySource);
    }

    public static Choice choose(Limits limits, int requestedWorkers, Long requestedHeapBytes,
                         long coordinatorHeapBytes, long workerNativeBytes,
                         long coordinatorNativeBytes, long otherServicesReserveBytes,
                         int concurrentEvaluationLimit) {
        final long processMargin = 256L * MIB;
        long available = limits.memoryBytes - coordinatorHeapBytes - coordinatorNativeBytes - otherServicesReserveBytes - processMargin;
        if (available < 0) throw new IllegalArgumentException("Insufficient memory: detected "
            + limits.memoryBytes / MIB + " MiB; coordinator, other-service reserve and process margin require "
            + (coordinatorHeapBytes + coordinatorNativeBytes + otherServicesReserveBytes + processMargin) / MIB + " MiB");

        // Keep capacity for coordinator, optimizer, GC and scheduling contention.
        int cpuWorkers = Math.max(1, limits.cpus / 2);
        int workers = requestedWorkers > 0 ? requestedWorkers : Math.min(Math.min(cpuWorkers, 32), Math.max(1, concurrentEvaluationLimit));
        if (requestedWorkers <= 0 && requestedHeapBytes != null) {
            workers = Math.min(workers, (int)(available / (requestedHeapBytes + workerNativeBytes)));
        } else if (requestedWorkers <= 0) {
            // Reserve room for heavy logs before increasing concurrency.
            workers = (int)Math.min(workers, Math.max(1L, available / (3L * GIB + workerNativeBytes)));
        }
        if (workers < 1) throw new IllegalArgumentException("Insufficient memory for one worker: detected "
            + limits.memoryBytes / MIB + " MiB; minimum required "
            + (coordinatorHeapBytes + coordinatorNativeBytes + processMargin + workerNativeBytes +
                otherServicesReserveBytes + (requestedHeapBytes == null ? 256L * MIB : requestedHeapBytes)) / MIB + " MiB");

        long heap = requestedHeapBytes == null ? available / workers - workerNativeBytes : requestedHeapBytes;
        if (heap < 256L * MIB) throw new IllegalArgumentException("Insufficient memory for a 256 MiB worker heap: detected "
            + limits.memoryBytes / MIB + " MiB; minimum required "
            + (coordinatorHeapBytes + coordinatorNativeBytes + otherServicesReserveBytes + processMargin + workerNativeBytes + 256L * MIB) / MIB + " MiB");
        if (workers * (heap + workerNativeBytes) > available)
            throw new IllegalArgumentException("Worker heaps and native reserves exceed the effective memory limit");

        String reason = "workers=" + workers + " limited by "
            + (requestedWorkers > 0 ? "manual override" : (workers == cpuWorkers ? "CPU headroom" : "memory or concurrent-evaluation limit"))
            + "; heap=" + (heap / MIB) + " MiB " + (requestedHeapBytes != null ? "manual override" : "adaptive per-slot heap ceiling")
            + "; reserved coordinator heap=" + (coordinatorHeapBytes / MIB) + " MiB, coordinator native="
            + (coordinatorNativeBytes / MIB) + " MiB, worker native=" + (workerNativeBytes / MIB)
            + " MiB each, other services=" + (otherServicesReserveBytes / MIB) + " MiB, process margin="
            + (processMargin / MIB) + " MiB; CPU source=" + limits.cpuSource
            + "; memory source=" + limits.memorySource;
        return new Choice(workers, heap, reason);
    }

    // Retain at least 640 MiB of the default 1 GiB reserve per JVM. Only
    // the mapped page cache is shared, and larger custom reserves stay intact.
    public static long sharedCache(long nativeBytes) {
        return Math.min(384L * MIB, Math.max(0, nativeBytes - 640L * MIB));
    }

    public static long poolBytes(int packed, int full, long fullHeap, long nativeBytes) {
        long shared = packed == 0 ? 0 : sharedCache(nativeBytes);
        return shared + packed * (PACKED_HEAP + nativeBytes - shared) + full * (fullHeap + nativeBytes);
    }

    public static int packedWorkers(int legacyWorkers, int cpus, int concurrentLimit,
                                    long available, long nativeBytes) {
        long shared = sharedCache(nativeBytes);
        long slots = (available - shared) / (PACKED_HEAP + nativeBytes - shared);
        int cap = Math.min(32, Math.min(cpus / 2, concurrentLimit));
        return Math.max(legacyWorkers, (int)Math.min(cap, slots));
    }

    private static String read(String name) {
        try { return new String(Files.readAllBytes(Paths.get(name)), StandardCharsets.UTF_8).trim(); }
        catch (Exception ignored) { return ""; }
    }

    private static int countCpuSet(String value) {
        if (value == null || value.trim().isEmpty()) return 0;
        int total = 0;
        try {
            for (String part : value.trim().split(",")) {
                String[] range = part.split("-");
                int first = Integer.parseInt(range[0]);
                int last = range.length == 1 ? first : Integer.parseInt(range[1]);
                total += Math.max(0, last - first + 1);
            }
        } catch (RuntimeException error) { return 0; }
        return total;
    }
}
