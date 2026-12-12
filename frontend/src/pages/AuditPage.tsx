import { FilterBar, PageHeader } from '../components/WorkspaceUi'
import { Alert, Button, Card, Empty, Input, Table, Tag, Typography } from 'antd'
import { useInfiniteQuery } from '@tanstack/react-query'
import { useMemo, useState } from 'react'
import { useParams } from 'react-router-dom'
import { apiData, apiHeaders, openApiClient } from '../api/client'
import type { components } from '../api/generated'
import { useAuth } from '../auth/AuthProvider'

type AuditEntry = components['schemas']['Entry']

const auditLabels: Record<string, string> = {
  VOUCHER: '凭证', LEDGER: '账套', ACCOUNT: '科目', PERIOD: '会计期间', OPENING_BALANCE: '期初余额',
  CREATE: '新增', UPDATE: '修改', DELETE: '删除', RESTORE: '恢复', POST: '记账', APPROVE: '审核',
}
export function AuditPage() {
  const { ledgerId = '' } = useParams()
  const { session } = useAuth()
  const [aggregateType, setAggregateType] = useState('')
  const [aggregateId, setAggregateId] = useState('')
  const normalizedType = aggregateType.trim() || undefined
  const normalizedId = aggregateId.trim() || undefined

  const query = useInfiniteQuery({
    queryKey: ['audit', ledgerId, normalizedType, normalizedId],
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/audit', {
      headers: apiHeaders(session!),
      params: {
        path: { ledgerId },
        query: {
          limit: 100,
          cursor: pageParam,
          aggregateType: normalizedType,
          aggregateId: normalizedId,
        },
      },
    })),
    getNextPageParam: (page) => page.hasMore ? page.nextCursor : undefined,
    enabled: Boolean(session && ledgerId),
  })
  const entries = useMemo(() => query.data?.pages.flatMap((page) => page.items) ?? [], [query.data])

  return <section>
    <PageHeader title="审计日志" />
    <Card className="financial-grid-card">
    <FilterBar>
      <Input allowClear aria-label="按对象类型筛选" placeholder="对象类型" value={aggregateType}
        onChange={(event) => setAggregateType(event.target.value)} />
      <Input allowClear aria-label="按对象 ID 筛选" placeholder="对象 ID" value={aggregateId}
        onChange={(event) => setAggregateId(event.target.value)} />
      <Button disabled={!aggregateType && !aggregateId} onClick={() => { setAggregateType(''); setAggregateId('') }}>重置</Button>
    </FilterBar>
    {query.isError && <Alert type="error" message="审计日志读取失败" />}
      <Table<AuditEntry> className="financial-table" size="small" tableLayout="fixed"
        rowKey="id"
        loading={query.isLoading}
        dataSource={entries}
        pagination={false}
        locale={{ emptyText: <Empty description="暂无审计记录" /> }}
        columns={[
          { title: '时间', width: 156, dataIndex: 'createdAt', render: (value: string) => new Date(value).toLocaleString('zh-CN') },
          { title: '对象', render: (_: unknown, row) => <Tag title={row.aggregateType}>{auditLabels[row.aggregateType] || row.aggregateType}</Tag> },
          { title: '操作', dataIndex: 'action', render: (action: string) => <span title={action}>{auditLabels[action] || action}</span> },
          { title: '操作者', dataIndex: 'actorId', render: (id: string) => id ? <Typography.Text title={id} copyable={{ text: id }}>{id.length > 15 ? `${id.slice(0, 4)}…${id.slice(-6)}` : id}</Typography.Text> : '—' },
          { title: '原因', dataIndex: 'reason', render: (reason: string) => reason || '—' },
          { title: '版本', width: 58, dataIndex: 'revision' },
        ]}
      />
      {query.hasNextPage && <div style={{ marginBlock: 16, textAlign: 'center' }}>
        <Button loading={query.isFetchingNextPage} onClick={() => query.fetchNextPage()}>加载更多</Button>
      </div>}
    </Card>
  </section>
}
