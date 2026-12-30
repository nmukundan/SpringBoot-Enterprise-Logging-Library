package com.enterprise.logging.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CustomMDCTest {

    @BeforeEach
    void beforeTest() {
        CustomMDC.clear();
    }

    @AfterEach
    void afterTest() {
        CustomMDC.clear();
    }

    @Test
    void supportsPutGetOverwriteRemoveAndClear() {
        assertTrue(CustomMDC.snapshot().isEmpty());
        assertNull(CustomMDC.get("requestId"));
        CustomMDC.put("requestId", "REQ-1");
        CustomMDC.put("requestId", "REQ-2");
        CustomMDC.put("correlationId", "CORR-2");

        assertEquals("REQ-2", CustomMDC.get("requestId"));
        CustomMDC.remove("requestId");
        CustomMDC.remove("absent");
        assertEquals(Map.of("correlationId", "CORR-2"), CustomMDC.snapshot());
        CustomMDC.remove("correlationId");
        assertTrue(CustomMDC.snapshot().isEmpty());

        CustomMDC.put("requestId", "REQ-3");
        CustomMDC.clear();
        assertTrue(CustomMDC.snapshot().isEmpty());
    }

    @Test
    void defensivelyCopiesExternalMapAndReturnsStableImmutableSnapshots() {
        Map<String, String> supplied = new HashMap<>(Map.of("requestId", "REQ-1"));
        CustomMDC.setContextMap(supplied);
        Map<String, String> before = CustomMDC.snapshot();

        supplied.put("requestId", "external-change");
        CustomMDC.put("requestId", "REQ-2");
        CustomMDC.clear();

        assertEquals(Map.of("requestId", "REQ-1"), before);
        assertThrows(UnsupportedOperationException.class, () -> before.put("newKey", "value"));
        assertTrue(CustomMDC.snapshot().isEmpty());
    }

    @Test
    void rejectsInvalidInputsWithoutChangingCurrentContext() {
        CustomMDC.put("requestId", "REQ-1");

        assertThrows(NullPointerException.class, () -> CustomMDC.put(null, "value"));
        assertThrows(IllegalArgumentException.class, () -> CustomMDC.put(" ", "value"));
        assertThrows(NullPointerException.class, () -> CustomMDC.put("key", null));
        assertThrows(NullPointerException.class, () -> CustomMDC.get(null));
        assertThrows(IllegalArgumentException.class, () -> CustomMDC.remove(""));
        assertThrows(NullPointerException.class, () -> CustomMDC.setContextMap(null));
        assertThrows(IllegalArgumentException.class,
                () -> CustomMDC.withContext(Map.of(" ", "value")));
        assertThrows(NullPointerException.class, () -> CustomMDC.wrap(null));
        assertThrows(NullPointerException.class, () -> CustomMDC.wrapCallable(null));
        assertThrows(NullPointerException.class, () -> CustomMDC.contextualExecutor(null));

        assertEquals(Map.of("requestId", "REQ-1"), CustomMDC.snapshot());
    }

    @Test
    void nestedScopesOverrideAndRestorePreviousContext() {
        CustomMDC.put("outer", "value");

        try (CustomMDC.Scope request = CustomMDC.withContext(Map.of(
                "requestId", "REQ-1", "correlationId", "CORR-1"))) {
            assertNull(CustomMDC.get("outer"));
            try (CustomMDC.Scope nested = CustomMDC.withValue("requestId", "REQ-2")) {
                assertEquals("REQ-2", CustomMDC.get("requestId"));
                assertEquals("CORR-1", CustomMDC.get("correlationId"));
                CustomMDC.put("temporary", "value");
            }

            assertEquals(Map.of("requestId", "REQ-1", "correlationId", "CORR-1"),
                    CustomMDC.snapshot());
        }

        assertEquals(Map.of("outer", "value"), CustomMDC.snapshot());
    }

    @Test
    void scopeRestoresContextEvenWhenBusinessCodeThrows() {
        CustomMDC.put("outer", "value");
        assertThrows(IllegalStateException.class, () -> {
            try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of("requestId", "REQ-1"))) {
                CustomMDC.put("temporary", "value");
                throw new IllegalStateException("business failure");
            }
        });
        assertEquals(Map.of("outer", "value"), CustomMDC.snapshot());
    }

    @Test
    void simultaneousThreadsHaveIndependentContext() throws Exception {
        CustomMDC.put("requestId", "parent");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            Future<Map<String, String>> first = pool.submit(request("REQ-1", barrier));
            Future<Map<String, String>> second = pool.submit(request("REQ-2", barrier));

            assertEquals(Map.of("requestId", "REQ-1"), first.get(10, TimeUnit.SECONDS));
            assertEquals(Map.of("requestId", "REQ-2"), second.get(10, TimeUnit.SECONDS));
            assertEquals("parent", CustomMDC.get("requestId"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ordinaryExecutorSubmissionDoesNotInheritParentContext() throws Exception {
        CustomMDC.put("requestId", "parent");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            assertTrue(workerSnapshot(pool).isEmpty());
            assertEquals("parent", CustomMDC.get("requestId"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void runnableCapturesAtWrapTimeAndRestoresReusedWorkersOwnContext() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            pool.submit(() -> CustomMDC.put("workerKey", "original")).get(5, TimeUnit.SECONDS);
            CustomMDC.put("requestId", "REQ-1");
            AtomicReference<Map<String, String>> seen = new AtomicReference<>();

            Runnable wrapped = CustomMDC.wrap(() -> {
                seen.set(CustomMDC.snapshot());
                CustomMDC.put("requestId", "worker-change");
            });
            CustomMDC.put("requestId", "REQ-2");
            pool.submit(wrapped).get(5, TimeUnit.SECONDS);

            assertEquals(Map.of("requestId", "REQ-1"), seen.get());
            assertEquals(Map.of("workerKey", "original"), workerSnapshot(pool));
            assertEquals("REQ-2", CustomMDC.get("requestId"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void callableReturnsResultAndRestoresWorkerContextOnException() throws Exception {
        CustomMDC.put("correlationId", "CORR-1");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Callable<String> task = CustomMDC.wrapCallable(() -> CustomMDC.get("correlationId"));
            assertEquals("CORR-1", pool.submit(task).get(5, TimeUnit.SECONDS));
            assertTrue(workerSnapshot(pool).isEmpty());

            Future<?> failing = pool.submit(CustomMDC.wrapCallable(() -> {
                assertEquals("CORR-1", CustomMDC.get("correlationId"));
                CustomMDC.put("temporary", "worker-value");
                throw new IllegalStateException("task failure");
            }));
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> failing.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertTrue(workerSnapshot(pool).isEmpty());
            assertEquals(Map.of("correlationId", "CORR-1"), CustomMDC.snapshot());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void executorDecoratorCapturesEachSubmissionIncludingEmptyContext() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Executor contextual = CustomMDC.contextualExecutor(pool);
            // Store a baseline on the worker to prove a request map replaces,
            // rather than merges with, the worker's prior state.
            pool.submit(() -> CustomMDC.put("workerKey", "baseline")).get(5, TimeUnit.SECONDS);

            CustomMDC.put("requestId", "REQ-1");
            assertEquals(Map.of("requestId", "REQ-1"),
                    CompletableFuture.supplyAsync(CustomMDC::snapshot, contextual).get(5, TimeUnit.SECONDS));
            CustomMDC.put("requestId", "REQ-2");
            assertEquals(Map.of("requestId", "REQ-2"),
                    CompletableFuture.supplyAsync(CustomMDC::snapshot, contextual).get(5, TimeUnit.SECONDS));
            CustomMDC.clear();
            assertTrue(CompletableFuture.supplyAsync(CustomMDC::snapshot, contextual)
                    .get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(Map.of("workerKey", "baseline"), workerSnapshot(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void scopeMustCloseOnOwningThreadAndRepeatedCloseIsHarmless() throws Exception {
        CustomMDC.put("requestId", "outer");
        CustomMDC.Scope scope = CustomMDC.withValue("requestId", "inner");
        ExecutorService pool = Executors.newSingleThreadExecutor();

        try {
            Future<?> attemptedClose = pool.submit(scope::close);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> attemptedClose.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals("inner", CustomMDC.get("requestId"));

            scope.close();
            CustomMDC.put("requestId", "new-value");
            scope.close();
            assertEquals("new-value", CustomMDC.get("requestId"));
        } finally {
            scope.close();
            pool.shutdownNow();
        }
    }

    private static Callable<Map<String, String>> request(String requestId, CyclicBarrier barrier) {
        return () -> {
            try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of("requestId", requestId))) {
                barrier.await(5, TimeUnit.SECONDS);
                return CustomMDC.snapshot();
            }
        };
    }

    private static Map<String, String> workerSnapshot(ExecutorService pool) throws Exception {
        return pool.submit((Callable<Map<String, String>>) CustomMDC::snapshot)
                .get(5, TimeUnit.SECONDS);
    }
}
