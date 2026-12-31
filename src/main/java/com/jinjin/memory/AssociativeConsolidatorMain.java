package com.jinjin.memory;

import com.jinjin.memory.application.MemoryRuntime;
import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.infrastructure.associative.AssociativeConsolidator;
import com.jinjin.memory.infrastructure.associative.ConsolidationScheduler;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Independent standalone background worker process for LSM-style associative memory consolidation.
 *
 * Usage:
 *   --once               Run a single compaction cycle across all namespaces and exit
 *   --major              Force Major Compaction (global weight recalibration + hub pruning + log compaction)
 *   --interval <sec>     Daemon polling interval in seconds (default: 30)
 *   --major-every <n>    Run Major Compaction every N minor cycles (default: 20)
 */
public final class AssociativeConsolidatorMain {
    private AssociativeConsolidatorMain() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        boolean once = false;
        boolean forceMajor = false;
        long intervalSec = PostgresConfig.consolidationIntervalSeconds();
        int majorEvery = PostgresConfig.consolidationMajorEvery();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--once" -> once = true;
                case "--major" -> forceMajor = true;
                case "--interval" -> {
                    if (i + 1 < args.length) {
                        intervalSec = Math.max(1L, Long.parseLong(args[++i]));
                    }
                }
                case "--major-every" -> {
                    if (i + 1 < args.length) {
                        majorEvery = Math.max(1, Integer.parseInt(args[++i]));
                    }
                }
                default -> {
                    // ignore unrecognized arguments
                }
            }
        }

        try (MemoryRuntime runtime = MemoryRuntime.createDefault()) {
            ConsolidationScheduler.ConsolidatorProvider provider = () -> {
                List<AssociativeConsolidator> list = new ArrayList<>();
                for (String ns : runtime.listNamespaces().keySet()) {
                    list.add(runtime.consolidatorForNamespace(ns));
                }
                if (list.isEmpty()) {
                    list.add(runtime.consolidator());
                }
                return list;
            };

            try (ConsolidationScheduler scheduler = new ConsolidationScheduler(
                    provider, intervalSec * 1000L, majorEvery
            )) {
                if (once) {
                    List<ConsolidationReport> reports = scheduler.runCycleOnce(forceMajor);
                    for (ConsolidationReport report : reports) {
                        System.out.println(report.summary());
                    }
                    return;
                }

                System.out.printf(
                        "ChronoEngram 独立联想巩固进程已启动（interval=%ds, majorEvery=%d cycles）%n",
                        intervalSec, majorEvery
                );
                // Run one initial cycle immediately so recent writes are consolidated right away
                for (ConsolidationReport report : scheduler.runCycleOnce(forceMajor)) {
                    System.out.println(report.summary());
                }
                scheduler.start();

                CountDownLatch shutdownLatch = new CountDownLatch(1);
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    System.out.println("正在停止 ChronoEngram 联想巩固进程...");
                    shutdownLatch.countDown();
                }, "chrono-consolidator-shutdown"));
                shutdownLatch.await();
            }
        }
    }
}
