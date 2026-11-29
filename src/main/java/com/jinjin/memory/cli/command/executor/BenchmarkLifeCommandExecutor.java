package com.jinjin.memory.cli.command.executor;

import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.cli.command.CommandResult;
import com.jinjin.memory.cli.command.CommandType;
import com.jinjin.memory.cli.command.ParsedCommand;
import com.jinjin.memory.domain.BenchmarkCategoryResult;
import com.jinjin.memory.domain.BenchmarkReport;

public class BenchmarkLifeCommandExecutor implements CommandExecutor {
    private final MemoryQueryService service;

    public BenchmarkLifeCommandExecutor(MemoryQueryService service) {
        this.service = service;
    }

    @Override
    public CommandType supports() {
        return CommandType.BENCHMARK_LIFE;
    }

    @Override
    public CommandResult execute(ParsedCommand command) throws Exception {
        BenchmarkReport report = service.benchmarkLife();
        StringBuilder output = new StringBuilder();
        output.append(String.format(
                "人生记忆评测完成（%d 题）%nTop1: %.2f%%  Recall@5: %.2f%%  Recall@10: %.2f%%  MRR: %.4f%n"
                        + "平均延迟: %.1fms  P95: %.1fms%n",
                report.total(), report.top1() * 100, report.recallAt5() * 100,
                report.recallAt10() * 100, report.mrr(), report.averageLatencyMs(), report.p95LatencyMs()
        ));
        for (BenchmarkCategoryResult category : report.categories()) {
            output.append(String.format(
                    "%s (%d): Top1 %.2f%% / R@5 %.2f%% / R@10 %.2f%% / MRR %.4f%n",
                    category.category(), category.total(), category.top1() * 100,
                    category.recallAt5() * 100, category.recallAt10() * 100, category.mrr()
            ));
        }
        return CommandResult.success(output.toString().trim());
    }
}
