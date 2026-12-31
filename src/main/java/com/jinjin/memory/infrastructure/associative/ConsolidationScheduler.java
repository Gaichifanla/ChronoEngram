package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.ConsolidationReport;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Background daemon scheduler for LSM-style associative consolidation.
 * Runs Minor Consolidation periodically and promotes every Nth cycle to Major Compaction
 * across one or more namespaces without blocking foreground reads or writes.
 */
public final class ConsolidationScheduler implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(ConsolidationScheduler.class.getName());

    @FunctionalInterface
    public interface ConsolidatorProvider {
        List<AssociativeConsolidator> activeConsolidators() throws IOException;
    }

    private final ConsolidatorProvider provider;
    private final long intervalMillis;
    private final int majorEveryCycles;
    private final AtomicLong cycleCounter = new AtomicLong(0);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final ScheduledExecutorService executor;

    public ConsolidationScheduler(
            ConsolidatorProvider provider,
            long intervalMillis,
            int majorEveryCycles
    ) {
        this.provider = provider;
        this.intervalMillis = Math.max(50L, intervalMillis);
        this.majorEveryCycles = Math.max(1, majorEveryCycles);
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "chrono-assoc-consolidator");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        executor.scheduleWithFixedDelay(
                () -> runCycleSafely(false),
                intervalMillis,
                intervalMillis,
                TimeUnit.MILLISECONDS
        );
        LOGGER.info("后台稀疏联想巩固调度器已启动（interval=" + intervalMillis
                + "ms, majorEvery=" + majorEveryCycles + " cycles）");
    }

    public List<ConsolidationReport> runCycleOnce(boolean forceMajor) throws IOException {
        long cycle = cycleCounter.incrementAndGet();
        boolean major = forceMajor || (cycle % majorEveryCycles == 0);
        List<AssociativeConsolidator> consolidators = provider.activeConsolidators();
        List<ConsolidationReport> reports = new ArrayList<>(consolidators.size());
        for (AssociativeConsolidator consolidator : consolidators) {
            ConsolidationReport report = consolidator.consolidateSmart(major);
            reports.add(report);
            if (report.scannedEvents() > 0 || report.major()) {
                LOGGER.info(report.summary());
            }
        }
        return reports;
    }

    public long completedCycles() {
        return cycleCounter.get();
    }

    private void runCycleSafely(boolean forceMajor) {
        try {
            runCycleOnce(forceMajor);
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "后台稀疏联想巩固执行异常: " + t.getMessage(), t);
        }
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
