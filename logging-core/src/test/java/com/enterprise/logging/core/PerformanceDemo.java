package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.AppenderMetrics;
import com.enterprise.logging.core.formatter.JsonFormatter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Dependency-free comparative load harness, not a calibrated JMH benchmark.
 * Measures caller latency including capture/redaction and queue admission or I/O.
 * JSON is formatted into a counting sink; the overload sink adds a synthetic delay.
 * No timing thresholds are asserted: correctness and accounting are mandatory.
 */
public final class PerformanceDemo {
    enum Scenario {
        FILTERED, SYNC_FAST, ASYNC_FAST, ASYNC_OVERLOAD
    }

    record Settings(int producers, int eventsPerProducer, int rounds) {
        Settings {
            if (producers < 1 || producers > 32 || eventsPerProducer <= 0
                    || (long) producers * eventsPerProducer > 200_000
                    || rounds < 1 || rounds > 8) {
                throw new IllegalArgumentException(
                        "Use 1–32 producers, positive events, at most 200000 attempts per round and 1–8 rounds");
            }
        }

        int attempts() {
            return producers * eventsPerProducer;
        }
    }

    record Result(Scenario scenario, int round, int producers, long attempts, long filtered,
                  long accepted, long delivered, long dropped, long timedOutDrops,
                  long dispatchFailures, int queuePeak, long formattedChars,
                  long producerNanos, long drainNanos, long p50Nanos, long p95Nanos, long p99Nanos) {

        static final String HEADER = "scenario,round,producers,attempts,filtered,accepted,delivered,"
                + "dropped_full,timed_out_drops,dispatch_failures,queue_peak,formatted_chars,"
                + "producer_ms,drain_ms,attempts_per_sec,delivered_per_sec,p50_us,p95_us,p99_us";

        double attemptRate() {
            return attempts * 1_000_000_000.0 / producerNanos;
        }

        double deliveredRate() {
            return delivered * 1_000_000_000.0 / (producerNanos + drainNanos);
        }

        String csv() {
            return String.format(Locale.ROOT,
                    "%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.3f,%.3f,%.1f,%.1f,%.3f,%.3f,%.3f",
                    scenario, round, producers, attempts, filtered, accepted, delivered, dropped,
                    timedOutDrops, dispatchFailures, queuePeak, formattedChars,
                    producerNanos / 1_000_000.0, drainNanos / 1_000_000.0,
                    attemptRate(), deliveredRate(), p50Nanos / 1000.0, p95Nanos / 1000.0, p99Nanos / 1000.0);
        }
    }

    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.INFO);
    private static final String MESSAGE = "Policy validation completed";
    private static final long SLOW_SINK_NANOS = 500_000;

    private PerformanceDemo() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && args.length != 3) {
            throw new IllegalArgumentException("Usage: [producers eventsPerProducer rounds]");
        }
        Settings settings = args.length == 0 ? new Settings(4, 5_000, 3)
                : new Settings(Integer.parseInt(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]));
        Path reports = Files.createDirectories(Path.of("build", "reports", "performance"));
        String environment = "Java=" + System.getProperty("java.version")
                + ", VM=" + System.getProperty("java.vm.name")
                + ", OS=" + System.getProperty("os.name") + " " + System.getProperty("os.arch")
                + ", processors=" + Runtime.getRuntime().availableProcessors()
                + ", maxHeapBytes=" + Runtime.getRuntime().maxMemory()
                + ", settings=" + settings;
        System.out.println(environment);
        Files.writeString(reports.resolve("environment.txt"), environment + "\n");

        Settings warmup = new Settings(settings.producers(), Math.min(settings.eventsPerProducer(), 1000), 1);
        for (Scenario scenario : Scenario.values()) {
            run(scenario, warmup, 0); // Separate runtime, unreported warmup.
        }

        List<String> lines = new ArrayList<>();
        lines.add(Result.HEADER);
        System.out.println(Result.HEADER);
        for (int round = 1; round <= settings.rounds(); round++) {
            for (Scenario scenario : Scenario.values()) {
                Result result = run(scenario, settings, round);
                lines.add(result.csv());
                System.out.println(result.csv());
            }
        }
        Path output = reports.resolve("results.csv");
        Files.write(output, lines);
        System.out.println("Performance CSV: " + output.toAbsolutePath());
    }

    static Result run(Scenario scenario, Settings settings, int round) throws Exception {
        JsonFormatter formatter = new JsonFormatter();
        LongAdder formattedChars = new LongAdder();
        Appender sink = event -> {
            if (scenario == Scenario.ASYNC_OVERLOAD) {
                LockSupport.parkNanos(SLOW_SINK_NANOS);
            }
            formattedChars.add(formatter.format(event).length());
        };
        LoggingRuntime runtime = switch (scenario) {
            case FILTERED, SYNC_FAST -> new LoggingRuntime(CONFIG, List.of(sink));
            case ASYNC_FAST -> LoggingRuntime.asynchronous(CONFIG, List.of(sink),
                    new AsyncLoggingConfiguration(10_000, OverflowPolicy.BLOCK_WITH_TIMEOUT,
                            Duration.ofMillis(100)));
            case ASYNC_OVERLOAD -> LoggingRuntime.asynchronous(CONFIG, List.of(sink),
                    AsyncLoggingConfiguration.dropNew(64));
        };
        ExecutorService pool = Executors.newFixedThreadPool(settings.producers());
        long[] samples = new long[settings.attempts()];
        CountDownLatch ready = new CountDownLatch(settings.producers());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> producers = new ArrayList<>();
        try {
            Logger logger = runtime.getLogger("PolicyService");
            for (int p = 0; p < settings.producers(); p++) {
                int id = p;
                producers.add(pool.submit(() -> {
                    try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                            "requestId", "REQ-" + id, "correlationId", "CORR-" + id))) {
                        ready.countDown();
                        if (!go.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Benchmark start timed out");
                        }
                        int startIndex = id * settings.eventsPerProducer();
                        LogLevel level = scenario == Scenario.FILTERED ? LogLevel.DEBUG : LogLevel.INFO;
                        for (int i = 0; i < settings.eventsPerProducer(); i++) {
                            long start = System.nanoTime();
                            logger.log(level, MESSAGE);
                            samples[startIndex + i] = System.nanoTime() - start;
                        }
                    }
                    return null;
                }));
            }
            if (!ready.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Benchmark producers not ready");
            }
            long start = System.nanoTime();
            go.countDown();
            for (Future<?> producer : producers) {
                producer.get(60, TimeUnit.SECONDS);
            }
            long producerEnd = System.nanoTime();
            ShutdownResult shutdown = runtime.shutdown(Duration.ofSeconds(30));
            long drainEnd = System.nanoTime();
            if (!shutdown.completedSuccessfully()) {
                throw new IllegalStateException("Benchmark runtime did not terminate cleanly: " + shutdown);
            }

            AsyncQueueMetrics queue = runtime.getAsyncQueueMetrics();
            AppenderMetrics metric = runtime.getAppenderMetrics().get(0);
            long filtered = scenario == Scenario.FILTERED ? settings.attempts() : 0;
            long accepted = runtime.isAsynchronous() ? queue.enqueuedCount() : metric.appendAttempts();
            long delivered = metric.appendSuccesses();
            long dropped = queue.droppedFullCount();
            // Check conservation, not speed. A drop can make attempts/sec look impressive.
            if (settings.attempts() != filtered + accepted + dropped
                    || accepted != delivered
                    || metric.appendFailures() != 0
                    || queue.dispatchFailureCount() != 0
                    || queue.abandonedCount() != 0
                    || queue.queueDepth() != 0
                    || queue.inFlightCount() != 0
                    || (runtime.isAsynchronous() && queue.successfulDispatchCount() != delivered)) {
                throw new IllegalStateException("Benchmark accounting mismatch: " + queue + ", " + metric);
            }

            Arrays.sort(samples);
            return new Result(scenario, round, settings.producers(), settings.attempts(), filtered,
                    accepted, delivered, dropped, queue.timedOutCount(), queue.dispatchFailureCount(),
                    queue.highWaterMark(), formattedChars.sum(), Math.max(1, producerEnd - start),
                    Math.max(0, drainEnd - producerEnd), percentile(samples, 50),
                    percentile(samples, 95), percentile(samples, 99));
        } finally {
            go.countDown();
            pool.shutdownNow();
            runtime.shutdown(Duration.ofSeconds(5));
        }
    }

    // Nearest-rank percentile on a nonempty, already sorted sample array.
    static long percentile(long[] sorted, int percentile) {
        if (sorted.length == 0 || percentile < 1 || percentile > 100) {
            throw new IllegalArgumentException("Invalid percentile input");
        }
        int rank = (int) ((sorted.length * (long) percentile + 99L) / 100L);
        return sorted[rank - 1];
    }
}
