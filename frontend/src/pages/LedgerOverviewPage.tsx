import { ArrowRightOutlined, BarChartOutlined, CalendarOutlined, PaperClipOutlined, PlusOutlined, ReadOutlined, SettingOutlined } from '@ant-design/icons'
import { Alert, Button, Card, Empty, Table, Tag, Typography } from 'antd'
import { useQuery } from '@tanstack/react-query'
import { useMemo } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { apiData, apiHeaders, apiResponse, openApiClient } from '../api/client'
import type { components } from '../api/generated'
import { useAuth } from '../auth/AuthProvider'
import { selectDefaultPeriod } from '../components/PeriodSelector'

type Voucher = components['schemas']['Voucher']

const statusMeta: Record<string, { label: string; color: string }> = {
  DRAFT: { label: '草稿', color: 'default' },
  VALIDATED: { label: '已校验', color: 'geekblue' },
  SUBMITTED: { label: '待审核', color: 'gold' },
  APPROVED: { label: '已审核', color: 'cyan' },
  POSTED: { label: '已记账', color: 'green' },
  REJECTED: { label: '已退回', color: 'red' },
}

function formatPeriodCode(code?: string): string {
  if (!code) return '暂无期间'
  const parts = code.split('-')
  return parts.length === 2 ? `${parts[0]}年第${Number(parts[1])}期` : code
}

