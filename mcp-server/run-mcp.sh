#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
M2_REPO="${HOME}/.m2/repository"

JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
if [[ -z "${JAVA_BIN}" || ! -x "${JAVA_BIN}" ]]; then
  if [[ -x "/opt/homebrew/opt/openjdk@21/bin/java" ]]; then
    JAVA_BIN="/opt/homebrew/opt/openjdk@21/bin/java"
  else
    JAVA_BIN="$(command -v java)"
  fi
fi

CLASSPATH="${SCRIPT_DIR}/target/classes:${ROOT_DIR}/target/classes"
CLASSPATH="${CLASSPATH}:${M2_REPO}/org/postgresql/postgresql/42.7.7/postgresql-42.7.7.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/com/zaxxer/HikariCP/4.0.3/HikariCP-4.0.3.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/com/fasterxml/jackson/core/jackson-databind/2.18.2/jackson-databind-2.18.2.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/com/fasterxml/jackson/core/jackson-core/2.18.2/jackson-core-2.18.2.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/com/fasterxml/jackson/core/jackson-annotations/2.18.2/jackson-annotations-2.18.2.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.18.2/jackson-datatype-jsr310-2.18.2.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar"
CLASSPATH="${CLASSPATH}:${M2_REPO}/org/slf4j/slf4j-simple/1.7.36/slf4j-simple-1.7.36.jar"

export CHRONO_STORAGE="${CHRONO_STORAGE:-postgres}"
export CHRONO_NAMESPACE="${CHRONO_NAMESPACE:-default}"
# Default to local semantic-service for pgvector HNSW recall; gracefully degrades if offline
export JINJIN_SEMANTIC_URL="${JINJIN_SEMANTIC_URL:-http://127.0.0.1:8710}"

cd "${ROOT_DIR}"

FAT_JAR="${SCRIPT_DIR}/target/chrono-engram-mcp.jar"
if [[ -f "${FAT_JAR}" ]]; then
  exec "${JAVA_BIN}" -Dfile.encoding=UTF-8 -jar "${FAT_JAR}"
fi

exec "${JAVA_BIN}" -Dfile.encoding=UTF-8 -cp "${CLASSPATH}" com.jinjin.memory.mcp.McpServerMain
