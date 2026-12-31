package com.jinjin.memory;

import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.application.MemoryRuntime;
import com.jinjin.memory.cli.TerminalLoop;
import com.jinjin.memory.cli.TerminalRenderer;
import com.jinjin.memory.cli.command.DefaultCommandDispatcher;
import com.jinjin.memory.cli.command.DefaultCommandParser;
import com.jinjin.memory.cli.command.DefaultCommandValidator;
import com.jinjin.memory.cli.command.ParsedCommand;
import com.jinjin.memory.cli.command.ValidationResult;
import com.jinjin.memory.cli.command.executor.AddMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.BenchmarkLifeCommandExecutor;
import com.jinjin.memory.cli.command.executor.ConsolidateCommandExecutor;
import com.jinjin.memory.cli.command.executor.DeleteMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.EmbedCommandExecutor;
import com.jinjin.memory.cli.command.executor.HelpCommandExecutor;
import com.jinjin.memory.cli.command.executor.ListMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.PackContextCommandExecutor;
import com.jinjin.memory.cli.command.executor.RebuildAssociativeCommandExecutor;
import com.jinjin.memory.cli.command.executor.RecallMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.ReindexGraphCommandExecutor;
import com.jinjin.memory.cli.command.executor.ReindexKeywordsCommandExecutor;
import com.jinjin.memory.cli.command.executor.SearchMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.SeedBasicKnowledgeCommandExecutor;
import com.jinjin.memory.cli.command.executor.SeedCanonicalLifeStoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.SeedLifeMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.ShowMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.StatsCommandExecutor;
import com.jinjin.memory.cli.command.executor.TimelineCommandExecutor;

import java.io.IOException;
import java.util.List;

public class Main {
    public static void main(String[] args) throws IOException {
        try (MemoryRuntime runtime = MemoryRuntime.createDefault()) {
            AppComponents components = buildComponents(runtime);

            if (args.length > 0) {
                runOnce(args, components);
                return;
            }

            new TerminalLoop(
                    components.parser(),
                    components.validator(),
                    components.dispatcher(),
                    components.renderer()
            ).run();
        }
    }

    private static void runOnce(String[] args, AppComponents components) {
        ParsedCommand command = components.parser().parse(String.join(" ", args));
        ValidationResult validation = components.validator().validate(command);
        if (!validation.valid()) {
            components.renderer().render(validation.toCommandResult());
            return;
        }
        components.renderer().render(components.dispatcher().dispatch(command));
    }

    private static AppComponents buildComponents(MemoryRuntime runtime) {
        MemoryCommandService commandService = runtime.commandService();
        MemoryQueryService queryService = runtime.queryService();

        DefaultCommandParser parser = new DefaultCommandParser();
        DefaultCommandValidator validator = new DefaultCommandValidator();
        TerminalRenderer renderer = new TerminalRenderer();
        DefaultCommandDispatcher dispatcher = new DefaultCommandDispatcher(List.of(
                new AddMemoryCommandExecutor(commandService),
                new SearchMemoryCommandExecutor(queryService),
                new PackContextCommandExecutor(queryService),
                new RecallMemoryCommandExecutor(queryService),
                new TimelineCommandExecutor(queryService),
                new ListMemoryCommandExecutor(queryService),
                new ShowMemoryCommandExecutor(queryService),
                new DeleteMemoryCommandExecutor(commandService),
                new SeedBasicKnowledgeCommandExecutor(commandService),
                new SeedLifeMemoryCommandExecutor(commandService),
                new SeedCanonicalLifeStoryCommandExecutor(commandService),
                new ReindexGraphCommandExecutor(commandService),
                new ReindexKeywordsCommandExecutor(commandService),
                new RebuildAssociativeCommandExecutor(commandService),
                new ConsolidateCommandExecutor(commandService),
                new EmbedCommandExecutor(commandService),
                new StatsCommandExecutor(queryService),
                new BenchmarkLifeCommandExecutor(queryService),
                new HelpCommandExecutor()
        ));

        return new AppComponents(parser, validator, dispatcher, renderer);
    }
}
