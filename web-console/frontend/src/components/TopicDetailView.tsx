import React from 'react';
import { Button, Card, Space, Table, Tag, Typography } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlusOutlined } from '@ant-design/icons';
import type { MemoryNodeDto, PointerEdge, TopicTreeNode } from '../types/memory';
import { EVENT_TYPE_META, formatShortDate } from '../utils/format';
import { TimelinePointerGraph } from './TimelinePointerGraph';

interface Props {
  topic: TopicTreeNode;
  pointers: PointerEdge[];
  onSelectMemory: (eventId: string) => void;
  onAppendToTopic: (topicLabel: string) => void;
}

export const TopicDetailView: React.FC<Props> = ({
  topic,
  pointers,
  onSelectMemory,
  onAppendToTopic,
}) => {
  const columns: ColumnsType<MemoryNodeDto> = [
    {
      title: '事件类型',
      dataIndex: 'eventType',
      width: 145,
      render: (type: MemoryNodeDto['eventType']) => {
        const meta = EVENT_TYPE_META[type] ?? EVENT_TYPE_META.OBSERVATION;
        return <Tag color={meta.antColor}>{type}</Tag>;
      },
    },
    {
      title: '发生时间',
      dataIndex: 'occurredStart',
      width: 120,
      render: (v: string) => formatShortDate(v),
    },
    {
      title: '记忆原文（点击打开详情）',
      dataIndex: 'content',
      render: (text: string, record) => (
        <Typography.Text delete={Boolean(record.superseded)} type={record.superseded ? 'secondary' : undefined}>
          {text}
        </Typography.Text>
      ),
    },
    {
      title: '状态',
      dataIndex: 'superseded',
      width: 100,
      render: (superseded: boolean) =>
        superseded ? <Tag color="warning">已被更正</Tag> : <Tag color="success">当前有效</Tag>,
    },
  ];

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Card
        title={
          <Space>
            <span>主题节点总结：{topic.label}</span>
            {topic.hasCorrection ? <Tag color="success">含最新更正</Tag> : <Tag color="blue">观测记录</Tag>}
          </Space>
        }
        extra={
          <Button type="primary" icon={<PlusOutlined />} onClick={() => onAppendToTopic(topic.label)}>
            向该主题追加更正 / 记录
          </Button>
        }
      >
        <Typography.Paragraph style={{ marginBottom: 0, fontSize: 14.5 }}>
          {topic.summary}
        </Typography.Paragraph>
      </Card>

      <Card size="small" title="主题时间线与演进指针">
        <TimelinePointerGraph
          nodes={topic.leaves}
          pointers={pointers}
          selectedId={null}
          onSelectNode={onSelectMemory}
        />
      </Card>

      <Card size="small" title={`叶子记忆列表（共 ${topic.leaves.length} 条）`}>
        <Table
          rowKey="eventId"
          size="small"
          pagination={{ pageSize: 10, hideOnSinglePage: true }}
          columns={columns}
          dataSource={topic.leaves}
          onRow={(record) => ({
            onClick: () => onSelectMemory(record.eventId),
            style: { cursor: 'pointer' },
          })}
        />
      </Card>
    </Space>
  );
};
