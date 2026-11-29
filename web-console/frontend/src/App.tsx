import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Badge,
  Breadcrumb,
  Button,
  Card,
  Col,
  ConfigProvider,
  Empty,
  Layout,
  Row,
  Segmented,
  Space,
  Spin,
  Statistic,
  Switch,
  Table,
  Tag,
  theme as antdTheme,
  Typography,
  message,
} from 'antd';
import zhCN from 'antd/locale/zh_CN';
import {
  CodeOutlined,
  DatabaseOutlined,
  FileTextOutlined,
  FolderOutlined,
  MoonOutlined,
  PlusOutlined,
  ReloadOutlined,
  SearchOutlined,
  SunOutlined,
} from '@ant-design/icons';
import { memoryApi } from './api/memoryApi';
import type { ExplorerResponse, MemoryStats, NamespaceSummary, TopicTreeNode } from './types/memory';
import { extractTopics } from './utils/format';
import { SidebarNavigator } from './components/SidebarNavigator';
import { TimelinePointerGraph } from './components/TimelinePointerGraph';
import { MemoryDetailView } from './components/MemoryDetailView';
import { TopicDetailView } from './components/TopicDetailView';
import { RecallPlayground } from './components/RecallPlayground';
import { CommandConsole } from './components/CommandConsole';
import { AddMemoryDrawer } from './components/AddMemoryDrawer';

const { Header, Sider, Content } = Layout;

type WorkspaceMode = 'browse' | 'recall' | 'console';

