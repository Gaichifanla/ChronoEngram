import React, { useMemo, useState } from 'react';
import { Badge, Input, Space, theme, Tree, Typography } from 'antd';
import type { DataNode } from 'antd/es/tree';
import {
  DatabaseOutlined,
  FileTextOutlined,
  FolderOpenOutlined,
  FolderOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import type { ExplorerResponse, NamespaceSummary } from '../types/memory';
import { EVENT_TYPE_META, extractTopics } from '../utils/format';

interface Props {
  namespaces: NamespaceSummary[];
  cacheByNs: Record<string, ExplorerResponse>;
  selectedKey: string;
  expandedKeys: React.Key[];
  onExpand: (keys: React.Key[], info: { node: { key: React.Key }; expanded: boolean }) => void;
  onSelectNamespace: (ns: string) => void;
  onSelectTopic: (ns: string, topic: string) => void;
  onSelectMemory: (ns: string, topic: string, eventId: string) => void;
}

export const SidebarNavigator: React.FC<Props> = ({
  namespaces,
  cacheByNs,
  selectedKey,
  expandedKeys,
  onExpand,
  onSelectNamespace,
  onSelectTopic,
  onSelectMemory,
}) => {
  const { token } = theme.useToken();
  const [keyword, setKeyword] = useState('');

  const treeData = useMemo<DataNode[]>(() => {
    const q = keyword.trim().toLowerCase();
    return namespaces.map((nsObj) => {
      const ns = nsObj.name;
      const explorer = cacheByNs[ns];
      const topics = extractTopics(explorer);

      const topicNodes: DataNode[] = topics
        .map((t) => {
          const leaves = (t.leaves ?? []).filter(
            (l) => !q || t.label.toLowerCase().includes(q) || l.content.toLowerCase().includes(q)
          );
          if (q && leaves.length === 0) return null;

          const leafNodes: DataNode[] = leaves.map((leaf) => {
            const meta = EVENT_TYPE_META[leaf.eventType] ?? EVENT_TYPE_META.OBSERVATION;
            return {
              key: `mem::${ns}::${t.label}::${leaf.eventId}`,
              isLeaf: true,
              icon: <FileTextOutlined style={{ color: meta.color }} />,
              title: (
                <Typography.Text
                  ellipsis={{ tooltip: leaf.content }}
                  delete={Boolean(leaf.superseded)}
                  type={leaf.superseded ? 'secondary' : undefined}
                  style={{ maxWidth: 185, fontSize: 12.5 }}
                >
                  {leaf.content}
                </Typography.Text>
              ),
            };
          });

          return {
            key: `topic::${ns}::${t.label}`,
            icon: ({ expanded }: { expanded?: boolean }) =>
              expanded ? (
                <FolderOpenOutlined style={{ color: token.colorPrimary }} />
              ) : (
                <FolderOutlined style={{ color: token.colorPrimary }} />
              ),
            title: (
              <Space size={6} style={{ maxWidth: 200 }}>
                <Typography.Text ellipsis={{ tooltip: t.label }} style={{ maxWidth: 140, fontSize: 13 }}>
                  {t.label}
                </Typography.Text>
                {t.hasCorrection && <Badge status="success" />}
                <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                  ({leaves.length})
                </Typography.Text>
              </Space>
            ),
            children: leafNodes,
          } as DataNode;
        })
        .filter((n): n is DataNode => n !== null);

      return {
        key: `ns::${ns}`,
        icon: <DatabaseOutlined style={{ color: token.colorPrimary }} />,
        title: (
          <Space size={6}>
            <Typography.Text strong style={{ fontSize: 13 }}>
              {ns}
            </Typography.Text>
            <Badge
              count={nsObj.activeCount}
              overflowCount={9999}
              color={nsObj.activeCount > 0 ? token.colorPrimaryBg : token.colorFillSecondary}
              style={{ color: token.colorTextSecondary, boxShadow: 'none' }}
            />
          </Space>
        ),
        children: explorer ? topicNodes : [{ key: `loading::${ns}`, title: '展开以加载...', selectable: false }],
      };
    });
  }, [namespaces, cacheByNs, keyword, token]);

  const handleSelect = (keys: React.Key[]) => {
    const key = String(keys[0] ?? '');
    if (!key || key.startsWith('loading::')) return;
    if (key.startsWith('ns::')) {
      onSelectNamespace(key.slice(4));
    } else if (key.startsWith('topic::')) {
      const rest = key.slice(7);
      const sep = rest.indexOf('::');
      if (sep > 0) onSelectTopic(rest.slice(0, sep), rest.slice(sep + 2));
    } else if (key.startsWith('mem::')) {
      const parts = key.split('::');
      if (parts.length >= 4) {
        onSelectMemory(parts[1], parts[2], parts.slice(3).join('::'));
      }
    }
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
      <div style={{ padding: '12px 12px 8px', borderBottom: `1px solid ${token.colorBorderSecondary}` }}>
        <Input
          allowClear
          size="small"
          prefix={<SearchOutlined style={{ color: token.colorTextQuaternary }} />}
          placeholder="搜索主题或记忆内容..."
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
        />
      </div>
      <div style={{ flex: 1, overflowY: 'auto', padding: '8px 6px 20px' }}>
        <Tree
          showIcon
          blockNode
          selectedKeys={selectedKey ? [selectedKey] : []}
          expandedKeys={expandedKeys}
          onExpand={(keys, info) => onExpand(keys, info)}
          onSelect={handleSelect}
          treeData={treeData}
        />
      </div>
    </div>
  );
};
