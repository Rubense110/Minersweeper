package com.minersweeper.javaservice.evaluation.io;

/** Allocation-free access. Indices are zero-based, activity IDs follow first occurrence. */
public interface PackedLogAccess {
    int traceCount();
    int eventCount(int trace);
    int activityCount();
    String activityName(int activityId);
    /** Returns -1 for a missing concept:name. */
    int eventActivityId(int trace, int event);
    /** Extension to use when replacing concept:name, which may be unqualified. */
    org.deckfour.xes.extension.XExtension eventConceptExtension(int trace, int event);
    int lifecycleNameCount();
    String lifecycleName(int id);
    /** Raw lifecycle text ID, or -1 when absent. */
    int eventLifecycleNameId(int trace, int event);
    /** XLifecycleExtension.StandardModel ordinal, or -1 for a missing transition. */
    int eventLifecycleOrdinal(int trace, int event);
}
