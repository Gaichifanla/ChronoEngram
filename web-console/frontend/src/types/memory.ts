export type MemoryEventType = 'OBSERVATION' | 'ACTION' | 'CONFIRMATION' | 'CORRECTION' | 'UPDATE' | 'RECALL';

export interface NamespaceSummary {
  name: string;
  activeCount: number;
}

export interface NamespacesResponse {
  storageMode: string;
  defaultNamespace: string;
  namespaces: NamespaceSummary[];
}

export interface MemoryStats {
  storageMode: string;
  namespace: string;
  totalEvents: number;
  activeEvents: number;
  deletedEvents: number;
  withEmbedding: number;
  graphNodes: number;
  graphLinks: number;
  semanticServiceUp: boolean;
}

export interface PointerEdge {
  from: string;
  to: string;
  type: string;
  topicKey: string;
  confidence: number;
}

export interface MemoryNodeDto {
  eventId: string;
  topicKey: string;
  eventType: MemoryEventType;
  title: string;
  content: string;
  tags: string[];
  entities: string[];
  hasEmbedding: boolean;
  occurredStart: string;
  occurredEnd: string;
  occurredPrecision: string;
  learnedAt: string;
  source: string;
  confidence: number;
  schemaLabel?: string;
  themeLabel?: string;
  prevPointers?: PointerEdge[];
  nextPointers?: PointerEdge[];
  superseded?: boolean;
  supersededByEventId?: string;
}

export interface TopicTreeNode {
  level: 'TOPIC';
  label: string;
  summary: string;
  hasCorrection: boolean;
  count: number;
  leaves: MemoryNodeDto[];
}

export interface ThemeTreeNode {
  level: 'THEME';
  label: string;
  summary: string;
  count: number;
  children: TopicTreeNode[];
}

export interface SchemaTreeNode {
  level: 'SCHEMA';
  label: string;
  summary: string;
  count: number;
  children: ThemeTreeNode[];
}

export interface ExplorerResponse {
  topicFilter: string;
  nodeCount: number;
  pointerCount: number;
  timeline: MemoryNodeDto[];
  pointers: PointerEdge[];
  tree: SchemaTreeNode[];
}

export interface SelectedMemoryDto {
  eventId: string;
  topicKey: string;
  eventType: MemoryEventType;
  originalContent: string;
  occurredStart: string;
  learnedAt: string;
  source: string;
  score: number;
  confidence: number;
  matchReason: string;
  recallPath?: string[];
  estimatedTokens: number;
  superseded: boolean;
  supersededByEventId: string;
  latestCorrectionContent: string;
}

export interface ContextPackResponse {
  cue: string;
  mode?: string;
  abstained: boolean;
  truncated: boolean;
  totalEstimatedTokens: number;
  maxTokens: number;
  selectedMemories: SelectedMemoryDto[];
}

export interface ConsoleCommandResult {
  command: string;
  ok: boolean;
  output: string;
  elapsedMs: number;
}

export interface ConsoleResponse {
  namespace: string;
  mutated: boolean;
  results: ConsoleCommandResult[];
}
