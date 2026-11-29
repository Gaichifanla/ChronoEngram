package com.jinjin.memory.cli.command.executor;

import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.cli.command.CommandResult;
import com.jinjin.memory.cli.command.CommandType;
import com.jinjin.memory.cli.command.ParsedCommand;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;

import java.io.IOException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

public class PackContextCommandExecutor implements CommandExecutor {
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final MemoryQueryService queryService;

    public PackContextCommandExecutor(MemoryQueryService queryService) {
        this.queryService = queryService;
    }

    @Override
    public CommandType supports() {
        return CommandType.PACK;
    }

    @Override
    public CommandResult execute(ParsedCommand command) {
        try {
            RecallRequest request = parseRequest(command.argument());
            ContextPack pack = queryService.selectContext(request);
            if (pack.abstained() || pack.selectedMemories().isEmpty()) {
                return CommandResult.success("证据不足，已拒绝召回（返回空 ContextPack）。");
            }
            StringBuilder out = new StringBuilder();
            out.append(String.format(
                    "ContextPack：选中 %d 条记忆 | 估算 %d / %d tokens | truncated=%s%n",
                    pack.selectedMemories().size(),
                    pack.totalEstimatedTokens(),
                    pack.maxTokens(),
                    pack.truncated()
            ));
            for (int i = 0; i < pack.selectedMemories().size(); i++) {
                SelectedMemory item = pack.selectedMemories().get(i);
                out.append(String.format(
                        "%n%d. [%s] (%s) score=%.2f | ~%d tokens%n",
                        i + 1, item.eventId(), item.eventType(), item.score(), item.estimatedTokens()
                ));
                out.append("   内容：").append(item.originalContent()).append('\n');
                out.append("   发生：").append(FORMATTER.format(item.occurredTime().start()))
                        .append("  得知：").append(FORMATTER.format(item.learnedAt()))
                        .append("  置信度：").append(String.format("%.2f", item.confidence())).append('\n');
                if (item.isSuperseded()) {
                    out.append("   ⚠ 已被后续更正 [").append(item.supersededByEventId()).append("]：")
                            .append(item.latestCorrectionContent()).append('\n');
                }
                if (!item.matchReason().isBlank()) {
                    out.append("   理由：").append(item.matchReason()).append('\n');
                }
            }
            return CommandResult.success(out.toString().trim());
        } catch (IOException e) {
            return CommandResult.failure("构建 ContextPack 失败：" + e.getMessage());
        }
    }

    static RecallRequest parseRequest(String argument) {
        int topK = RecallRequest.DEFAULT_TOP_K;
        int maxTokens = RecallRequest.DEFAULT_MAX_TOKENS;
        List<String> cueParts = new ArrayList<>();
        String[] tokens = argument.trim().split("\\s+");
        for (int i = 0; i < tokens.length; i++) {
            if ("--k".equals(tokens[i]) && i + 1 < tokens.length) {
                topK = parsePositive(tokens[++i], topK);
            } else if ("--tokens".equals(tokens[i]) && i + 1 < tokens.length) {
                maxTokens = parsePositive(tokens[++i], maxTokens);
            } else if (!tokens[i].isBlank()) {
                cueParts.add(tokens[i]);
            }
        }
        return RecallRequest.of(String.join(" ", cueParts), topK, maxTokens);
    }

    private static int parsePositive(String raw, int fallback) {
        try {
            int parsed = Integer.parseInt(raw);
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
