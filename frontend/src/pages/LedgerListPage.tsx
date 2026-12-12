import { Button, Card, DatePicker, Dropdown, Form, Input, Modal, Select, Space, Switch, Table, Typography } from 'antd'
import { ActiveTag, EmptyState, FilterBar, PageHeader, standardName } from '../components/WorkspaceUi'
import { DownOutlined, PlusOutlined, SearchOutlined } from '@ant-design/icons'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import dayjs, { type Dayjs } from 'dayjs'
import { apiData, apiHeaders, openApiClient } from '../api/client'
import type { components } from '../api/generated'
import { useAuth } from '../auth/AuthProvider'

type Ledger = components['schemas']['LedgerResponse']

interface CreateLedgerForm {
  name: string
  description?: string
  standard: string
  startDate: Dayjs
  approvalEnabled?: boolean
  level2Width: number
  level3Width: number
  level4Width: number
}

export function LedgerListPage() {
  const { session } = useAuth()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const [open, setOpen] = useState(false)
  const ledgers = useQuery({ queryKey: ['ledgers'], queryFn: () => apiData(openApiClient.GET('/v1/ledgers', { headers: apiHeaders(session!) })), enabled: Boolean(session) })
  const standards = useQuery({ queryKey: ['accounting-standards'], queryFn: () => apiData(openApiClient.GET('/v1/accounting-standards', { headers: apiHeaders(session!) })), enabled: Boolean(session) })
  const create = useMutation({
    mutationFn: (value: CreateLedgerForm) => {
      const [accountingStandardCode, accountingStandardVersion] = value.standard.split('/')
      return apiData(openApiClient.POST('/v1/ledgers', { headers: apiHeaders(session!), body: {
        name: value.name,
        description: value.description || '',
        accountingStandardCode,
        accountingStandardVersion,
        baseCurrency: 'CNY',
        startDate: value.startDate.format('YYYY-MM-DD'),
        approvalEnabled: Boolean(value.approvalEnabled),
        accountCodeRule: {
          level2Width: value.level2Width,
          level3Width: value.level3Width,
          level4Width: value.level4Width,
        },
      } }))
    },
    onSuccess: (ledger) => { void queryClient.invalidateQueries({ queryKey: ['ledgers'] }); setOpen(false); navigate(`/ledgers/${ledger.id}/overview`) },
  })

  const [keyword, setKeyword] = useState('')
  const [status, setStatus] = useState<string>()
  const [page, setPage] = useState(1)
  const rows = (ledgers.data || []).filter((ledger) =>
    (!status || status === ledger.status) && ledger.name.toLowerCase().includes(keyword.trim().toLowerCase()))
  const states = Array.from(new Set(ledgers.data?.map((ledger) => ledger.status)))
  return <>
    <PageHeader title="账套" count={ledgers.data?.length} actions={
      <Button type="primary" icon={<PlusOutlined />} onClick={() => setOpen(true)}>新建账套</Button>
    } />
    <Card className="financial-grid-card ledger-list">
      <FilterBar>
        <Input allowClear prefix={<SearchOutlined />} aria-label="搜索账套" placeholder="搜索账套名称"
          value={keyword} onChange={(event) => { setKeyword(event.target.value); setPage(1) }} />
        <Select allowClear placeholder="全部状态" aria-label="账套状态" value={status}
          options={states.map((value) => ({ value, label: value === 'ACTIVE' ? '正常' : value === 'INACTIVE' ? '停用' : value }))}
          onChange={(value) => { setStatus(value); setPage(1) }} />
      </FilterBar>
      <Table<Ledger> className="financial-table" size="small" rowKey="id" loading={ledgers.isLoading}
        dataSource={rows} tableLayout="fixed" pagination={{ current: page, pageSize: 10, showSizeChanger: false,
          showTotal: (total) => `共 ${total} 个账套`, onChange: setPage }}
        locale={{ emptyText: <EmptyState>{keyword || status ? '没有符合条件的账套' : '还没有账套'}</EmptyState> }}
        columns={[
          { title: '账套名称', dataIndex: 'name', render: (name, record) =>
            <Button className="ledger-name" type="link" onClick={() => navigate(`/ledgers/${record.id}/overview`)}>{name}</Button> },
          { title: '会计准则', width: '24%', render: (_, row) => standardName(row.accountingStandardCode, row.accountingStandardVersion) },
          { title: '启用日期', width: 108, dataIndex: 'startDate' },
          { title: '本位币', width: 72, dataIndex: 'baseCurrency' },
          { title: '凭证审批', width: 84, render: (_, row) => row.approvalEnabled ? '已启用' : '直接记账' },
          { title: '状态', width: 74, render: (_, row) => <ActiveTag status={row.status} active="正常" /> },
          { title: '操作', width: 104, render: (_, row) => <Dropdown trigger={['click']} menu={{
            items: [
              { key: 'settings/openings', label: '导入期初余额' },
              { key: 'accounts', label: '导入科目表' },
              { key: 'vouchers', label: '导入金蝶凭证列表' },
            ],
            onClick: ({ key }) => navigate(`/ledgers/${row.id}/${key}`),
          }}><Button size="small" type="text" aria-label={`${row.name} 数据导入`}>数据导入 <DownOutlined /></Button></Dropdown> },
        ]} />
    </Card>
    <Modal title="新建账套" open={open} footer={null} onCancel={() => setOpen(false)} destroyOnHidden>
      <Form layout="vertical" onFinish={(value) => create.mutate(value as CreateLedgerForm)} initialValues={{ standard: 'SME/2011-17', startDate: dayjs(), approvalEnabled: false, level2Width: 2, level3Width: 2, level4Width: 2 }}>
        <Form.Item name="name" label="账套名称" rules={[{ required: true, message: '请输入账套名称' }]}><Input autoFocus /></Form.Item>
        <Form.Item name="description" label="公司主营业务" rules={[{ max: 2000, message: '主营业务描述不能超过 2000 个字符' }]}><Input.TextArea rows={4} maxLength={2000} showCount placeholder="例如：研发、生产和销售智能硬件及配套软件" /></Form.Item>
        <Form.Item name="standard" label="会计准则版本" rules={[{ required: true }]}>
          <Select loading={standards.isLoading} options={(standards.data || []).map((standard) => ({
            value: `${standard.code}/${standard.version}`,
            label: `${standard.name}（${standard.code}/${standard.version}）`,
          }))} />
        </Form.Item>
        <Form.Item label="科目编码规则" required>
          <Space.Compact block>
            {(['level2Width', 'level3Width', 'level4Width'] as const).map((name, index) =>
              <Form.Item key={name} name={name} noStyle rules={[{ required: true }]}>
                <Select aria-label={`${index + 2}级科目段宽`} style={{ width: '33.33%' }} options={[1, 2, 3, 4, 5, 6, 7, 8].map((value) => ({ value, label: `${index + 2}级 ${value} 位` }))} />
              </Form.Item>)}
          </Space.Compact>
          <Typography.Text type="secondary">科目编码仅使用连续数字，不含点号或横杠。</Typography.Text>
        </Form.Item>
        <Form.Item label="本位币"><Input value="人民币（CNY）" disabled /></Form.Item>
        <Form.Item name="startDate" label="启用日期" rules={[{ required: true, message: '请选择启用日期' }]}><DatePicker style={{ width: '100%' }} /></Form.Item>
        <Form.Item name="approvalEnabled" label="启用凭证审批" valuePropName="checked"><Switch /></Form.Item>
        <Button type="primary" htmlType="submit" loading={create.isPending} block>创建并初始化</Button>
      </Form>
    </Modal>
  </>
}
