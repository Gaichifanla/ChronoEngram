package com.jinjin.memory.infrastructure.persistence;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Shared buffered UTF-8 JSONL file I/O utility unifying parent directory creation,
 * streaming line reads, append writes, and full rewrites across all JSONL repositories.
 */
public final class JsonlFileStore {

    private JsonlFileStore() {
    }

    public static <T> List<T> readLines(Path file, Function<String, T> parser) throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        List<T> items = new ArrayList<>();
        forEachLine(file, line -> items.add(parser.apply(line)));
        return items;
    }

    public static void forEachLine(Path file, Consumer<String> consumer) throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    consumer.accept(line);
                }
            }
        }
    }

    public static void appendLine(Path file, String line) throws IOException {
        if (line == null || line.isBlank()) {
            return;
        }
        appendLines(file, List.of(line));
    }

    public static void appendLines(Path file, Collection<String> lines) throws IOException {
        if (lines == null || lines.isEmpty()) {
            return;
        }
        write(file, lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public static void writeLines(Path file, Collection<String> lines) throws IOException {
        write(file, lines == null ? List.of() : lines,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    public static void clear(Path file) throws IOException {
        writeLines(file, List.of());
    }

    public static void ensureParent(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private static void write(Path file, Collection<String> lines, StandardOpenOption... options) throws IOException {
        ensureParent(file);
        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8, options)) {
            for (String line : lines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }
}
