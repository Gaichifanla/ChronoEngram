package com.jinjin.memory.cli.command.executor;

import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.cli.command.CommandResult;
import com.jinjin.memory.cli.command.CommandType;
import com.jinjin.memory.cli.command.ParsedCommand;
import com.jinjin.memory.domain.LifeSeedResult;

public class SeedLifeMemoryCommandExecutor implements CommandExecutor {
    private static final int DEFAULT_COUNT = 50_000;
    private final MemoryCommandService service;

    public SeedLifeMemoryCommandExecutor(MemoryCommandService service) {
        this.service = service;
    }

    @Override
    public CommandType supports() {
        return CommandType.SEED_LIFE;
    }

    @Override
    public CommandResult execute(ParsedCommand command) throws Exception {
        int count = command.argument().isBlank() ? DEFAULT_COUNT : Integer.parseInt(command.argument());
        LifeSeedResult result = service.seedLifeMemories(count);
        return CommandResult.success(
                "人生数据集写入完成：事件 " + result.insertedEvents()
                        + " 条，标准问题 " + result.benchmarkQuestions()
                        + " 道，题集：" + result.benchmarkFile()
        );
    }
}
