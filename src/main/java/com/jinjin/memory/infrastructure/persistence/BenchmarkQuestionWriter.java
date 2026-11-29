package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.BenchmarkQuestion;
import com.jinjin.memory.infrastructure.util.Json;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.ArrayList;
import java.time.Instant;

public class BenchmarkQuestionWriter {
    private final Path file;

    public BenchmarkQuestionWriter(Path file) {
        this.file = file;
    }

    public void write(List<BenchmarkQuestion> questions) throws IOException {
        Files.createDirectories(file.getParent());
        try (BufferedWriter writer = Files.newBufferedWriter(
                file,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        )) {
            for (BenchmarkQuestion question : questions) {
                writer.write(toJson(question));
                writer.newLine();
            }
        }
    }

    public Path file() {
        return file;
    }

    public List<BenchmarkQuestion> read() throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        List<BenchmarkQuestion> questions = new ArrayList<>();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    questions.add(new BenchmarkQuestion(
                            Json.readString(line, "id"),
                            Json.readString(line, "category"),
                            Json.readString(line, "query"),
                            Json.readString(line, "expectedTopicKey"),
                            Json.readArray(line, "expectedEventIds"),
                            Json.readString(line, "expectedAnswer"),
                            Instant.parse(Json.readString(line, "expectedOccurredAt")),
                            Instant.parse(Json.readString(line, "expectedLearnedAt"))
                    ));
                }
            }
        }
        return List.copyOf(questions);
    }

    private String toJson(BenchmarkQuestion question) {
        return "{" +
                "\"id\":\"" + Json.escape(question.id()) + "\"," +
                "\"category\":\"" + Json.escape(question.category()) + "\"," +
                "\"query\":\"" + Json.escape(question.query()) + "\"," +
                "\"expectedTopicKey\":\"" + Json.escape(question.expectedTopicKey()) + "\"," +
                "\"expectedEventIds\":" + Json.writeArray(question.expectedEventIds()) + "," +
                "\"expectedAnswer\":\"" + Json.escape(question.expectedAnswer()) + "\"," +
                "\"expectedOccurredAt\":\"" + question.expectedOccurredAt() + "\"," +
                "\"expectedLearnedAt\":\"" + question.expectedLearnedAt() + "\"" +
                "}";
    }
}
