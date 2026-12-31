import React, { useState } from 'react';
import {
  Alert,
  Card,
  Col,
  Empty,
  Input,
  Progress,
  Row,
  Segmented,
  Select,
  Slider,
  Space,
  Table,
  Tag,
  Typography,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { memoryApi } from '../api/memoryApi';
import type { ContextPackResponse, SelectedMemoryDto } from '../types/memory';
import { EVENT_TYPE_META } from '../utils/format';

interface Props {
  namespace: string;
  onSelectMemory: (eventId: string) => void;
}

const RELATION_OPTIONS = [
  { label: 'CO_OCCUR (共现)', value: 'CO_OCCUR' },
  { label: 'TEMPORAL (时序)', value: 'TEMPORAL' },
  { label: 'CORRECTION (更正)', value: 'CORRECTION' },
];

const EVENT_TYPE_OPTIONS = [
  'OBSERVATION',
  'ACTION',
  'CONFIRMATION',
  'CORRECTION',
  'UPDATE',
].map((v) => ({ label: v, value: v }));

function splitCommaList(raw: string): string[] {
  return raw
    .split(/[,，\s]+/)
    .map((s) => s.trim())
    .filter(Boolean);
}

export const RecallPlayground: React.FC<Props> = ({ namespace, onSelectMemory }) => {
  const [cue, setCue] = useState('');
  const [topK, setTopK] = useState(5);
  const [maxTokens, setMaxTokens] = useState(800);
  const [mode, setMode] = useState<'AUTO' | 'FAST' | 'DEEP'>('AUTO');
  const [relationKinds, setRelationKinds] = useState<string[]>([]);
  const [entityInput, setEntityInput] = useState('');
  const [tagInput, setTagInput] = useState('');
  const [eventTypes, setEventTypes] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [pack, setPack] = useState<ContextPackResponse | null>(null);

  const run = async (queryText?: string) => {
    const target = (queryText ?? cue).trim();
    const entities = splitCommaList(entityInput);
    const tags = splitCommaList(tagInput);
    if (!target && entities.length === 0) {
      message.warning('请输入召回线索或至少一个实体线索');
      return;
    }
    setLoading(true);
    try {
      const res = await memoryApi.recall(namespace, {
        cue: target,
        topK,
        maxTokens,
        mode,
        relationKinds: relationKinds.length > 0 ? relationKinds : undefined,
        entities: entities.length > 0 ? entities : undefined,
        tags: tags.length > 0 ? tags : undefined,
        eventTypes: eventTypes.length > 0 ? eventTypes : undefined,
      });
      setPack(res);
    } catch (e) {
      message.error(`召回失败: ${(e as Error).message}`);
    } finally {
      setLoading(false);
    }
  };

  const columns: ColumnsType<SelectedMemoryDto> = [
    { title: '#', width: 46, render: (_v, _r, i) => <strong>{i + 1}</strong> },
    {
      title: '类型',
      dataIndex: 'eventType',
      width: 135,
      render: (t: SelectedMemoryDto['eventType']) => {
        const meta = EVENT_TYPE_META[t] ?? EVENT_TYPE_META.OBSERVATION;
        return <Tag color={meta.antColor}>{t}</Tag>;
      },
    },
    {
      title: '记忆内容与联想路径（点击定位记忆文件）',
      dataIndex: 'originalContent',
      render: (text: string, record) => (
        <div>
          <Typography.Text delete={record.superseded}>{text}</Typography.Text>
          {record.superseded && (
            <div style={{ marginTop: 4 }}>
              <Tag color="warning">已被更正</Tag>
              <Typography.Text type="warning" style={{ fontSize: 12 }}>
                最新：{record.latestCorrectionContent}
              </Typography.Text>
            </div>
          )}
          {record.recallPath && record.recallPath.length > 0 && (
            <div style={{ marginTop: 4 }}>
              <Space size={4} wrap>
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                  路径：
                </Typography.Text>
                {record.recallPath.map((node, idx) => (
                  <Tag key={`${node}-${idx}`} color="geekblue" style={{ marginInlineEnd: 0 }}>
                    {node}
                  </Tag>
                ))}
              </Space>
            </div>
          )}
          <div style={{ marginTop: 2 }}>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {record.matchReason}
            </Typography.Text>
          </div>
        </div>
      ),
    },
    {
      title: '分数 / Tokens',
      width: 130,
      render: (_v, r) => (
        <Space direction="vertical" size={0}>
          <Typography.Text strong>{r.score}</Typography.Text>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            ~{r.estimatedTokens} tokens
          </Typography.Text>
        </Space>
      ),
    },
  ];

  const pct = pack ? Math.min(100, Math.round((pack.totalEstimatedTokens / pack.maxTokens) * 100)) : 0;

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Card title={`ContextPack 召回实验室（当前库：${namespace}）`}>
        <Input.Search
          size="large"
          enterButton="执行召回"
          loading={loading}
          placeholder="输入自然语言问题或线索（可留空并仅用下方实体线索多跳检索）"
          value={cue}
          onChange={(e) => setCue(e.target.value)}
          onSearch={(v) => run(v)}
        />
        <Row gutter={[16, 12]} style={{ marginTop: 16 }}>
          <Col xs={24} md={8}>
            <Typography.Text type="secondary" style={{ display: 'block', marginBottom: 6 }}>
              扩散深度模式
            </Typography.Text>
            <Segmented
              block
              value={mode}
              onChange={(v) => setMode(v as 'AUTO' | 'FAST' | 'DEEP')}
              options={[
                { label: 'AUTO', value: 'AUTO' },
                { label: 'FAST (2跳)', value: 'FAST' },
                { label: 'DEEP (3跳)', value: 'DEEP' },
              ]}
            />
          </Col>
          <Col xs={24} md={8}>
            <Typography.Text type="secondary" style={{ display: 'block', marginBottom: 6 }}>
              关系视角过滤 (relationKinds)
            </Typography.Text>
            <Select
              mode="multiple"
              allowClear
              style={{ width: '100%' }}
              placeholder="默认全部关系视角"
              options={RELATION_OPTIONS}
              value={relationKinds}
              onChange={setRelationKinds}
            />
          </Col>
          <Col xs={24} md={8}>
            <Typography.Text type="secondary" style={{ display: 'block', marginBottom: 6 }}>
              事件类型过滤 (eventTypes)
            </Typography.Text>
            <Select
              mode="multiple"
              allowClear
              style={{ width: '100%' }}
              placeholder="默认全部事件类型"
              options={EVENT_TYPE_OPTIONS}
              value={eventTypes}
              onChange={setEventTypes}
            />
          </Col>
          <Col xs={24} md={12}>
            <Typography.Text type="secondary" style={{ display: 'block', marginBottom: 6 }}>
              多实体联合线索 (entities，逗号分隔)
            </Typography.Text>
            <Input
              allowClear
              placeholder="例如：陈明, Redis, 极光网关"
              value={entityInput}
              onChange={(e) => setEntityInput(e.target.value)}
            />
          </Col>
          <Col xs={24} md={12}>
            <Typography.Text type="secondary" style={{ display: 'block', marginBottom: 6 }}>
              标签硬过滤 (tags，逗号分隔)
            </Typography.Text>
            <Input
              allowClear
              placeholder="例如：架构, 故障"
              value={tagInput}
              onChange={(e) => setTagInput(e.target.value)}
            />
          </Col>
          <Col xs={24} sm={12}>
            <Typography.Text type="secondary">
              Top-K 上限：<strong>{topK}</strong>
            </Typography.Text>
            <Slider min={1} max={15} value={topK} onChange={setTopK} />
          </Col>
          <Col xs={24} sm={12}>
            <Typography.Text type="secondary">
              Token 预算上限：<strong>{maxTokens}</strong>
            </Typography.Text>
            <Slider min={100} max={3000} step={50} value={maxTokens} onChange={setMaxTokens} />
          </Col>
        </Row>
      </Card>

      {pack && (
        <Card
          title={
            <Space>
              <span>ContextPack 结果</span>
              {pack.mode && <Tag color="blue">{pack.mode}</Tag>}
              {pack.abstained ? (
                <Tag color="default">低证据拒答 (Abstained)</Tag>
              ) : (
                <Tag color="success">命中 {pack.selectedMemories.length} 条</Tag>
              )}
              {pack.truncated && <Tag color="warning">已按预算裁剪</Tag>}
            </Space>
          }
          extra={
            <Space>
              <Typography.Text type="secondary">
                预算占用：{pack.totalEstimatedTokens} / {pack.maxTokens} tokens
              </Typography.Text>
              <Progress percent={pct} size="small" style={{ width: 100 }} />
            </Space>
          }
        >
          {pack.abstained || pack.selectedMemories.length === 0 ? (
            <Alert
              type="info"
              showIcon
              message="证据不足，引擎已主动拒答（abstained = true）"
              description="当前线索或过滤条件未命中足够强度的关联记忆，可切换 DEEP 模式或放宽过滤条件重试。"
            />
          ) : (
            <Table
              rowKey="eventId"
              size="middle"
              pagination={false}
              columns={columns}
              dataSource={pack.selectedMemories}
              onRow={(record) => ({
                style: { cursor: 'pointer' },
                onClick: () => onSelectMemory(record.eventId),
              })}
            />
          )}
        </Card>
      )}

      {!pack && (
        <Card>
          <Empty description="输入线索或实体并执行召回，查看稀疏联想扩散路径、视角过滤与最新更正置顶效果" />
        </Card>
      )}
    </Space>
  );
};
