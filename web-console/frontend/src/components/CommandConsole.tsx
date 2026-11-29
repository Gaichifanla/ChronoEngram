import React, { useState } from 'react';
import { Button, Card, Empty, Input, Space, Tag, theme, Typography, message } from 'antd';
import { CheckCircleOutlined, CloseCircleOutlined, PlayCircleOutlined } from '@ant-design/icons';
import { memoryApi } from '../api/memoryApi';
import type { ConsoleCommandResult } from '../types/memory';

interface Props {
  namespace: string;
  onDataMutated: () => Promise<void>;
}

const DEFAULT_SCRIPT =
  '-- 支持多行批量执行（Cmd+Enter 或 Ctrl+Enter 直接运行）\nstats\nrecent 5\nsearch 韩立现在什么境界';

export const CommandConsole: React.FC<Props> = ({ namespace, onDataMutated }) => {
  const { token } = theme.useToken();
  const [script, setScript] = useState(DEFAULT_SCRIPT);
  const [loading, setLoading] = useState(false);
  const [results, setResults] = useState<ConsoleCommandResult[]>([]);

  const execute = async () => {
    if (!script.trim()) {
      message.warning('请输入至少一条语句');
      return;
    }
    setLoading(true);
    try {
      const res = await memoryApi.runConsole(namespace, script);
      setResults(res.results ?? []);
      if (res.mutated) {
        await onDataMutated();
        message.success('数据已变更，左侧资源树已同步刷新');
      }
    } catch (e) {
      message.error(`执行失败: ${(e as Error).message}`);
    } finally {
      setLoading(false);
    }
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Card
        title={`命令查询台（目标库：${namespace}）`}
        extra={
          <Space wrap size={6}>
            <Tag
              style={{ cursor: 'pointer' }}
              onClick={() =>
                setScript('add 张三上周一离职，我今天才知道。\nadd HR今天确认张三已经离职。\ntimeline 张三离职')
              }
            >
              示例：写入+时间轴
            </Tag>
            <Tag
              style={{ cursor: 'pointer' }}
              onClick={() => setScript('search 墨大夫对韩立是什么居心 --k 3\ntimeline 墨大夫与夺舍真相')}
            >
              示例：检索+纠错
            </Tag>
            <Tag style={{ cursor: 'pointer' }} onClick={() => setScript('help')}>
              help
            </Tag>
            <Button type="primary" icon={<PlayCircleOutlined />} loading={loading} onClick={execute}>
              运行语句 (⌘+Enter)
            </Button>
          </Space>
        }
      >
        <Input.TextArea
          rows={6}
          value={script}
          onChange={(e) => setScript(e.target.value)}
          onKeyDown={(e) => {
            if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
              e.preventDefault();
              execute();
            }
          }}
          style={{
            fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace',
            fontSize: 13,
          }}
        />
        <Typography.Text type="secondary" style={{ display: 'block', marginTop: 8, fontSize: 12 }}>
          支持语句：add / search / pack / timeline / recent / delete / stats / help（# 或 -- 开头为注释）
        </Typography.Text>
      </Card>

      {results.length === 0 ? (
        <Card>
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="点击「运行语句」或按 ⌘+Enter 查看输出结果" />
        </Card>
      ) : (
        results.map((r, i) => (
          <Card
            key={`${r.command}-${i}`}
            size="small"
            title={
              <Space>
                {r.ok ? (
                  <CheckCircleOutlined style={{ color: token.colorSuccess }} />
                ) : (
                  <CloseCircleOutlined style={{ color: token.colorError }} />
                )}
                <Typography.Text code>{r.command}</Typography.Text>
              </Space>
            }
            extra={<Typography.Text type="secondary">{r.elapsedMs} ms</Typography.Text>}
          >
            <pre
              style={{
                margin: 0,
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-word',
                fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
                fontSize: 12.5,
                lineHeight: 1.6,
                padding: '10px 12px',
                borderRadius: token.borderRadius,
                background: token.colorBgLayout,
                color: r.ok ? token.colorText : token.colorError,
              }}
            >
              {r.output}
            </pre>
          </Card>
        ))
      )}
    </Space>
  );
};
