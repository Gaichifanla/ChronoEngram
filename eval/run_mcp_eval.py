#!/usr/bin/env python3
"""End-to-end golden evaluation harness for ChronoEngram MCP Server (stdio)."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MCP_SCRIPT = ROOT / "mcp-server" / "run-mcp.sh"
CASES_FILE = Path(__file__).resolve().parent / "golden-cases.json"


class McpClient:
    def __init__(self, namespace: str) -> None:
        env = os.environ.copy()
        env["CHRONO_STORAGE"] = env.get("CHRONO_STORAGE", "postgres")
        env["CHRONO_NAMESPACE"] = namespace
        self.proc = subprocess.Popen(
            [str(MCP_SCRIPT)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            env=env,
        )
        self._id = 0

    def request(self, method: str, params: dict | None = None) -> dict:
        self._id += 1
        payload = {"jsonrpc": "2.0", "id": self._id, "method": method}
        if params is not None:
            payload["params"] = params
        assert self.proc.stdin is not None and self.proc.stdout is not None
        self.proc.stdin.write(json.dumps(payload, ensure_ascii=False) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            err = self.proc.stderr.read() if self.proc.stderr else ""
            raise RuntimeError(f"MCP server exited unexpectedly. stderr:\n{err}")
        return json.loads(line)

    def notify(self, method: str) -> None:
        assert self.proc.stdin is not None
        self.proc.stdin.write(json.dumps({"jsonrpc": "2.0", "method": method}) + "\n")
        self.proc.stdin.flush()

    def call_tool(self, name: str, arguments: dict) -> dict:
        resp = self.request("tools/call", {"name": name, "arguments": arguments})
        result = resp["result"]
        if result.get("isError"):
            raise RuntimeError(f"Tool {name} failed: {result['content'][0]['text']}")
        return json.loads(result["content"][0]["text"])

    def close(self) -> None:
        if self.proc.stdin:
            self.proc.stdin.close()
        self.proc.wait(timeout=10)


def main() -> int:
    data = json.loads(CASES_FILE.read_text(encoding="utf-8"))
    namespace = f"golden-eval-{int(time.time())}"
    client = McpClient(namespace)
    try:
        client.request("initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "golden-eval", "version": "1.0"}})
        client.notify("notifications/initialized")

        stats = client.call_tool("memory_stats", {})
        semantic_up = bool(stats.get("semanticServiceAvailable", False))
        print(f"Namespace: {namespace} | semantic-service: {'UP' if semantic_up else 'OFFLINE'}")

        # 1. Seed memories
        for item in data["memories"]:
            args = {
                "content": item["content"],
                "topic": item.get("topic", ""),
                "event_type": item.get("event_type", "OBSERVATION"),
                "entities": item.get("entities", []),
            }
            saved = client.call_tool("memory_add", args)
            if item.get("forget_after_seed"):
                forgot = client.call_tool("memory_forget", {"event_id": saved["eventId"]})
                assert forgot["deleted"], "Expected forget_after_seed memory to be soft-deleted"

        # 2. Verify memory_recent returns active memories only
        recent = client.call_tool("memory_recent", {"limit": 5})
        assert recent["count"] == 5, f"Expected 5 recent memories, got {recent['count']}"

        # 3. Evaluate recall cases
        passed = 0
        evaluated = 0
        skipped = 0
        latencies_ms: list[float] = []

        for case in data["cases"]:
            if case.get("requires_semantic_service") and not semantic_up:
                print(f"  [SKIP] {case['id']} (requires semantic-service)")
                skipped += 1
                continue

            evaluated += 1
            t0 = time.perf_counter()
            pack = client.call_tool("memory_recall", {"cue": case["cue"], "top_k": 3, "max_tokens": 800})
            elapsed_ms = (time.perf_counter() - t0) * 1000.0
            latencies_ms.append(elapsed_ms)

            ok = True
            reason = ""
            if pack["abstained"] != case["expect_abstained"]:
                ok = False
                reason = f"abstained={pack['abstained']} expected={case['expect_abstained']}"
            elif not case["expect_abstained"]:
                top1 = pack["selectedMemories"][0]
                expected_substr = case.get("expect_top1_contains", "")
                if expected_substr and expected_substr not in top1["originalContent"]:
                    ok = False
                    reason = f"top1='{top1['originalContent']}' missing '{expected_substr}'"
                expected_type = case.get("expect_top1_type")
                if ok and expected_type and top1["eventType"] != expected_type:
                    ok = False
                    reason = f"top1 type={top1['eventType']} expected={expected_type}"

            status = "PASS" if ok else "FAIL"
            if ok:
                passed += 1
            print(f"  [{status}] {case['id']} ({elapsed_ms:.1f}ms) {reason}")

        avg_ms = sum(latencies_ms) / max(1, len(latencies_ms))
        print(f"\nSummary: {passed}/{evaluated} passed, {skipped} skipped | avg recall latency: {avg_ms:.1f}ms")
        return 0 if passed == evaluated else 1
    finally:
        client.close()


if __name__ == "__main__":
    sys.exit(main())
