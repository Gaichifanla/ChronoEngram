import React from 'react';
import { Empty, Tag, theme, Typography } from 'antd';
import type { MemoryNodeDto, PointerEdge } from '../types/memory';
import { EVENT_TYPE_META, formatShortDate, RELATION_COLORS } from '../utils/format';

interface Props {
  nodes: MemoryNodeDto[];
  pointers: PointerEdge[];
  selectedId?: string | null;
  onSelectNode: (eventId: string) => void;
}

export const TimelinePointerGraph: React.FC<Props> = ({
  nodes,
  pointers,
  selectedId,
  onSelectNode,
}) => {
  const { token } = theme.useToken();

  if (!nodes.length) {
    return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无时间线记忆节点" />;
  }

  const cardW = 208;
  const gap = 42;
  const padX = 20;
  const stageW = Math.max(700, padX * 2 + nodes.length * cardW + (nodes.length - 1) * gap);

  const posById: Record<string, { x: number; cx: number; idx: number }> = {};
  nodes.forEach((n, idx) => {
    const x = padX + idx * (cardW + gap);
    posById[n.eventId] = { x, cx: x + cardW / 2, idx };
  });

  const prevSet = new Set<string>();
  const nextSet = new Set<string>();
  pointers.forEach((p) => {
    if (p.to === selectedId) prevSet.add(p.from);
    if (p.from === selectedId) nextSet.add(p.to);
  });

  return (
    <div
      style={{
        overflowX: 'auto',
        overflowY: 'hidden',
        background: token.colorBgLayout,
        border: `1px solid ${token.colorBorderSecondary}`,
        borderRadius: token.borderRadiusLG,
        padding: '12px 14px 16px',
      }}
    >
      <div style={{ position: 'relative', width: stageW, height: 212 }}>
        <svg
          width={stageW}
          height={212}
          style={{ position: 'absolute', top: 0, left: 0, pointerEvents: 'none', overflow: 'visible' }}
        >
          <defs>
            {Object.entries(RELATION_COLORS).map(([key, color]) => (
              <marker
                key={key}
                id={`antd-arrow-${key}`}
                viewBox="0 0 10 10"
                refX="8"
                refY="5"
                markerWidth="6"
                markerHeight="6"
                orient="auto-start-reverse"
              >
                <path d="M 0 1 L 10 5 L 0 9 z" fill={color} />
              </marker>
            ))}
          </defs>
          <line
            x1={padX}
            y1={142}
            x2={stageW - padX}
            y2={142}
            stroke={token.colorBorder}
            strokeWidth={2}
            strokeDasharray="4 4"
          />
          {pointers.map((p, idx) => {
            const a = posById[p.from];
            const b = posById[p.to];
            if (!a || !b) return null;
            const active = !selectedId || p.from === selectedId || p.to === selectedId;
            const color = RELATION_COLORS[p.type] ?? token.colorPrimary;
            const arcH = Math.min(76, 26 + Math.abs(b.idx - a.idx) * 20 + (idx % 2) * 8);
            const y = 88;
            const midX = (a.cx + b.cx) / 2;
            const ctrlY = y - arcH;
            const midY = y - arcH * 0.56;
            const opacity = active ? 1 : 0.25;
            const markerId = p.type in RELATION_COLORS ? p.type : 'SAME_TOPIC';

            return (
              <g key={`${p.from}-${p.to}-${idx}`} opacity={opacity}>
                <path
                  d={`M ${a.cx} ${y} Q ${midX} ${ctrlY} ${b.cx} ${y}`}
                  fill="none"
                  stroke={color}
                  strokeWidth={active ? 2.4 : 1.5}
                  markerEnd={`url(#antd-arrow-${markerId})`}
                />
                <rect
                  x={midX - 30}
                  y={midY - 8}
                  width={60}
                  height={16}
                  rx={4}
                  fill={token.colorBgContainer}
                  stroke={color}
                  strokeWidth={0.8}
                />
                <text
                  x={midX}
                  y={midY + 3.5}
                  textAnchor="middle"
                  fill={color}
                  fontSize={10}
                  fontWeight={600}
                >
                  {p.type}
                </text>
              </g>
            );
          })}
        </svg>

        {nodes.map((n) => {
          const pos = posById[n.eventId];
          const isSelected = n.eventId === selectedId;
          const isPrev = prevSet.has(n.eventId);
          const isNext = nextSet.has(n.eventId);
          const meta = EVENT_TYPE_META[n.eventType] ?? EVENT_TYPE_META.OBSERVATION;

          let borderColor = token.colorBorderSecondary;
          let boxShadow = token.boxShadowTertiary;
          if (isSelected) {
            borderColor = token.colorPrimary;
            boxShadow = `0 0 0 2px ${token.colorPrimaryBgHover}`;
          } else if (isPrev) {
            borderColor = '#722ed1';
          } else if (isNext) {
            borderColor = '#52c41a';
          }

          return (
            <div
              key={n.eventId}
              onClick={() => onSelectNode(n.eventId)}
              style={{
                position: 'absolute',
                top: 90,
                left: pos.x,
                width: cardW,
                background: token.colorBgContainer,
                border: `1.5px ${n.superseded ? 'dashed' : 'solid'} ${borderColor}`,
                borderRadius: token.borderRadius,
                padding: '9px 11px',
                cursor: 'pointer',
                opacity: n.superseded && !isSelected ? 0.72 : 1,
                boxShadow,
                transition: 'all 0.16s ease',
              }}
            >
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 4 }}>
                <Typography.Text type="secondary" style={{ fontSize: 11, fontWeight: 600 }}>
                  {formatShortDate(n.occurredStart)}
                </Typography.Text>
                <Tag color={meta.antColor} style={{ marginInlineEnd: 0, fontSize: 10, lineHeight: '16px' }}>
                  {n.eventType}
                </Tag>
              </div>
              <Typography.Paragraph
                ellipsis={{ rows: 2 }}
                style={{ marginBottom: 0, fontSize: 12.5, lineHeight: 1.45 }}
              >
                {n.content}
              </Typography.Paragraph>
            </div>
          );
        })}
      </div>
    </div>
  );
};
