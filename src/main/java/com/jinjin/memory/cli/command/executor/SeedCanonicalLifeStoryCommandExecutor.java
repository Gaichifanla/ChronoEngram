package com.jinjin.memory.cli.command.executor;

import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.cli.command.CommandResult;
import com.jinjin.memory.cli.command.CommandType;
import com.jinjin.memory.cli.command.ParsedCommand;

public class SeedCanonicalLifeStoryCommandExecutor implements CommandExecutor {
    private final MemoryCommandService service;

    public SeedCanonicalLifeStoryCommandExecutor(MemoryCommandService service) {
        this.service = service;
    }

    @Override
    public CommandType supports() {
        return CommandType.SEED_LIFE_STORY;
    }

    @Override
    public CommandResult execute(ParsedCommand command) throws Exception {
        int count = service.seedCanonicalLifeStory();
        return CommandResult.success("陈明人生主时间线写入完成：" + count + " 条关键事件。");
    }
}
