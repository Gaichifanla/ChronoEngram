import React, { useEffect, useState } from 'react';
import { Button, Drawer, Form, Input, Select, Space, message } from 'antd';
import { memoryApi } from '../api/memoryApi';
import type { MemoryNodeDto } from '../types/memory';

interface Props {
  open: boolean;
  namespace: string;
  initialTopic?: string;
  initialEventType?: string;
  onClose: () => void;
  onCreated: (saved: MemoryNodeDto) => Promise<void>;
}

export const AddMemoryDrawer: React.FC<Props> = ({
  open,
  namespace,
  initialTopic,
  initialEventType,
  onClose,
  onCreated,
}) => {
  const [form] = Form.useForm();
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (open) {
      form.setFieldsValue({
        content: '',
        topic: initialTopic ?? '',
        eventType: initialEventType ?? '',
        entities: '',
      });
    }
  }, [open, initialTopic, initialEventType, form]);

  const handleFinish = async (values: {
    content: string;
    topic?: string;
    eventType?: string;
    entities?: string;
  }) => {
    setSubmitting(true);
    try {
      const entities = (values.entities ?? '')
        .split(/[,，]/)
        .map((s) => s.trim())
        .filter(Boolean);
      const saved = await memoryApi.addMemory(namespace, {
        content: values.content.trim(),
        topic: values.topic?.trim() || undefined,
        eventType: values.eventType || undefined,
        entities,
      });
      message.success(`已写入 [${saved.eventType}] topic=${saved.topicKey}`);
      await onCreated(saved);
      onClose();
    } catch (e) {
      message.error(`写入失败: ${(e as Error).message}`);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Drawer
      title={`写入新记忆事件（目标库：${namespace}）`}
      width={480}
      open={open}
      onClose={onClose}
      destroyOnClose
      extra={
        <Space>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" loading={submitting} onClick={() => form.submit()}>
            确认写入
          </Button>
        </Space>
      }
    >
      <Form form={form} layout="vertical" onFinish={handleFinish}>
        <Form.Item
          name="content"
          label="自然语言记忆内容"
          rules={[{ required: true, message: '请输入记忆内容' }]}
        >
          <Input.TextArea
            rows={4}
            placeholder="例如：2026年11月29日更正：订单服务迁移推迟到2027年1月15日，双写方案改为CDC同步。"
          />
        </Form.Item>
        <Form.Item
          name="topic"
          label="主题文件夹 Topic（可选）"
          extra="更正或确认旧记忆时，传入相同的 Topic 即可自动串联时间轴指针。"
        >
          <Input placeholder="例如：订单服务迁移 / 韩立境界修炼" />
        </Form.Item>
        <Form.Item name="eventType" label="事件类型">
          <Select
            options={[
              { value: '', label: '自动识别（规则引擎）' },
              { value: 'OBSERVATION', label: 'OBSERVATION（初次观察）' },
              { value: 'CONFIRMATION', label: 'CONFIRMATION（确认）' },
              { value: 'CORRECTION', label: 'CORRECTION（更正）' },
              { value: 'UPDATE', label: 'UPDATE（更新）' },
            ]}
          />
        </Form.Item>
        <Form.Item name="entities" label="关键实体（逗号分隔，可选）">
          <Input placeholder="订单服务, PostgreSQL, CDC" />
        </Form.Item>
      </Form>
    </Drawer>
  );
};
