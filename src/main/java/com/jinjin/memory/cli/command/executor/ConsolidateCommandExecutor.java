package com.jinjin.memory.cli.command.executor;

import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.cli.command.CommandResult;
import com.jinjin.memory.cli.command.CommandType;
import com.jinjin.memory.cli.command.ParsedCommand;
import com.jinjin.memory.domain.ConsolidationReport;

public class ConsolidateCommandExecutor implements CommandExecutor {
    private final MemoryCommandService service;

    public ConsolidateCommandExecutor(MemoryCommandService service) {
        this.service = service;
    }

    @Override
    public CommandType supports() {
        return CommandType.CONSOLIDATE;
    }

    @Override
    public CommandResult execute(ParsedCommand command) throws Exception {
        String arg = command.argument() == null ? "" : command.argument().trim();
        boolean major = arg.contains("--major") || "major".equalsIgnoreCase(arg);
        ConsolidationReport report = service.consolidateAssociativeMemory(major);
        return CommandResult.success(report.summary());
    }
}
