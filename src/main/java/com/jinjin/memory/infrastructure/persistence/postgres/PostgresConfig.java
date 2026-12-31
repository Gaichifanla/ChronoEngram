package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.MemoryScope;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

public record PostgresConfig(
        String jdbcUrl,
        String username,
        String password,
        String namespace,
        String userId,
        String agentId,
        int maxPoolSize,
        boolean autoInitSchema
) {
    public static final String DEFAULT_URL = "jdbc:postgresql://localhost:5432/chrono_engram";
    public static final String DEFAULT_USER = "chrono";
    public static final String DEFAULT_PASSWORD = "chrono_dev";
    public static final String DEFAULT_SCOPE = "default";

    private static final String CLASSPATH_CONFIG = "/application.properties";
    private static final Path LOCAL_OVERRIDE_FILE = Path.of("application-local.properties");

    public MemoryScope scope() {
        return new MemoryScope(namespace, userId, agentId);
    }

    public static PostgresConfig fromEnvironment() {
        return resolve(loadFileProperties(), System.getenv());
    }

    public static PostgresConfig fromMap(Map<String, String> env) {
        return resolve(Map.of(), env);
    }

    public static PostgresConfig resolve(Map<String, String> fileProps, Map<String, String> env) {
        String url = lookup(env, "CHRONO_PG_URL", fileProps, "chrono.pg.url", DEFAULT_URL);
        String user = lookup(env, "CHRONO_PG_USER", fileProps, "chrono.pg.user", DEFAULT_USER);
        String password = lookup(env, "CHRONO_PG_PASSWORD", fileProps, "chrono.pg.password", DEFAULT_PASSWORD);
        String namespace = lookup(env, "CHRONO_NAMESPACE", fileProps, "chrono.namespace", DEFAULT_SCOPE);
        String userId = lookup(env, "CHRONO_USER_ID", fileProps, "chrono.user-id", DEFAULT_SCOPE);
        String agentId = lookup(env, "CHRONO_AGENT_ID", fileProps, "chrono.agent-id", DEFAULT_SCOPE);
        int poolSize = parseInt(lookup(env, "CHRONO_PG_POOL_SIZE", fileProps, "chrono.pg.pool-size", "10"), 10);
        boolean autoInit = !"false".equalsIgnoreCase(
                lookup(env, "CHRONO_PG_AUTO_INIT", fileProps, "chrono.pg.auto-init", "true")
        );
        return new PostgresConfig(url, user, password, namespace, userId, agentId, poolSize, autoInit);
    }

    public static boolean isPostgresEnabled() {
        return isPostgresEnabled(loadFileProperties(), System.getenv());
    }

    public static boolean isPostgresEnabled(Map<String, String> env) {
        return isPostgresEnabled(Map.of(), env);
    }

    public static boolean isPostgresEnabled(Map<String, String> fileProps, Map<String, String> env) {
        String storage = lookup(env, "CHRONO_STORAGE", fileProps, "chrono.storage", "");
        if (!storage.isBlank()) {
            return "postgres".equalsIgnoreCase(storage)
                    || "postgresql".equalsIgnoreCase(storage)
                    || "pg".equalsIgnoreCase(storage);
        }
        String url = lookup(env, "CHRONO_PG_URL", fileProps, "chrono.pg.url", "");
        return !url.isBlank();
    }

    public static boolean isAssociativeEnabled(boolean postgresMode) {
        return isAssociativeEnabled(loadFileProperties(), System.getenv(), postgresMode);
    }

    public static boolean isAssociativeEnabled(Map<String, String> fileProps, Map<String, String> env, boolean postgresMode) {
        String raw = lookup(env, "CHRONO_ASSOCIATIVE_ENABLED", fileProps, "chrono.associative.enabled", "");
        if (!raw.isBlank()) {
            return "true".equalsIgnoreCase(raw);
        }
        return true;
    }

    public static boolean isVectorEnabled() {
        return isVectorEnabled(loadFileProperties(), System.getenv());
    }

    public static boolean isVectorEnabled(Map<String, String> fileProps, Map<String, String> env) {
        String raw = lookup(env, "CHRONO_VECTOR_ENABLED", fileProps, "chrono.vector.enabled", "false");
        return "true".equalsIgnoreCase(raw);
    }

    public static boolean isConsolidationEmbedded() {
        return isConsolidationEmbedded(loadFileProperties(), System.getenv());
    }

    public static boolean isConsolidationEmbedded(Map<String, String> fileProps, Map<String, String> env) {
        String raw = lookup(env, "CHRONO_CONSOLIDATION_EMBEDDED", fileProps, "chrono.consolidation.embedded", "false");
        return "true".equalsIgnoreCase(raw);
    }

    public static long consolidationIntervalSeconds() {
        return consolidationIntervalSeconds(loadFileProperties(), System.getenv());
    }

    public static long consolidationIntervalSeconds(Map<String, String> fileProps, Map<String, String> env) {
        return parseInt(lookup(env, "CHRONO_CONSOLIDATION_INTERVAL_SEC", fileProps, "chrono.consolidation.interval-sec", "30"), 30);
    }

    public static int consolidationMajorEvery() {
        return consolidationMajorEvery(loadFileProperties(), System.getenv());
    }

    public static int consolidationMajorEvery(Map<String, String> fileProps, Map<String, String> env) {
        return parseInt(lookup(env, "CHRONO_CONSOLIDATION_MAJOR_EVERY", fileProps, "chrono.consolidation.major-every", "20"), 20);
    }

    static Map<String, String> loadFileProperties() {
        Map<String, String> merged = new LinkedHashMap<>();
        loadClasspath(merged);
        loadLocalFile(LOCAL_OVERRIDE_FILE, merged);
        return merged;
    }

    private static void loadClasspath(Map<String, String> target) {
        try (InputStream stream = PostgresConfig.class.getResourceAsStream(CLASSPATH_CONFIG)) {
            if (stream != null) {
                readInto(stream, target);
            }
        } catch (IOException ignored) {
            // Fall back to defaults / environment variables.
        }
    }

    private static void loadLocalFile(Path path, Map<String, String> target) {
        if (!Files.isRegularFile(path)) {
            return;
        }
        try (InputStream stream = Files.newInputStream(path)) {
            readInto(stream, target);
        } catch (IOException ignored) {
            // Ignore unreadable local override file.
        }
    }

    private static void readInto(InputStream stream, Map<String, String> target) throws IOException {
        Properties props = new Properties();
        try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        for (String name : props.stringPropertyNames()) {
            String value = props.getProperty(name);
            if (value != null && !value.isBlank()) {
                target.put(name.trim(), value.trim());
            }
        }
    }

    private static String lookup(
            Map<String, String> env,
            String envKey,
            Map<String, String> fileProps,
            String propKey,
            String fallback
    ) {
        String envVal = env == null ? null : env.get(envKey);
        if (envVal != null && !envVal.isBlank()) {
            return envVal.trim();
        }
        String fileVal = fileProps == null ? null : fileProps.get(propKey);
        if (fileVal != null && !fileVal.isBlank()) {
            return fileVal.trim();
        }
        return fallback;
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
