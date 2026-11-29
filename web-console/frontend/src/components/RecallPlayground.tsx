import React, { useState } from 'react';
import { Alert, Card, Col, Empty, Input, Progress, Row, Slider, Space, Table, Tag, Typography, message } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { memoryApi } from '../api/memoryApi';
import type { ContextPackResponse, SelectedMemoryDto } from '../types/memory';
import { EVENT_TYPE_META } from '../utils/format';

interface Props {
  namespace: string;
  onSelectMemory: (eventId: string) => void;
}

export const RecallPlayground: React.FC<Props> = ({ namespace, onSelectMemory }) => {
  const [cue, setCue] = useState('');
  const [topK, setTopK] = useState(5);
  const [maxTokens, setMaxTokens] = useState(800);
  const [loading, setLoading] = useState(false);
  const [pack, setPack] = useState<ContextPackResponse | null>(null);

  const run = async (queryText?: string) => {
    const target = (queryText ?? cue).trim();
    if (!target) {
      message.warning('请输入召回线索');
      return;
    }
    setLoading(true);
    try {
      const res = await memoryApi.recall(namespace, { cue: target, topK, maxTokens });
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
      title: '记忆内容与理由（点击定位记忆文件）',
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
          placeholder="输入自然语言问题或线索，例如：墨大夫对韩立是什么居心 / 订单服务迁移计划"
          value={cue}
          onChange={(e) => setCue(e.target.value)}
          onSearch={(v) => run(v)}
        />
        <Row gutter={24} style={{ marginTop: 16 }}>
          <Col xs={24} sm={12}>
            <Typography.Text type="secondary">Top-K 上限：<strong>{topK}</strong></Typography.Text>
            <Slider min={1} max={15} value={topK} onChange={setTopK} />
          </Col>
          <Col xs={24} sm={12}>
            <Typography.Text type="secondary">Token 预算上限：<strong>{maxTokens}</strong></Typography.Text>
            <Slider min={100} max={3000} step={50} value={maxTokens} onChange={setMaxTokens} />
          </Col>
        </Row>
      </Card>

      {pack && (
        <Card
          title={
            <Space>
              <span>ContextPack 结果</span>
              {pack.abstained ? (
                <Tag color="default">低证据拒答 (Abstained)</Tag>
              ) : (
                <Tag color="success">命中 {pack.selectedMemories.length} 条</Tag>
              )}
              {pack.truncated && <Tag color="warning">已按预算裁剪</Tag>}
            </Space>
          }
        >
          {pack.abstained || pack.selectedMemories.length === 0 ? (
            <Empty
              description={
                <span>
                  未在「{namespace}」找到足够证据支撑「{pack.cue}」，已拒绝召回（0 tokens），防止大模型产生幻觉。
                </span>
              }
            />
          ) : (
            <>
              <div style={{ marginBottom: 14 }}>
                <Typography.Text type="secondary" style={{ fontSize: 12.5 }}>
                  Token 预算消耗：<strong>{pack.totalEstimatedTokens}</strong> / {pack.maxTokens} tokens
                </Typography.Text>
                <Progress percent={pct} size="small" status={pack.truncated ? 'active' : 'normal'} />
              </div>
              <Table
                rowKey="eventId"
                size="small"
                pagination={false}
                columns={columns}
                dataSource={pack.selectedMemories}
                onRow={(record) => ({
                  onClick: () => onSelectMemory(record.eventId),
                  style: { cursor: 'pointer' },
                })}
              />
            </>
          )}
        </Card>
      )}

      {!pack && (
        <Alert
          type="info"
          showIcon
          message="支持 RRF 多路融合 + 时间轴最新更正置顶 + Token 预算裁剪 + 低证据拒答"
          description="点击命中结果中的任意一行，即可直接跳转到左侧树对应的记忆文件查看完整时间线与前后指针。"
        />
      )}
    </Space>
  );
};