export const App: React.FC = () => {
  const [darkMode, setDarkMode] = useState(false);
  const [loading, setLoading] = useState(true);
  const [storageMode, setStorageMode] = useState('PostgreSQL');
  const [namespaces, setNamespaces] = useState<NamespaceSummary[]>([]);
  const [cacheByNs, setCacheByNs] = useState<Record<string, ExplorerResponse>>({});
  const [statsByNs, setStatsByNs] = useState<Record<string, MemoryStats>>({});

  const [activeNs, setActiveNs] = useState('default');
  const [activeTopic, setActiveTopic] = useState<string | null>(null);
  const [activeEventId, setActiveEventId] = useState<string | null>(null);
  const [workspaceMode, setWorkspaceMode] = useState<WorkspaceMode>('browse');
  const [expandedKeys, setExpandedKeys] = useState<React.Key[]>([]);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [drawerTopic, setDrawerTopic] = useState('');
  const [drawerEventType, setDrawerEventType] = useState('');

  const loadNsData = useCallback(async (ns: string) => {
    const [exp, stats] = await Promise.all([memoryApi.getExplorer(ns, 150), memoryApi.getStats(ns)]);
    setCacheByNs((prev) => ({ ...prev, [ns]: exp }));
    setStatsByNs((prev) => ({ ...prev, [ns]: stats }));
    return exp;
  }, []);

  const refreshAll = useCallback(async () => {
    setLoading(true);
    try {
      const nsResp = await memoryApi.listNamespaces();
      setStorageMode(nsResp.storageMode);
      setNamespaces(nsResp.namespaces);

      let targetNs = activeNs;
      if (!nsResp.namespaces.some((n) => n.name === targetNs)) {
        const nonEmpty = nsResp.namespaces.find((n) => n.activeCount > 0);
        targetNs = nonEmpty ? nonEmpty.name : nsResp.defaultNamespace;
        setActiveNs(targetNs);
      }

      const exp = await loadNsData(targetNs);
      const topics = extractTopics(exp);
      setExpandedKeys((prev) => {
        const next = new Set<React.Key>(prev);
        next.add(`ns::${targetNs}`);
        topics.slice(0, 2).forEach((t) => next.add(`topic::${targetNs}::${t.label}`));
        return Array.from(next);
      });
    } catch (e) {
      message.error(`加载数据失败: ${(e as Error).message}`);
    } finally {
      setLoading(false);
    }
  }, [activeNs, loadNsData]);

  useEffect(() => {
    refreshAll();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const handleExpand = async (keys: React.Key[], info: { node: { key: React.Key }; expanded: boolean }) => {
    setExpandedKeys(keys);
    const key = String(info.node.key);
    if (info.expanded && key.startsWith('ns::')) {
      const ns = key.slice(4);
      if (!cacheByNs[ns]) {
        await loadNsData(ns);
      }
    }
  };

  const handleSelectNamespace = async (ns: string) => {
    setActiveNs(ns);
    setActiveTopic(null);
    setActiveEventId(null);
    setWorkspaceMode('browse');
    if (!cacheByNs[ns]) {
      await loadNsData(ns);
    }
  };

  const handleSelectTopic = async (ns: string, topic: string) => {
    setActiveNs(ns);
    setActiveTopic(topic);
    setActiveEventId(null);
    setWorkspaceMode('browse');
    if (!cacheByNs[ns]) {
      await loadNsData(ns);
    }
  };

  const handleSelectMemory = async (ns: string, topic: string, eventId: string) => {
    setActiveNs(ns);
    setActiveTopic(topic);
    setActiveEventId(eventId);
    setWorkspaceMode('browse');
    if (!cacheByNs[ns]) {
      await loadNsData(ns);
    }
  };

  const jumpToEventInActiveNs = (eventId: string) => {
    const exp = cacheByNs[activeNs];
    const target = exp?.timeline.find((n) => n.eventId === eventId);
    if (!target) return;
    const topic = target.topicKey || '未归类事件';
    setActiveTopic(topic);
    setActiveEventId(eventId);
    setWorkspaceMode('browse');
    setExpandedKeys((prev) => Array.from(new Set([...prev, `ns::${activeNs}`, `topic::${activeNs}::${topic}`])));
  };

  const handleForget = async (eventId: string) => {
    try {
      const res = await memoryApi.forgetMemory(activeNs, eventId);
      if (res.deleted) {
        message.success(`已软删除 ${eventId}`);
        setActiveEventId(null);
        await refreshAll();
      }
    } catch (e) {
      message.error(`删除失败: ${(e as Error).message}`);
    }
  };

  const openAddDrawer = (topic = '', eventType = '') => {
    setDrawerTopic(topic);
    setDrawerEventType(eventType);
    setDrawerOpen(true);
  };

  const currentExplorer = cacheByNs[activeNs];
  const currentStats = statsByNs[activeNs];
  const currentTopics = useMemo(() => extractTopics(currentExplorer), [currentExplorer]);

  const selectedTreeKey = activeEventId && activeTopic
    ? `mem::${activeNs}::${activeTopic}::${activeEventId}`
    : activeTopic
      ? `topic::${activeNs}::${activeTopic}`
      : `ns::${activeNs}`;

  const renderBrowseContent = () => {
    if (!currentExplorer) {
      return <Empty description="请从左侧选择一个记忆库" />;
    }

    if (activeEventId) {
      const node = currentExplorer.timeline.find((n) => n.eventId === activeEventId);
      if (node) {
        const topicName = node.topicKey || '未归类事件';
        const topicNodes = currentExplorer.timeline.filter((n) => (n.topicKey || '未归类事件') === topicName);
        const ids = new Set(topicNodes.map((n) => n.eventId));
        const topicPointers = currentExplorer.pointers.filter((p) => ids.has(p.from) && ids.has(p.to));
        return (
          <MemoryDetailView
            namespace={activeNs}
            node={node}
            topicNodes={topicNodes}
            topicPointers={topicPointers}
            onJumpToEvent={jumpToEventInActiveNs}
            onAppendCorrection={(topic) => openAddDrawer(topic, 'CORRECTION')}
            onForget={handleForget}
          />
        );
      }
    }

    if (activeTopic) {
      const topicObj = currentTopics.find((t) => t.label === activeTopic);
      if (topicObj) {
        const ids = new Set(topicObj.leaves.map((l) => l.eventId));
        const topicPointers = currentExplorer.pointers.filter((p) => ids.has(p.from) && ids.has(p.to));
        return (
          <TopicDetailView
            topic={topicObj}
            pointers={topicPointers}
            onSelectMemory={jumpToEventInActiveNs}
            onAppendToTopic={(t) => openAddDrawer(t, 'CORRECTION')}
          />
        );
      }
    }

    return (
      <Space direction="vertical" size={16} style={{ width: '100%' }}>
        <Row gutter={[16, 16]}>
          <Col xs={12} md={6}>
            <Card size="small">
              <Statistic title="活跃记忆文件" value={currentStats?.activeEvents ?? 0} />
            </Card>
          </Col>
          <Col xs={12} md={6}>
            <Card size="small">
              <Statistic title="主题文件夹" value={currentTopics.length} />
            </Card>
          </Col>
          <Col xs={12} md={6}>
            <Card size="small">
              <Statistic title="时间轴关联指针" value={currentExplorer.pointerCount} />
            </Card>
          </Col>
          <Col xs={12} md={6}>
            <Card size="small">
              <Statistic title="含向量 (pgvector)" value={currentStats?.withEmbedding ?? 0} />
            </Card>
          </Col>
        </Row>

        <Card size="small" title={`记忆库「${activeNs}」全量时间线与指针总览`}>
          <TimelinePointerGraph
            nodes={currentExplorer.timeline}
            pointers={currentExplorer.pointers}
            selectedId={null}
            onSelectNode={jumpToEventInActiveNs}
          />
        </Card>

        <Card size="small" title="主题文件夹目录">
          <Table<TopicTreeNode>
            rowKey="label"
            size="small"
            pagination={{ pageSize: 10, hideOnSinglePage: true }}
            dataSource={currentTopics}
            onRow={(record) => ({
              onClick: () => handleSelectTopic(activeNs, record.label),
              style: { cursor: 'pointer' },
            })}
            columns={[
              {
                title: '主题文件夹',
                dataIndex: 'label',
                width: 240,
                render: (label: string, r) => (
                  <Space>
                    <FolderOutlined style={{ color: '#1677ff' }} />
                    <strong>{label}</strong>
                    {r.hasCorrection && <Tag color="success">含更正</Tag>}
                  </Space>
                ),
              },
              { title: '记忆数', dataIndex: 'count', width: 90, render: (v: number) => `${v} 条` },
              {
                title: '最新总结',
                dataIndex: 'summary',
                render: (s: string) => <Typography.Text ellipsis={{ tooltip: s }}>{s}</Typography.Text>,
              },
            ]}
          />
        </Card>
      </Space>
    );
  };

  return (
    <ConfigProvider
      locale={zhCN}
      theme={{
        algorithm: darkMode ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm,
        token: {
          colorPrimary: '#1677ff',
          borderRadius: 8,
        },
      }}
    >
      <Layout style={{ height: '100vh', overflow: 'hidden' }}>
        <Header
          style={{
            height: 54,
            lineHeight: '54px',
            padding: '0 20px',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            background: darkMode ? '#141414' : '#ffffff',
            borderBottom: `1px solid ${darkMode ? '#303030' : '#f0f0f0'}`,
          }}
        >
          <Space size={12}>
            <div
              style={{
                width: 30,
                height: 30,
                borderRadius: 8,
                background: 'linear-gradient(135deg, #1677ff, #722ed1)',
                color: '#fff',
                display: 'grid',
                placeItems: 'center',
                fontWeight: 800,
                fontSize: 13,
              }}
            >
              CE
            </div>
            <Typography.Title level={5} style={{ margin: 0 }}>
              ChronoEngram Explorer
            </Typography.Title>
            <Tag color="blue">{storageMode}</Tag>
            <Badge
              status={currentStats?.semanticServiceUp ? 'success' : 'warning'}
              text={
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                  {currentStats?.semanticServiceUp ? '语义侧车在线' : '语义侧车离线'}
                </Typography.Text>
              }
            />
          </Space>

          <Space size={10}>
            <Segmented<WorkspaceMode>
              value={workspaceMode}
              onChange={(val) => setWorkspaceMode(val)}
              options={[
                { label: '数据库浏览', value: 'browse', icon: <DatabaseOutlined /> },
                { label: '召回实验室', value: 'recall', icon: <SearchOutlined /> },
                { label: '命令查询台', value: 'console', icon: <CodeOutlined /> },
              ]}
            />
            <Button type="primary" icon={<PlusOutlined />} onClick={() => openAddDrawer(activeTopic ?? '')}>
              写入记忆
            </Button>
            <Button icon={<ReloadOutlined />} onClick={refreshAll} />
            <Switch
              checked={darkMode}
              onChange={setDarkMode}
              checkedChildren={<MoonOutlined />}
              unCheckedChildren={<SunOutlined />}
            />
          </Space>
        </Header>

        <Layout style={{ minHeight: 0 }}>
          <Sider
            width={300}
            theme={darkMode ? 'dark' : 'light'}
            style={{
              borderRight: `1px solid ${darkMode ? '#303030' : '#f0f0f0'}`,
              overflow: 'hidden',
            }}
          >
            <SidebarNavigator
              namespaces={namespaces}
              cacheByNs={cacheByNs}
              selectedKey={selectedTreeKey}
              expandedKeys={expandedKeys}
              onExpand={handleExpand}
              onSelectNamespace={handleSelectNamespace}
              onSelectTopic={handleSelectTopic}
              onSelectMemory={handleSelectMemory}
            />
          </Sider>

          <Layout style={{ minWidth: 0 }}>
            <div
              style={{
                padding: '10px 24px',
                borderBottom: `1px solid ${darkMode ? '#303030' : '#f0f0f0'}`,
                background: darkMode ? '#141414' : '#fafafa',
              }}
            >
              <Breadcrumb
                items={[
                  {
                    title: (
                      <a onClick={() => handleSelectNamespace(activeNs)}>
                        <DatabaseOutlined /> {activeNs}
                      </a>
                    ),
                  },
                  ...(workspaceMode === 'browse' && activeTopic
                    ? [
                        {
                          title: (
                            <a onClick={() => handleSelectTopic(activeNs, activeTopic)}>
                              <FolderOutlined /> {activeTopic}
                            </a>
                          ),
                        },
                      ]
                    : []),
                  ...(workspaceMode === 'browse' && activeEventId
                    ? [
                        {
                          title: (
                            <span>
                              <FileTextOutlined /> {activeEventId}
                            </span>
                          ),
                        },
                      ]
                    : []),
                  ...(workspaceMode === 'recall' ? [{ title: 'ContextPack 召回实验室' }] : []),
                  ...(workspaceMode === 'console' ? [{ title: '命令查询台 (Console)' }] : []),
                ]}
              />
            </div>

            <Content style={{ padding: 20, overflowY: 'auto' }}>
              <Spin spinning={loading}>
                {workspaceMode === 'browse' && renderBrowseContent()}
                {workspaceMode === 'recall' && (
                  <RecallPlayground namespace={activeNs} onSelectMemory={jumpToEventInActiveNs} />
                )}
                {workspaceMode === 'console' && (
                  <CommandConsole namespace={activeNs} onDataMutated={refreshAll} />
                )}
              </Spin>
            </Content>
          </Layout>
        </Layout>

        <AddMemoryDrawer
          open={drawerOpen}
          namespace={activeNs}
          initialTopic={drawerTopic}
          initialEventType={drawerEventType}
          onClose={() => setDrawerOpen(false)}
          onCreated={async (saved) => {
            await refreshAll();
            handleSelectMemory(activeNs, saved.topicKey || '未归类事件', saved.eventId);
          }}
        />
      </Layout>
    </ConfigProvider>
  );
};

export default App;
