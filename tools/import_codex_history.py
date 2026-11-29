#!/usr/bin/env python3
"""Import local Codex conversation threads (~/.codex) into ChronoEngram via MCP (1 thread = 1 memory)."""

from __future__ import annotations

import datetime
import json
import os
import sqlite3
import subprocess
import sys
from pathlib import Path

CODEX_DIR = Path.home() / ".codex"
STATE_DB = CODEX_DIR / "state_5.sqlite"
HISTORY_DB = CODEX_DIR / "thread_history_1.sqlite"
MCP_SCRIPT = Path(__file__).resolve().parent.parent / "mcp-server" / "run-mcp.sh"
DEFAULT_NAMESPACE = "codex-history"


def extract_user_text(item_json: str) -> str:
    try:
        obj = json.loads(item_json)
    except Exception:
        return ""
    parts: list[str] = []
    for block in obj.get("content") or []:
        if isinstance(block, dict) and block.get("type") == "text":
            txt = (block.get("text") or "").strip()
            if txt:
                parts.append(txt)
    return " ".join(parts).strip()


def extract_agent_final(item_json: str) -> str:
    try:
        obj = json.loads(item_json)
    except Exception:
        return ""
    if obj.get("phase") not in ("final_answer", None):
        return ""
    return (obj.get("text") or "").strip()


def format_date(epoch_sec: int | None) -> str:
    if not epoch_sec:
        return datetime.date.today().strftime("%Y年%m月%d日")
    # Handle both seconds and milliseconds defensively
    ts = epoch_sec / 1000.0 if epoch_sec > 10_000_000_000 else float(epoch_sec)
    dt = datetime.datetime.fromtimestamp(ts)
    return dt.strftime("%Y年%m月%d日")


def infer_topic(cwd: str | None) -> str:
    if not cwd:
        return "Codex对话"
    name = Path(cwd).name.strip()
    return name if name else "Codex对话"


def compact(text: str, limit: int) -> str:
    cleaned = " ".join(text.split())
    return cleaned if len(cleaned) <= limit else cleaned[:limit] + "…"


def load_codex_threads() -> list[dict]:
    if not STATE_DB.exists():
        raise FileNotFoundError(f"Codex state db not found: {STATE_DB}")

    state_conn = sqlite3.connect(f"file:{STATE_DB}?mode=ro", uri=True)
    state_conn.row_factory = sqlite3.Row
    threads = state_conn.execute(
        "SELECT id, created_at, updated_at, cwd, title, first_user_message, model "
        "FROM threads ORDER BY created_at ASC"
    ).fetchall()
    state_conn.close()

    items_by_thread: dict[str, list[tuple[str, str]]] = {}
    if HISTORY_DB.exists():
        hist_conn = sqlite3.connect(f"file:{HISTORY_DB}?mode=ro", uri=True)
        for tid, itype, ijson in hist_conn.execute(
            "SELECT thread_id, item_type, item_json FROM thread_items "
            "WHERE item_type IN ('userMessage', 'agentMessage') "
            "ORDER BY created_at_ms ASC, rollout_ordinal ASC"
        ):
            items_by_thread.setdefault(tid, []).append((itype, ijson))
        hist_conn.close()

    memories: list[dict] = []
    for row in threads:
        tid = row["id"]
        date_str = format_date(row["created_at"])
        topic = infer_topic(row["cwd"])
        title = (row["title"] or row["first_user_message"] or "").strip()

        user_msgs: list[str] = []
        agent_finals: list[str] = []
        for itype, ijson in items_by_thread.get(tid, []):
            if itype == "userMessage":
                txt = extract_user_text(ijson)
                if txt:
                    user_msgs.append(txt)
            elif itype == "agentMessage":
                txt = extract_agent_final(ijson)
                if txt:
                    agent_finals.append(txt)

        if not title and user_msgs:
            title = user_msgs[0]
        if not title:
            continue

        # Build concise, high-signal summary for this entire conversation (1 thread = 1 memory)
        turns = len(user_msgs)
        summary_parts = [f"{date_str} Codex对话（项目：{topic}，共{turns}轮）：{compact(title, 120)}"]
        if len(user_msgs) > 1:
            followups = " / ".join(compact(m, 50) for m in user_msgs[1:4])
            summary_parts.append(f"后续追问：{followups}")
        if agent_finals:
            summary_parts.append(f"最终结论：{compact(agent_finals[-1], 240)}")

        entities = ["Codex", topic]
        if row["model"]:
            entities.append(row["model"])

        memories.append({
            "content": " | ".join(summary_parts),
            "topic": topic,
            "event_type": "OBSERVATION",
            "entities": entities,
        })
    return memories


def import_via_mcp(memories: list[dict], namespace: str) -> int:
    env = os.environ.copy()
    env["CHRONO_STORAGE"] = "postgres"
    env["CHRONO_NAMESPACE"] = namespace
    env["JINJIN_SEMANTIC_URL"] = env.get("JINJIN_SEMANTIC_URL", "off")

    proc = subprocess.Popen(
        [str(MCP_SCRIPT)],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        env=env,
    )
    assert proc.stdin is not None and proc.stdout is not None

    def send(obj: dict) -> None:
        proc.stdin.write(json.dumps(obj, ensure_ascii=False) + "\n")
        proc.stdin.flush()

    send({
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "codex-importer", "version": "1.0"}},
    })
    proc.stdout.readline()
    send({"jsonrpc": "2.0", "method": "notifications/initialized"})

    imported = 0
    for idx, mem in enumerate(memories, start=2):
        send({"jsonrpc": "2.0", "id": idx, "method": "tools/call", "params": {"name": "memory_add", "arguments": mem}})
        line = proc.stdout.readline()
        resp = json.loads(line)
        if not resp.get("result", {}).get("isError"):
            imported += 1
        else:
            print(f"WARN failed item {idx}: {resp}", file=sys.stderr)

    proc.stdin.close()
    proc.wait(timeout=20)
    return imported


def main() -> int:
    namespace = os.environ.get("CHRONO_NAMESPACE", DEFAULT_NAMESPACE)
    memories = load_codex_threads()
    print(f"Found {len(memories)} Codex conversations in {CODEX_DIR}")
    count = import_via_mcp(memories, namespace)
    print(f"Imported {count}/{len(memories)} Codex conversations into namespace '{namespace}'")
    return 0


if __name__ == "__main__":
    sys.exit(main())
