import type {
  ConsoleResponse,
  ContextPackResponse,
  ExplorerResponse,
  MemoryNodeDto,
  MemoryStats,
  NamespacesResponse,
} from '../types/memory';

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, {
    headers: { 'Content-Type': 'application/json', ...(init?.headers ?? {}) },
    ...init,
  });
  const data = await res.json();
  if (!res.ok) {
    throw new Error(data?.error || `HTTP ${res.status}`);
  }
  return data as T;
}

export const memoryApi = {
  listNamespaces(): Promise<NamespacesResponse> {
    return requestJson('/api/namespaces');
  },

  getStats(ns: string): Promise<MemoryStats> {
    return requestJson(`/api/stats?ns=${encodeURIComponent(ns)}`);
  },

  getExplorer(ns: string, limit = 150): Promise<ExplorerResponse> {
    return requestJson(`/api/explorer?ns=${encodeURIComponent(ns)}&limit=${limit}`);
  },

  addMemory(
    ns: string,
    payload: { content: string; topic?: string; eventType?: string; entities?: string[] }
  ): Promise<MemoryNodeDto> {
    return requestJson(`/api/memories?ns=${encodeURIComponent(ns)}`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  forgetMemory(ns: string, eventId: string): Promise<{ eventId: string; deleted: boolean }> {
    return requestJson(`/api/memories/${encodeURIComponent(eventId)}?ns=${encodeURIComponent(ns)}`, {
      method: 'DELETE',
    });
  },

  recall(
    ns: string,
    payload: {
      cue?: string;
      topK: number;
      maxTokens: number;
      mode?: 'AUTO' | 'FAST' | 'DEEP';
      relationKinds?: string[];
      entities?: string[];
      tags?: string[];
      eventTypes?: string[];
    }
  ): Promise<ContextPackResponse> {
    return requestJson(`/api/recall?ns=${encodeURIComponent(ns)}`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  runConsole(ns: string, script: string): Promise<ConsoleResponse> {
    return requestJson(`/api/console?ns=${encodeURIComponent(ns)}`, {
      method: 'POST',
      body: JSON.stringify({ script }),
    });
  },
};
