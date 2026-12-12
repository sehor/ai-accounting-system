import { DownloadOutlined, PlusOutlined, SearchOutlined, SortAscendingOutlined, UploadOutlined } from '@ant-design/icons'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Alert, App as AntApp, Button, Card, Checkbox, DatePicker, Empty, Input, Modal, Pagination, Space, Table, Tag, Typography, Upload } from 'antd'
import dayjs from 'dayjs'
import { useMemo, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { ApiError, apiData, apiHeaders, apiResponse, createIdempotencyKey, openApiClient } from '../api/client'
import type { components } from '../api/generated'
import { useAuth } from '../auth/AuthProvider'
import { PeriodRangeSelector, usePeriodRangeFilter } from '../components/PeriodSelector'
import { useWorkspaceSearchParams } from '../components/workspaceSearch'
import { useWorkspaceTabs } from '../components/workspaceTabs'
import { isSourceVoucher, isVoucherDeletable, voucherSourceLabel } from '../features/vouchers/source'
import { VoucherRenumberModal } from './VoucherRenumberModal'

type Voucher = components['schemas']['Voucher']
type VoucherLine = components['schemas']['VoucherLineResponse']

type DisplayRow = {
  key: string
  voucher: Voucher
  line: VoucherLine | null
  lineIndex: number
  lineCount: number
}

const amount = (value?: string) => value
  ? Number(value).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  : ''
const periodLabel = (periodCode: string) => `${periodCode.slice(0, 4)}年第${Number(periodCode.slice(5))}期`
const laterDate = (first?: string, second?: string) => first && second
  ? (first > second ? first : second) : (first || second || '')
const earlierDate = (first?: string, second?: string) => first && second
  ? (first < second ? first : second) : (first || second || '')

export function VoucherListPage() {
  const { ledgerId = '' } = useParams()
  const { session } = useAuth()
  const navigate = useNavigate()
  const client = useQueryClient()
  const { closeTab } = useWorkspaceTabs()
  const { message, modal } = AntApp.useApp()
  const [search, setSearch] = useWorkspaceSearchParams()
  const { periods, periodFrom, periodTo, setPeriodRange } = usePeriodRangeFilter(ledgerId)
  const limit = Number(search.get('limit') || 20)
  const offset = Number(search.get('offset') || 0)
  const startDate = search.get('startDate') || ''
  const endDate = search.get('endDate') || ''
  const keyword = search.get('keyword') || ''
  const [selectedKeys, setSelectedKeys] = useState<string[]>([])
  const [bulkAction, setBulkAction] = useState<'approve' | 'delete' | null>(null)
  const [bulkComment, setBulkComment] = useState('')
  const [exportScope, setExportScope] = useState<'range' | 'selected' | null>(null)
  const [renumberOpen, setRenumberOpen] = useState(false)
  const [mergeEntries, setMergeEntries] = useState(false)
  const periodStartDate = periods.data?.find((period) => period.periodCode === periodFrom)?.startDate
  const periodEndDate = periods.data?.find((period) => period.periodCode === periodTo)?.endDate
  const effectiveStartDate = laterDate(periodStartDate, startDate)
  const effectiveEndDate = earlierDate(periodEndDate, endDate)
  const canExportRange = Boolean(effectiveStartDate && effectiveEndDate)
  const rangeLabel = periodFrom && periodTo
    ? `${periodLabel(periodFrom)}${periodFrom === periodTo ? '' : `至${periodLabel(periodTo)}`}`
    : '当前期间范围'

  const query = useQuery({
    queryKey: ['vouchers', ledgerId, periodFrom, periodTo, effectiveStartDate, effectiveEndDate, keyword, limit, offset],
    queryFn: async () => {
      const response = await apiResponse(openApiClient.GET('/v1/ledgers/{ledgerId}/vouchers', {
        headers: apiHeaders(session!),
        params: { path: { ledgerId }, query: { limit, offset, startDate: effectiveStartDate, endDate: effectiveEndDate, keyword } },
      }))
      return { data: response.data, total: Number(response.response.headers.get('X-Total-Count') || response.data.length) }
    },
    enabled: Boolean(session && ledgerId && periodFrom && periodTo && effectiveStartDate && effectiveEndDate),
  })
  const accounts = useQuery({
    queryKey: ['accounts', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/accounts', { headers: apiHeaders(session!), params: { path: { ledgerId } } })),
    enabled: Boolean(session && ledgerId),
  })
  const role = useQuery({
    queryKey: ['ledger-role', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/role', {
      headers: apiHeaders(session!), params: { path: { ledgerId } },
    })),
    enabled: Boolean(session && ledgerId),
  })
  const accountById = useMemo(
    () => new Map((accounts.data || []).map((account) => [account.id, account])), [accounts.data],
  )
  const vouchers = useMemo(() => query.data?.data || [], [query.data?.data])
  const total = query.data?.total || 0
  const rows = useMemo<DisplayRow[]>(() => vouchers.flatMap((voucher) => {
    const lines: Array<VoucherLine | null> = voucher.lines.length ? voucher.lines : [null]
    return lines.map((line, lineIndex) => ({
      key: `${voucher.id}-${line?.id || 'empty'}`,
      voucher,
      line,
      lineIndex,
      lineCount: lines.length,
    }))
  }), [vouchers])
  const selected = vouchers.filter((voucher) => selectedKeys.includes(voucher.id))
  const reviewable = selected.filter((voucher) => !isSourceVoucher(voucher) && voucher.status === 'SUBMITTED')
  const postable = selected.filter((voucher) => !isSourceVoucher(voucher) && (voucher.status === 'APPROVED'
    || (voucher.status === 'VALIDATED' && !voucher.approvalRequired)))
  const deletable = selected.filter((voucher) => isVoucherDeletable(voucher, periods.data))

  const batch = useMutation({
    mutationFn: async ({ action, selectedVouchers, comment }: {
      action: 'approve' | 'post' | 'delete'; selectedVouchers: Voucher[]; comment?: string
    }) => {
      const results = await Promise.allSettled(selectedVouchers.map((voucher) => action === 'approve'
        ? apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:approve', {
            headers: apiHeaders(session!), params: { path: { ledgerId, voucherId: voucher.id } }, body: { comment: comment! },
          }))
        : action === 'post'
          ? apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:post', {
            headers: apiHeaders(session!), params: { path: { ledgerId, voucherId: voucher.id } },
          }))
          : apiData(openApiClient.DELETE('/v1/ledgers/{ledgerId}/vouchers/{voucherId}', {
            headers: apiHeaders(session!), params: { path: { ledgerId, voucherId: voucher.id } },
          }))))
      return {
        succeeded: results.filter((result) => result.status === 'fulfilled').length,
        failed: results.filter((result) => result.status === 'rejected').length,
        succeededVouchers: selectedVouchers.filter((_, index) => results[index].status === 'fulfilled'),
      }
    },
    onSuccess: ({ succeeded, failed, succeededVouchers }, { action }) => {
      setSelectedKeys([])
      setBulkAction(null)
      setBulkComment('')
      if (action === 'delete') {
        succeededVouchers.forEach((voucher) => {
          client.removeQueries({ queryKey: ['voucher', ledgerId, voucher.id], exact: true })
          closeTab(`voucher-${voucher.id}`, { discardChanges: true })
        })
      }
      void client.invalidateQueries({ queryKey: ['vouchers', ledgerId] })
      if (failed) message.warning(`已${action === 'delete' ? '删除' : '完成'} ${succeeded} 张，${failed} 张失败`)
      else message.success(`已${action === 'delete' ? '删除' : '完成'} ${succeeded} 张凭证`)
    },
  })
  const importKingdee = useMutation({
    mutationFn: (file: File) => {
      const body = new FormData()
      body.append('file', file)
      return apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/data-exchange/kingdee:import', {
        headers: { ...apiHeaders(session!), 'Idempotency-Key': createIdempotencyKey() },
        params: { path: { ledgerId } },
        body: { file: file as unknown as string },
        bodySerializer: () => body,
      }))
    },
    onSuccess: (result) => {
      message.success(`已导入 ${result.voucherCount} 张凭证、${result.rowCount} 条分录`)
      void client.invalidateQueries({ queryKey: ['vouchers', ledgerId] })
      void client.invalidateQueries({ queryKey: ['periods', ledgerId] })
    },
    onError: (error) => message.error(error instanceof ApiError ? error.message : '金蝶凭证导入失败'),
  })
  const exportKingdee = useMutation({
    mutationFn: ({ mergeEntries, voucherIds }: { mergeEntries: boolean; voucherIds?: string[] }) => {
      if (voucherIds) {
        return apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/data-exchange/kingdee:export', {
          headers: apiHeaders(session!),
          params: { path: { ledgerId } },
          body: { mergeEntries, voucherIds },
          parseAs: 'blob',
        }))
      }
      return apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/data-exchange/kingdee:export', {
        headers: apiHeaders(session!),
        params: { path: { ledgerId }, query: { mergeEntries, startDate: effectiveStartDate, endDate: effectiveEndDate } },
        parseAs: 'blob',
      }))
    },
    onSuccess: (blob) => {
      setExportScope(null)
      const url = URL.createObjectURL(blob)
      const anchor = document.createElement('a')
      anchor.href = url
      anchor.download = 'kingdee-vouchers.xlsx'
      anchor.click()
      URL.revokeObjectURL(url)
    },
    onError: (error) => message.error(error instanceof ApiError ? error.message : '金蝶凭证导出失败'),
  })
  const removeVoucher = useMutation({
    mutationFn: (voucher: Voucher) => apiData(openApiClient.DELETE('/v1/ledgers/{ledgerId}/vouchers/{voucherId}', {
      headers: apiHeaders(session!), params: { path: { ledgerId, voucherId: voucher.id } },
    })),
    onSuccess: (_, voucher) => {
      setSelectedKeys((current) => current.filter((key) => key !== voucher.id))
      client.removeQueries({ queryKey: ['voucher', ledgerId, voucher.id], exact: true })
      closeTab(`voucher-${voucher.id}`, { discardChanges: true })
      message.success(`凭证 ${voucher.voucherType}-${voucher.voucherNumber} 删除成功`)
      void client.invalidateQueries({ queryKey: ['vouchers', ledgerId] })
    },
    onError: (error) => message.error(error instanceof ApiError ? error.message : '删除凭证失败'),
  })

  const accountLabel = (accountId?: string) => {
    if (!accountId) return '—'
    const account = accountById.get(accountId)
    return account ? `${account.code} ${account.fullName || account.name}` : accountId
  }
  const mergedCell = (row: DisplayRow) => ({ rowSpan: row.lineIndex === 0 ? row.lineCount : 0 })
  const mergedTopCell = (row: DisplayRow) => ({
    rowSpan: row.lineIndex === 0 ? row.lineCount : 0,
    style: { verticalAlign: 'top' },
  })
  const confirmRemove = (voucher: Voucher) => modal.confirm({
    title: '确认删除凭证？',
    content: `将删除凭证 ${voucher.voucherType}-${voucher.voucherNumber}，此操作不可撤销。`,
    okText: '删除',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: () => removeVoucher.mutateAsync(voucher),
  })
  const toggleVoucher = (voucherId: string, checked: boolean) => setSelectedKeys((current) => checked
    ? [...new Set([...current, voucherId])]
    : current.filter((key) => key !== voucherId))
  const selectAll = (checked: boolean) => setSelectedKeys(checked ? vouchers.map((voucher) => voucher.id) : [])
  const changePage = (page: number) => {
    const next = new URLSearchParams(search)
    next.set('limit', String(limit))
    next.set('offset', String((page - 1) * limit))
    setSelectedKeys([])
    setSearch(next)
  }
  const setFilter = (name: 'startDate' | 'endDate' | 'keyword', value: string) => {
    const next = new URLSearchParams(search)
    if (value) next.set(name, value)
    else next.delete(name)
    next.delete('offset')
    next.delete('page')
    setSelectedKeys([])
    setSearch(next)
  }

  return <section className="financial-page" aria-labelledby="voucher-list-title">
    <div className="page-heading voucher-list-heading">
      <div>
        <div className="page-heading-title-row">
          <Typography.Title id="voucher-list-title" level={1}>查凭证</Typography.Title>
          <span className="voucher-count-pill">{total} 张</span>
        </div>
      </div>
      <Space className="voucher-list-actions" size={8} wrap>
        <div className="voucher-secondary-actions">
          <Upload accept=".xls,.xlsx" showUploadList={false} beforeUpload={(file) => {
            const name = file.name.toLowerCase()
            if ((!name.endsWith('.xls') && !name.endsWith('.xlsx')) || file.size > 10 * 1024 * 1024) {
              message.error('仅支持不超过 10 MiB 的 .xls/.xlsx 文件')
              return Upload.LIST_IGNORE
            }
            importKingdee.mutate(file)
            return false
          }}><Button icon={<UploadOutlined />} loading={importKingdee.isPending}>导入金蝶凭证</Button></Upload>
          <Button icon={<DownloadOutlined />} loading={exportKingdee.isPending}
            disabled={!canExportRange && !selected.length}
            onClick={() => setExportScope(selected.length ? 'selected' : 'range')}>导出金蝶凭证</Button>
          {['OWNER', 'EDITOR'].includes(role.data?.role || '') && <Button icon={<SortAscendingOutlined />} onClick={() => setRenumberOpen(true)}>整理凭证号</Button>}
        </div>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => navigate(`/ledgers/${ledgerId}/vouchers/new`)}>录凭证</Button>
      </Space>
    </div>
    {query.isError && <Alert type="error" showIcon message="凭证列表读取失败" />}
    <Card className="financial-grid-card voucher-grid-card">
      <div className="voucher-filters">
        <PeriodRangeSelector
          periodFrom={periodFrom}
          periodTo={periodTo}
          periods={periods.data || []}
          loading={periods.isLoading}
          refreshing={query.isFetching}
          onChange={setPeriodRange}
          onRefresh={() => void query.refetch()}
        />
        <div className="voucher-filter-fields">
          <Input aria-label="凭证关键字" value={keyword} allowClear prefix={<SearchOutlined />} placeholder="搜索摘要、字号或凭证字"
            onChange={(event) => setFilter('keyword', event.target.value)} />
          <DatePicker
            aria-label="开始日期"
            placeholder="开始日期"
            value={startDate ? dayjs(startDate) : null}
            onChange={(value) => setFilter('startDate', value ? value.format('YYYY-MM-DD') : '')}
          />
          <DatePicker
            aria-label="结束日期"
            placeholder="结束日期"
            value={endDate ? dayjs(endDate) : null}
            onChange={(value) => setFilter('endDate', value ? value.format('YYYY-MM-DD') : '')}
          />
        </div>
      </div>
      {selectedKeys.length > 0 && <div className="voucher-bulk-bar">
        <div className="voucher-bulk-summary">
          <span>已选择 <strong>{selectedKeys.length}</strong> 张凭证</span>
          <Button type="link" size="small" onClick={() => setSelectedKeys([])}>取消选择</Button>
        </div>
        <Space size={8} wrap>
          {reviewable.length > 0 && <Button size="small" onClick={() => setBulkAction('approve')}>批量审核</Button>}
          {postable.length > 0 && <Button size="small" type="primary" loading={batch.isPending} onClick={() => batch.mutate({ action: 'post', selectedVouchers: postable })}>批量记账</Button>}
          {deletable.length > 0 && <Button size="small" danger loading={batch.isPending} onClick={() => setBulkAction('delete')}>批量删除</Button>}
        </Space>
      </div>}
      <Table<DisplayRow>
        rowKey="key"
        size="small"
        className="financial-table voucher-table"
        rowClassName={(row) => (row.lineIndex === 0 ? 'voucher-group-start' : '')}
        loading={query.isLoading || !periodFrom || !periodTo}
        dataSource={rows}
        locale={{ emptyText: <Empty description={`${rangeLabel}没有凭证数据`} /> }}
        pagination={false}
        tableLayout="fixed" scroll={{ x: 774 }}
        columns={[
          { title: <Checkbox aria-label="选择本页全部凭证" checked={vouchers.length > 0 && selectedKeys.length === vouchers.length}
              indeterminate={selectedKeys.length > 0 && selectedKeys.length < vouchers.length}
              onChange={(event) => selectAll(event.target.checked)} />, width: 36, align: 'center', onCell: mergedCell,
            render: (_, row) => row.lineIndex === 0 ? <Checkbox aria-label={`选择凭证 ${row.voucher.voucherType}-${row.voucher.voucherNumber}`}
              checked={selectedKeys.includes(row.voucher.id)} onChange={(event) => toggleVoucher(row.voucher.id, event.target.checked)} /> : null },
          { title: '日期', width: 100, onCell: mergedTopCell, render: (_, row) => row.lineIndex === 0 ? row.voucher.voucherDate : null },
          { title: '凭证字号', width: 80, onCell: mergedTopCell, render: (_, row) => row.lineIndex === 0
            ? <Space direction="vertical" size={4}>
                <Link className="voucher-no-link" to={`/ledgers/${ledgerId}/vouchers/${row.voucher.id}`}>{row.voucher.voucherType}-{row.voucher.voucherNumber}</Link>
                {isSourceVoucher(row.voucher) && <Tag color="blue">{voucherSourceLabel(row.voucher.sourceType)}</Tag>}
              </Space>
            : null },
          { title: '摘要', width: '19%', render: (_, row) => row.line?.summary || row.voucher.summary || '—' },
          { title: '科目', render: (_, row) => accountLabel(row.line?.accountId) },
          { title: '借方金额', width: '14%', align: 'right', render: (_, row) => row.line?.side === 'DEBIT'
            ? <span className="voucher-amount-debit" data-negative={Number(row.line.baseAmount) < 0}>{amount(row.line.baseAmount)}</span> : '' },
          { title: '贷方金额', width: '14%', align: 'right', render: (_, row) => row.line?.side === 'CREDIT'
            ? <span className="voucher-amount-credit" data-negative={Number(row.line.baseAmount) < 0}>{amount(row.line.baseAmount)}</span> : '' },
          { title: '操作', width: 68, align: 'center', onCell: mergedCell, render: (_, row) => {
            if (row.lineIndex !== 0) return null
            if (isSourceVoucher(row.voucher)) {
              const reason = `来源凭证（${voucherSourceLabel(row.voucher.sourceType)}）由来源业务托管，不可直接删除`
              return <Typography.Text type="secondary" title={reason}>来源托管，只读</Typography.Text>
            }
            const canDelete = isVoucherDeletable(row.voucher, periods.data)
            return <Button type="link" danger disabled={!canDelete}
              title={!canDelete ? '已结账期间凭证不可删除' : undefined}
              loading={removeVoucher.isPending && removeVoucher.variables?.id === row.voucher.id}
              onClick={() => confirmRemove(row.voucher)}>删除</Button>
          } },
        ]}
      />
      {total > limit && <div className="financial-pagination">
        <Pagination
          current={Math.floor(offset / limit) + 1}
          pageSize={limit}
          total={total}
          showSizeChanger={false}
          showTotal={(total) => `共 ${total} 张凭证`}
          onChange={changePage}
        />
      </div>}
    </Card>
    <Modal open={bulkAction === 'approve'} title={`批量审核（${reviewable.length} 张）`} okText="确认审核"
      cancelText="取消" confirmLoading={batch.isPending} okButtonProps={{ disabled: !bulkComment.trim() }}
      onCancel={() => setBulkAction(null)} onOk={() => batch.mutate({ action: 'approve', selectedVouchers: reviewable, comment: bulkComment.trim() })}>
      <Input.TextArea rows={3} value={bulkComment} onChange={(event) => setBulkComment(event.target.value)} placeholder="请输入审核意见（必填）" />
    </Modal>
    <Modal open={bulkAction === 'delete'} title="严重警告：确认批量删除？" okText="永久删除"
      cancelText="取消" confirmLoading={batch.isPending} okButtonProps={{ danger: true }}
      onCancel={() => setBulkAction(null)} onOk={() => batch.mutate({ action: 'delete', selectedVouchers: deletable })}>
      <Typography.Paragraph type="danger" strong>
        此操作将永久删除 {deletable.length} 张凭证，且不可撤销。
      </Typography.Paragraph>
      <Typography.Paragraph>
        仅所属会计期间为 OPEN 的凭证可以删除；来源凭证及已结账或其他非 OPEN 期间的凭证不会被删除。
      </Typography.Paragraph>
    </Modal>
    {renumberOpen && <VoucherRenumberModal ledgerId={ledgerId} periods={periods.data || []}
      initialPeriodId={periodFrom === periodTo ? periods.data?.find((item) => item.periodCode === periodFrom)?.id : undefined}
      onCancel={() => setRenumberOpen(false)} onComplete={(periodId) => {
        setRenumberOpen(false)
        setSelectedKeys([])
        const periodCode = periods.data?.find((item) => item.id === periodId)?.periodCode
        const next = new URLSearchParams(search)
        for (const key of ['keyword', 'startDate', 'endDate', 'offset', 'page']) next.delete(key)
        if (periodCode) { next.set('periodFrom', periodCode); next.set('periodTo', periodCode) }
        setSearch(next)
        void client.invalidateQueries({ predicate: ({ queryKey }) => queryKey[1] === ledgerId && (
          ['vouchers', 'voucher', 'voucher-revisions', 'audit'].includes(String(queryKey[0]))
          || (queryKey[0] === 'book' && ['sub-ledger', 'dimension-ledger'].includes(String(queryKey[2])))
        ) })
      }} />}
    <Modal open={exportScope !== null} title="导出金蝶凭证" okText="导出" cancelText="取消"
      confirmLoading={exportKingdee.isPending} onCancel={() => setExportScope(null)}
      okButtonProps={{ disabled: exportScope === 'selected' ? !selected.length : !canExportRange }}
      onOk={() => exportKingdee.mutate({
        mergeEntries,
        voucherIds: exportScope === 'selected' ? selected.map((voucher) => voucher.id) : undefined,
      })}>
      <Space direction="vertical" size={4}>
        <Typography.Text>导出范围：{exportScope === 'selected' ? `已选 ${selected.length} 张凭证` : rangeLabel}</Typography.Text>
        <Checkbox checked={exportScope === 'selected'} disabled={!selected.length}
          onChange={(event) => setExportScope(event.target.checked ? 'selected' : 'range')}>仅导出已选凭证</Checkbox>
        <Checkbox checked={mergeEntries} onChange={(event) => setMergeEntries(event.target.checked)}>合并同类分录</Checkbox>
        <Typography.Text type="secondary">仅合并同月、同银行，且一级科目符合“收款-主营、付款-日常、付款-主营、银行费用”之一的凭证。</Typography.Text>
      </Space>
    </Modal>
  </section>
}
