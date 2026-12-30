package com.minersweeper.javaservice.evaluation.io;

/** Allocation-free access. Indices are zero-based, activity IDs follow first occurrence. */
public interface PackedLogAccess {
    int traceCount();
    int eventCount(int trace);
    int activityCount();
    String activityName(int activityId);
    /** Returns -1 for a missing concept:name. */
    int eventActivityId(int trace, int event);
    /** XLifecycleExtension.StandardModel ordinal, or -1 for a missing transition. */
    int eventLifecycleOrdinal(int trace, int event);
}
