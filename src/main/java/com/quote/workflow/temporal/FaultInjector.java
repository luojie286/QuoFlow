package com.quote.workflow.temporal;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic test-only fault injection hook.
 * Disabled by default; tests must explicitly arm faults and call {@link #reset()} in @AfterEach.
 */
public final class FaultInjector {

    private static final Set<String> CRASH_AFTER_INGEST_COMMIT_ONCE = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger CRASH_TRIGGERED_COUNT = new AtomicInteger(0);

    private FaultInjector() {}

    public static void armCrashAfterIngestCommitOnce(String jobId) {
        if (jobId != null && !jobId.isBlank()) {
            CRASH_AFTER_INGEST_COMMIT_ONCE.add(jobId);
        }
    }

    public static void afterIngestCommit(String jobId) {
        if (jobId != null && CRASH_AFTER_INGEST_COMMIT_ONCE.remove(jobId)) {
            CRASH_TRIGGERED_COUNT.incrementAndGet();
            throw new RuntimeException("Simulated crash after SQLite commit for job " + jobId);
        }
    }

    public static int getCrashTriggeredCount() {
        return CRASH_TRIGGERED_COUNT.get();
    }

    public static void reset() {
        CRASH_AFTER_INGEST_COMMIT_ONCE.clear();
        CRASH_TRIGGERED_COUNT.set(0);
    }
}
