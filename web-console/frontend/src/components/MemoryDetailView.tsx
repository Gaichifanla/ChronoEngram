import React from 'react';
import { Alert, Button, Card, Descriptions, Popconfirm, Space, Tag, Typography } from 'antd';
import {
  ArrowLeftOutlined,
  ArrowRightOutlined,
  DeleteOutlined,
  EditOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import type { MemoryNodeDto, PointerEdge } from '../types/memory';
import { EVENT_TYPE_META, formatDateTime } from '../utils/format';
import { TimelinePointerGraph } from './TimelinePointerGraph';

interface Props {
  namespace: string;
  node: MemoryNodeDto;
  topicNodes: MemoryNodeDto[];
  topicPointers: PointerEdge[];
  onJumpToEvent: (eventId: string) => void;
  onAppendCorrection: (topic: string) => void;
  onForget: (eventId: string) => void;
}

export const MemoryDetailView: React.FC<Props> = ({
  namespace,
  node,
  topicNodes,
  topicPointers,
  onJumpToEvent,
  onAppendCorrection,
  onForget,
}) => {
  const topicName = node.topicKey || '未归类事件';
  const meta = EVENT_TYPE_META[node.eventType] ?? EVENT_TYPE_META.OBSERVATION;

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Card
        size="small"
        title={`所属主题「${topicName}」时序指针图`}
        extra={
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            点击节点即可沿指针切换记忆文件
          </Typography.Text>
        }
      >
        <TimelinePointerGraph
          nodes={topicNodes}
          pointers={topicPointers}
          selectedId={node.eventId}
          onSelectNode={onJumpToEvent}
        />
      </Card>

      <Card
        title={
          <Space>
            <span>记忆记录详情</span>
            <Tag color={meta.antColor}>{meta.label}</Tag>
          </Space>
        }
        extra={
          <Space>
            <Button icon={<EditOutlined />} onClick={() => onAppendCorrection(topicName)}>
              追加更正
            </Button>
            <Popconfirm
              title="确认软删除这条记忆吗？"
              description="软删除后将不再参与检索与时间轴展示。"
              okText="确认遗忘"
              cancelText="取消"
              okButtonProps={{ danger: true }}
              onConfirm={() => onForget(node.eventId)}
            >
              <Button danger icon={<DeleteOutlined />}>
                遗忘
              </Button>
            </Popconfirm>
          </Space>
        }
      >
        {node.superseded && node.supersededByEventId && (
          <Alert
            type="warning"
            showIcon
            style={{ marginBottom: 16 }}
            message="该记忆已被后续更正记录取代"
            action={
              <Button
                size="small"
                type="primary"
                icon={<ThunderboltOutlined />}
                onClick={() => onJumpToEvent(node.supersededByEventId!)}
              >
                跳到最新更正
              </Button>
            }
          />
        )}

        <Typography.Paragraph
          style={{
            fontSize: 15,
            lineHeight: 1.75,
            padding: '14px 16px',
            borderRadius: 8,
            background: 'rgba(128, 128, 128, 0.06)',
            marginBottom: 16,
          }}
        >
          {node.content}
        </Typography.Paragraph>

        <Space wrap style={{ marginBottom: 16 }}>
          <Typography.Text type="secondary">关联指针：</Typography.Text>
          {(node.prevPointers ?? []).length > 0 ? (
            node.prevPointers!.map((p) => (
              <Button
                key={`prev-${p.from}`}
                size="small"
                icon={<ArrowLeftOutlined />}
                onClick={() => onJumpToEvent(p.from)}
              >
                前驱 [{p.type}] · {p.from.slice(-6)}
              </Button>
            ))
          ) : (
            <Tag>时间轴起点（无前驱）</Tag>
          )}
          {(node.nextPointers ?? []).length > 0 ? (
            node.nextPointers!.map((p) => (
              <Button
                key={`next-${p.to}`}
                size="small"
                type="dashed"
                icon={<ArrowRightOutlined />}
                onClick={() => onJumpToEvent(p.to)}
              >
                后继 [{p.type}] · {p.to.slice(-6)}
              </Button>
            ))
          ) : (
            <Tag color="green">当前最新节点（无后继）</Tag>
          )}
        </Space>

        <Descriptions bordered size="small" column={{ xs: 1, sm: 2 }}>
          <Descriptions.Item label="Event ID">
            <Typography.Text code copyable>
              {node.eventId}
            </Typography.Text>
          </Descriptions.Item>
          <Descriptions.Item label="记忆库 / 主题">
            {namespace} / <strong>{topicName}</strong>
          </Descriptions.Item>
          <Descriptions.Item label="发生时间 (Occurred)">
            <strong>{formatDateTime(node.occurredStart)}</strong> ({node.occurredPrecision})
          </Descriptions.Item>
          <Descriptions.Item label="得知时间 (Learned)">
            {formatDateTime(node.learnedAt)}
          </Descriptions.Item>
          <Descriptions.Item label="来源 / 置信度">
            {node.source} · {Number(node.confidence).toFixed(2)}
          </Descriptions.Item>
          <Descriptions.Item label="pgvector 向量">
            {node.hasEmbedding ? <Tag color="success">已索引 (512d)</Tag> : <Tag>未生成</Tag>}
          </Descriptions.Item>
          <Descriptions.Item label="实体 (Entities)" span={2}>
            {(node.entities ?? []).length > 0 ? (
              <Space wrap size={4}>
                {node.entities.map((e) => (
                  <Tag key={e}>{e}</Tag>
                ))}
              </Space>
            ) : (
              '-'
            )}
          </Descriptions.Item>
        </Descriptions>
      </Card>
    </Space>
  );
};
