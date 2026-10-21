package com.minersweeper.javaservice.testing;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

/** Bounded synchronization: assert the state under test before releasing a race. */
public final class TestThreads {
    private TestThreads() {}

    public static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue("Timed out waiting for test participant", latch.await(5, TimeUnit.SECONDS));
    }

    public static void until(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue("Test participant never reached the required state", condition.getAsBoolean());
    }

    public static void join(Thread thread) throws InterruptedException {
        thread.join(5000);
        assertFalse("Test thread did not terminate: " + thread.getName(), thread.isAlive());
    }
}