function voucherDebitTotal(voucher: Voucher): string {
  const sum = voucher.lines
    .filter((line) => line.side === 'DEBIT')
    .reduce((acc, line) => acc + Number(line.baseAmount || 0), 0)
  return sum.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

export function LedgerOverviewPage() {
  const { ledgerId = '' } = useParams()
  const { session } = useAuth()
  const navigate = useNavigate()

  const ledger = useQuery({
    queryKey: ['ledger', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}', { params: { path: { ledgerId } }, headers: apiHeaders(session!) })),
    enabled: Boolean(session && ledgerId),
  })
  const periods = useQuery({
    queryKey: ['periods', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/periods', { params: { path: { ledgerId } }, headers: apiHeaders(session!) })),
    enabled: Boolean(session && ledgerId),
  })
  const accounts = useQuery({
    queryKey: ['accounts', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/accounts', { params: { path: { ledgerId } }, headers: apiHeaders(session!) })),
    enabled: Boolean(session && ledgerId),
  })

  const defaultPeriodCode = selectDefaultPeriod(periods.data || [])
  const currentPeriod = useMemo(
    () => (periods.data || []).find((period) => period.periodCode === defaultPeriodCode),
    [defaultPeriodCode, periods.data],
  )

  const vouchers = useQuery({
    queryKey: ['vouchers', ledgerId, 'overview', defaultPeriodCode],
    queryFn: async () => {
      const response = await apiResponse(openApiClient.GET('/v1/ledgers/{ledgerId}/vouchers', {
        params: { path: { ledgerId }, query: { periodCode: defaultPeriodCode, limit: 6, offset: 0 } },
        headers: apiHeaders(session!),
      }))
      return {
        items: response.data,
        total: Number(response.response.headers.get('X-Total-Count') || response.data.length),
      }
    },
    enabled: Boolean(session && ledgerId && defaultPeriodCode),
  })

  const leafCount = accounts.data?.filter((item) => item.status === 'ACTIVE' && item.isLeaf).length
  const closedCount = periods.data?.filter((item) => item.status === 'CLOSED').length
  if (ledger.isError) return <Alert type="error" showIcon message="账套读取失败" description="请检查权限或重试。" />

  const base = `/ledgers/${ledgerId}`
  const shortcuts = [
    { path: 'books/trial-balance', label: '科目余额表', icon: <ReadOutlined /> },
    { path: 'reports/balance-sheet', label: '资产负债表', icon: <BarChartOutlined /> },
    { path: 'documents', label: '附件与提取', icon: <PaperClipOutlined /> },
    { path: 'settings/periods', label: '会计期间', icon: <SettingOutlined /> },
  ]
  return <section className="ledger-overview" aria-labelledby="ledger-overview-title">
    <div className="page-heading">
      <div className="page-heading-title-row">
        <Typography.Title id="ledger-overview-title" level={1}>财务工作台</Typography.Title>
        <span className="period-label"><CalendarOutlined /> {formatPeriodCode(defaultPeriodCode)}</span>
        {currentPeriod && <Tag color={currentPeriod.status === 'OPEN' ? 'success' : 'default'}>
          {currentPeriod.status === 'OPEN' ? '开放中' : '已结账'}
        </Tag>}
      </div>
      <Button type="primary" icon={<PlusOutlined />} onClick={() => navigate(`${base}/vouchers/new`)}>录凭证</Button>
    </div>
    {periods.isError && <Alert type="error" message="会计期间读取失败" />}
    <div className="overview-strip">
      <div>
        <span>本期凭证</span>
        <strong>{vouchers.data?.total ?? '—'} <small>张</small></strong>
      </div>
      <Link to={`${base}/accounts`}>
        <span>可用末级科目</span>
        <strong>{leafCount ?? '—'} <small>个</small></strong>
      </Link>
      <Link to={`${base}/settings/periods`}>
        <span>已结账期间</span>
        <strong>{closedCount ?? '—'} <small>/ {periods.data?.length ?? '—'} 期</small></strong>
        <div className="period-track" aria-hidden="true">
          {periods.data?.map((period) => <i key={period.id} className={period.status === 'CLOSED' ? 'closed' : ''} />)}
        </div>
      </Link>
    </div>
    <div className="overview-workspace">
      <Card className="financial-grid-card" title="本期凭证" extra={<Link to={`${base}/vouchers`}>全部凭证 <ArrowRightOutlined /></Link>}>
        {vouchers.isError ? <Alert type="error" message="凭证读取失败" /> :
          <Table<Voucher>
            rowKey="id"
            size="small"
            className="financial-table"
            loading={vouchers.isLoading}
            dataSource={vouchers.data?.items || []}
            pagination={false}
            locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前期间还没有录入凭证" /> }}
            columns={[
              { title: '日期', dataIndex: 'voucherDate', width: 108 },
              {
                title: '凭证字号',
                width: 106,
                render: (_, record) => (
                  <Link className="voucher-no-link" to={`/ledgers/${ledgerId}/vouchers/${record.id}`}>
                    {record.voucherType}-{record.voucherNumber}
                  </Link>
                ),
              },
              {
                title: '摘要',
                ellipsis: true,
                render: (_, record) => record.summary || record.lines[0]?.summary || '—',
              },
              {
                title: '金额（借方）',
                width: 148,
                align: 'right',
                render: (_, record) => {
                  const value = voucherDebitTotal(record)
                  return <span className="voucher-amount-debit" data-negative={value.startsWith('-')}>{value}</span>
                },
              },
              {
                title: '状态',
                width: 90,
                align: 'center',
                render: (_, record) => {
                  const meta = statusMeta[record.status] || { label: record.status, color: 'default' }
                  return <Tag color={meta.color} style={{ margin: 0 }}>{meta.label}</Tag>
                },
              },
            ]}
          />}
      </Card>
      <aside className="overview-aside">
        <Card title="常用功能">
          {shortcuts.map(({ path, label, icon }) => <Link key={path} to={`${base}/${path}`}>
            {icon}{label}<ArrowRightOutlined />
          </Link>)}
        </Card>
        <Card title="核算设置">
          <dl>
            <dt>凭证审批</dt><dd>{ledger.data ? ledger.data.approvalEnabled ? '已启用' : '直接记账' : '—'}</dd>
            <dt>现金流量</dt><dd>{ledger.data ? ledger.data.cashFlowCheckEnabled ? '强制分类' : '公式推导' : '—'}</dd>
            <dt>本位币</dt><dd>{ledger.data?.baseCurrency || '—'}</dd>
            <dt>启用日期</dt><dd>{ledger.data?.startDate || '—'}</dd>
          </dl>
        </Card>
      </aside>
    </div>
  </section>
}
