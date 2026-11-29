import type { ExplorerResponse, MemoryEventType, TopicTreeNode } from '../types/memory';

export const EVENT_TYPE_META: Record<
  MemoryEventType,
  { color: string; antColor: string; label: string }
> = {
  OBSERVATION: { color: '#1677ff', antColor: 'blue', label: '观察 OBSERVATION' },
  CONFIRMATION: { color: '#13c2c2', antColor: 'cyan', label: '确认 CONFIRMATION' },
  CORRECTION: { color: '#52c41a', antColor: 'success', label: '更正 CORRECTION' },
  UPDATE: { color: '#722ed1', antColor: 'purple', label: '更新 UPDATE' },
  RECALL: { color: '#faad14', antColor: 'warning', label: '回忆 RECALL' },
};

export const RELATION_COLORS: Record<string, string> = {
  CORRECTS: '#52c41a',
  CONFIRMS: '#13c2c2',
  UPDATES: '#722ed1',
  RECALLS: '#faad14',
  SAME_TOPIC: '#8c8c8c',
};

export function formatDateTime(iso?: string): string {
  if (!iso) return '-';
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString('zh-CN', { hour12: false });
}

export function formatShortDate(iso?: string): string {
  if (!iso) return '-';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

export function extractTopics(explorer?: ExplorerResponse): TopicTreeNode[] {
  if (!explorer?.tree) return [];
  const topics: TopicTreeNode[] = [];
  for (const schema of explorer.tree) {
    for (const theme of schema.children ?? []) {
      for (const topic of theme.children ?? []) {
        topics.push(topic);
      }
    }
  }
  return topics;
}
