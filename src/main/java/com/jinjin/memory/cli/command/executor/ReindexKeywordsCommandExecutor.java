package com.jinjin.memory.cli.command.executor;

import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.cli.command.CommandResult;
import com.jinjin.memory.cli.command.CommandType;
import com.jinjin.memory.cli.command.ParsedCommand;

public class ReindexKeywordsCommandExecutor implements CommandExecutor {
    private final MemoryCommandService service;

    public ReindexKeywordsCommandExecutor(MemoryCommandService service) {
        this.service = service;
    }

    @Override
    public CommandType supports() {
        return CommandType.REINDEX_KEYWORDS;
    }

    @Override
    public CommandResult execute(ParsedCommand command) throws Exception {
        int count = service.reindexKeywords();
        return CommandResult.success("关键词索引已重建，处理记忆：" + count + " 条");
    }
}
