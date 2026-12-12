import { ActiveTag, EmptyState, FilterBar } from '../components/WorkspaceUi'
import { Alert, App, Button, Card, Checkbox, Form, Input, Modal, Select, Space, Table, Tag, Tooltip, Upload } from 'antd'
import { DownloadOutlined, PlusOutlined, UploadOutlined } from '@ant-design/icons'
import { useMutation, useQuery } from '@tanstack/react-query'
import { useEffect, useMemo, useState } from 'react'
import { apiData, apiHeaders, openApiClient, ApiError, type ApiAuth } from '../api/client'
import type { components } from '../api/generated'

type Account = components['schemas']['Account']
type AccountImportPreview = components['schemas']['AccountImportPreview']
type DimensionType = components['schemas']['DimensionType']
type Period = Omit<components['schemas']['Period'], 'hasVouchers'> & { hasVouchers?: boolean }

const ISSUE_LABELS: Record<string, string> = {
  'ERROR:DUPLICATE_CODE': '文件内编码重复',
  'ERROR:CODE_EXISTS': '科目编码已存在',
  'ERROR:NAME_REQUIRED': '科目名称必填',
  'ERROR:INVALID_NAME': '名称格式非法',
  'ERROR:SAME_NAME_EXISTS': '同级已存在同名科目',
  'ERROR:INVALID_CATEGORY': '科目类别非法',
  'ERROR:INVALID_NORMAL_BALANCE': '余额方向非法',
  'ERROR:UNIT_REQUIRED': '数量核算必须指定单位',
  'ERROR:INVALID_CODE': '编码与规则不符或超层级',
  'ERROR:PARENT_CODE_MISMATCH': '显式父编码与编码推断不一致',
  'ERROR:PARENT_NOT_FOUND': '找不到父级科目',
  'ERROR:USED_ACCOUNT_CANNOT_BECOME_PARENT': '已有业务的科目不能新增子级',
  'ERROR:CATEGORY_PARENT_MISMATCH': '类别与父级不一致',
  'ERROR:NORMAL_BALANCE_PARENT_MISMATCH': '余额方向与父级不一致',
  'ERROR:STANDARD_ACCOUNT_KEY_CONFLICT': '法定准则归类与现有科目冲突',
  'ERROR:STANDARD_ACCOUNT_KEY_INVALID': '法定准则归类无效',
}

function formatRuleSource(src?: string): string {
  switch (src) {
    case 'OBSERVED':
      return '样本观察推断'
    case 'LEDGER_DEFAULT':
      return '账套默认值'
    case 'USER_SPECIFIED':
      return '用户指定'
    default:
      return src || '推断'
  }
}

type AccountTree = Account & { children?: AccountTree[] }
export type AccountCategoryTab =
  | 'CURRENT_ASSET' | 'NON_CURRENT_ASSET'
  | 'CURRENT_LIABILITY' | 'NON_CURRENT_LIABILITY'
  | 'EQUITY' | 'COST'
  | 'OPERATING_REVENUE' | 'OTHER_INCOME'
  | 'OPERATING_COST_AND_TAX' | 'OTHER_EXPENSE' | 'PERIOD_EXPENSE'
  | 'INCOME_TAX' | 'PRIOR_YEAR_ADJUSTMENT'

export const ACCOUNT_CATEGORY_LABELS: Record<AccountCategoryTab, string> = {
  CURRENT_ASSET: '流动资产',
  NON_CURRENT_ASSET: '非流动资产',
  CURRENT_LIABILITY: '流动负债',
  NON_CURRENT_LIABILITY: '非流动负债',
  EQUITY: '所有者权益',
  COST: '成本',
  OPERATING_REVENUE: '营业收入',
  OTHER_INCOME: '其他收益',
  OPERATING_COST_AND_TAX: '营业成本及税金',
  OTHER_EXPENSE: '其他损失',
  PERIOD_EXPENSE: '期间费用',
  INCOME_TAX: '所得税',
  PRIOR_YEAR_ADJUSTMENT: '以前年度损益调整',
}
type AccountForm = {
  code: string
  childCodeSuffix?: string
  name: string
  standardAccountKey?: string
  category: string
  normalBalance: string
  cashFlowRequired?: boolean
  defaultCashFlowItemId?: string
  quantityEnabled?: boolean
  unitName?: string
  dimensionTypeIds?: string[]
  requiredDimensionTypeIds?: string[]
}

export function AccountsTab({ ledgerId, session, accounts, dimensionTypes, periods, loading, writable, onChanged, category }: {
  ledgerId: string
  session: ApiAuth
  accounts: Account[]
  dimensionTypes: DimensionType[]
  periods: Period[]
  loading: boolean
  writable: boolean
  onChanged: () => void
  category: AccountCategoryTab
}) {
  const { message, modal } = App.useApp()
  const [form] = Form.useForm<AccountForm>()
  const [editing, setEditing] = useState<Account | null>(null)
  const [parent, setParent] = useState<Account | null>(null)
  const [formOpen, setFormOpen] = useState(false)
  const [search, setSearch] = useState('')
  const [status, setStatus] = useState<string>()
  const [format, setFormat] = useState<'STANDARD' | 'KINGDEE'>('STANDARD')
  const [importMode, setImportMode] = useState<'APPEND' | 'OVERWRITE'>('APPEND')
  const [showOnlyErrors, setShowOnlyErrors] = useState(false)
  const [createdInPeriodId, setCreatedInPeriodId] = useState<string>()
  const [preview, setPreview] = useState<AccountImportPreview | null>(null)
  const [expandedRowKeys, setExpandedRowKeys] = useState<string[]>([])
  const selectedCategory = Form.useWatch('category', form)
  const standardKeyOptions = useMemo(() => {
    const byKey = new Map<string, Account>()
    accounts.forEach((account) => {
      if (account.standardAccountKey && (!selectedCategory || account.category === selectedCategory) &&
          !byKey.has(account.standardAccountKey)) {
        byKey.set(account.standardAccountKey, account)
      }
    })
    return [...byKey.entries()].sort(([left], [right]) => left.localeCompare(right)).map(([key, account]) => ({
      value: key,
      label: `${key} · ${account.code} ${account.name}`,
    }))
  }, [accounts, selectedCategory])
  const eligibilityQuery = useQuery({
    queryKey: ['account-reconstruction-eligibility', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/account-imports/reconstruction-eligibility', {
      params: { path: { ledgerId } },
      headers: apiHeaders(session),
    })),
    enabled: Boolean(session && ledgerId && writable),
  })
  const codeRuleQuery = useQuery({
    queryKey: ['account-code-rule', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/account-code-rule', { params: { path: { ledgerId } }, headers: apiHeaders(session) })),
    enabled: Boolean(session && ledgerId),
  })
  const formParent = useMemo(() => parent || (editing?.parentId
    ? accounts.find((account) => account.id === editing.parentId) || null
    : null), [accounts, editing?.parentId, parent])
  const childCodeWidth = formParent && codeRuleQuery.data
    ? formParent.level === 1 ? codeRuleQuery.data.level2Width
      : formParent.level === 2 ? codeRuleQuery.data.level3Width
        : formParent.level === 3 ? codeRuleQuery.data.level4Width
          : undefined
    : undefined
  const nextChildCodeQuery = useQuery({
    queryKey: ['next-child-account-code', ledgerId, parent?.id],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/accounts/{accountId}/next-child-code', {
      params: { path: { ledgerId, accountId: parent!.id } },
      headers: apiHeaders(session),
    })),
    enabled: Boolean(formOpen && parent && !editing),
  })
  const nextChildCodeFailed = nextChildCodeQuery.isError || nextChildCodeQuery.isRefetchError
  useEffect(() => {
    if (!formOpen) return
    if (editing) {
      form.setFieldsValue({
        ...editing,
        childCodeSuffix: formParent ? editing.code.slice(formParent.code.length) : undefined,
        standardAccountKey: editing.standardAccountKey || undefined,
        defaultCashFlowItemId: editing.defaultCashFlowItemId || undefined,
        unitName: editing.unitName || undefined,
        dimensionTypeIds: editing.dimensionRequirements.map((item) => item.dimensionTypeId),
        requiredDimensionTypeIds: editing.dimensionRequirements
          .filter((item) => item.required).map((item) => item.dimensionTypeId),
      })
      return
    }
    form.resetFields()
    if (parent) {
      form.setFieldsValue({
        childCodeSuffix: undefined,
        category: parent.category,
        normalBalance: parent.normalBalance,
        cashFlowRequired: false,
        quantityEnabled: false,
      })
      return
    }
    form.setFieldsValue({ category, cashFlowRequired: false, quantityEnabled: false })
  }, [category, editing, form, formOpen, formParent, parent])
  useEffect(() => {
    const suggestedCode = nextChildCodeQuery.data?.code
    if (!formOpen || !parent || editing || nextChildCodeQuery.isFetching || nextChildCodeFailed || !suggestedCode ||
        !suggestedCode.startsWith(parent.code) || form.isFieldTouched('childCodeSuffix')) return
    form.setFieldValue('childCodeSuffix', suggestedCode.slice(parent.code.length))
  }, [editing, form, formOpen, nextChildCodeFailed, nextChildCodeQuery.data?.code,
    nextChildCodeQuery.isFetching, parent])
  const cashFlowItems = useQuery({
    queryKey: ['cash-flow-items', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/cash-flow-items', { params: { path: { ledgerId } }, headers: apiHeaders(session) })),
  })
  const createdAtPeriod = periods.find((period) => period.id === createdInPeriodId)
  const tree = useMemo(() => filterTree(
    buildTree(accounts.filter((account) => matchesCategory(account, category))),
    (account) => (!createdAtPeriod || wasCreatedInPeriod(account.createdAt, createdAtPeriod)) &&
      (!status || account.status === status) &&
      (!search.trim() || `${account.code} ${account.name}`.toLowerCase().includes(search.trim().toLowerCase())),
  ), [accounts, category, createdAtPeriod, search, status])
  const filtering = Boolean(createdAtPeriod || status || search.trim())
  const visibleExpandedKeys = filtering ? expandedKeysFor(tree) : expandedRowKeys

  const save = useMutation({
    mutationFn: (value: AccountForm) => {
      const { dimensionTypeIds, requiredDimensionTypeIds, standardAccountKey,
        childCodeSuffix, code: enteredCode, ...fields } = value
      const dimensionRequirements = (dimensionTypeIds || []).map((dimensionTypeId) => ({
        dimensionTypeId,
        required: (requiredDimensionTypeIds || []).includes(dimensionTypeId),
      }))
      const body = {
        ...fields,
        code: formParent ? `${formParent.code}${childCodeSuffix || ''}` : enteredCode,
        parentId: editing?.parentId || parent?.id || undefined,
        dimensionRequirements,
      }
      return editing
        ? apiData(openApiClient.PATCH('/v1/ledgers/{ledgerId}/accounts/{accountId}', {
            params: { path: { ledgerId, accountId: editing.id } }, headers: apiHeaders(session),
            body: { ...body, expectedVersion: editing.version },
          }))
        : apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/accounts', {
            params: { path: { ledgerId } }, headers: apiHeaders(session),
            body: { ...body, standardAccountKey: parent ? undefined : standardAccountKey },
          }))
    },
    onSuccess: () => {
      message.success(editing ? '科目已更新' : '科目已创建')
      setFormOpen(false)
      onChanged()
    },
    onError: (error) => message.error(errorText(error)),
  })

  const patchStatus = useMutation({
    mutationFn: ({ account, next }: { account: Account; next: 'ACTIVE' | 'INACTIVE' }) =>
      apiData(openApiClient.PATCH('/v1/ledgers/{ledgerId}/accounts/{accountId}', {
        params: { path: { ledgerId, accountId: account.id } }, headers: apiHeaders(session),
        body: { expectedVersion: account.version, status: next },
      })),
    onSuccess: () => onChanged(),
    onError: (error) => message.error(errorText(error)),
  })

  const remove = useMutation({
    mutationFn: (account: Account) => apiData(openApiClient.DELETE('/v1/ledgers/{ledgerId}/accounts/{accountId}', {
      params: { path: { ledgerId, accountId: account.id }, query: { expectedVersion: account.version } }, headers: apiHeaders(session),
    })),
    onSuccess: () => { message.success('科目已删除'); onChanged() },
    onError: (error) => message.error(errorText(error)),
  })

  const upload = useMutation({
    mutationFn: (file: File) => {
      const body = new FormData()
      body.append('file', file)
      return apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/account-imports', {
        params: { path: { ledgerId }, query: { format, mode: importMode } }, headers: apiHeaders(session),
        body: { file: file as unknown as string }, bodySerializer: () => body,
      }))
    },
    onSuccess: (res) => {
      setPreview(res)
      setShowOnlyErrors(Boolean(res.errorCount && res.errorCount > 0))
    },
    onError: (error) => message.error(errorText(error)),
  })

  const commit = useMutation({
    mutationFn: () => apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/account-imports/{importId}:commit', {
      params: { path: { ledgerId, importId: preview!.id } }, headers: apiHeaders(session),
    })),
    onSuccess: (result) => {
      setPreview(result)
      message.success('科目已原子提交')
      onChanged()
    },
    onError: (error) => message.error(errorText(error)),
  })

  const openCreate = (parentAccount: Account | null) => {
    setEditing(null)
    setParent(parentAccount)
    setFormOpen(true)
  }

  const openEdit = (account: Account) => {
    setEditing(account)
    setParent(null)
    setFormOpen(true)
  }

  const download = async (kind: 'account-import-template' | 'account-export') => {
    try {
      const options = { params: { path: { ledgerId }, query: { format, createdInPeriodId: createdInPeriodId || undefined } }, headers: apiHeaders(session), parseAs: 'blob' as const }
      const blob = await apiData(kind === 'account-export'
        ? openApiClient.GET('/v1/ledgers/{ledgerId}/account-export', options)
        : openApiClient.GET('/v1/ledgers/{ledgerId}/account-import-template', options)) as unknown as Blob
      const url = URL.createObjectURL(blob)
      const anchor = document.createElement('a')
      anchor.href = url
      anchor.download = `${kind}-${format.toLowerCase()}.xlsx`
      anchor.click()
      URL.revokeObjectURL(url)
    } catch (error) {
      message.error(errorText(error))
    }
  }

  return <Space direction="vertical" size={12} style={{ width: '100%' }}>
    <div className="financial-grid-card account-tools">
      <FilterBar actions={<>
        <Button disabled={filtering || !tree.length} onClick={() => setExpandedRowKeys(expandedRowKeys.length ? [] : expandedKeysFor(tree))}>
          {filtering || expandedRowKeys.length ? '收起全部' : '展开全部'}
        </Button>
        {writable && <Button type="primary" icon={<PlusOutlined />} onClick={() => openCreate(null)}>新增一级科目</Button>}
      </>}>
        <Input.Search allowClear placeholder="搜索编码或名称" value={search} onChange={(event) => setSearch(event.target.value)} style={{ width: 240 }} />
        <Select allowClear value={status} placeholder="全部状态" onChange={setStatus} style={{ width: 120 }}
          options={[{ value: 'ACTIVE', label: '启用' }, { value: 'INACTIVE', label: '停用' }]} />

        <Tooltip title="仅导出在所选会计期间创建的科目">
          <span>创建期间</span>
        </Tooltip>
        <Select allowClear aria-label="创建期间" placeholder="全部期间" popupMatchSelectWidth={298} value={createdInPeriodId}
          onChange={setCreatedInPeriodId} style={{ width: 144 }}
          options={periods.map((period) => ({
            value: period.id,
            label: `${period.periodCode}（${period.startDate} ~ ${period.endDate}）`,
          }))} />
        {filtering && <Button type="link" onClick={() => {
          setSearch('')
          setStatus(undefined)
          setCreatedInPeriodId(undefined)
        }}>重置</Button>}
      </FilterBar>
      <div className="account-transfer">
        <span>科目文件</span>
        <Select value={format} onChange={setFormat} style={{ width: 120 }}
          options={[{ value: 'STANDARD', label: '标准格式' }, { value: 'KINGDEE', label: '金蝶格式' }]} />
        <Button icon={<DownloadOutlined />} onClick={() => void download('account-import-template')}>下载模板</Button>
        <Button icon={<DownloadOutlined />} onClick={() => void download('account-export')}>导出</Button>
        {writable && <>
          <Select value={importMode} onChange={setImportMode} style={{ width: 160 }}
            options={[
              { value: 'APPEND', label: '增量追加' },
              {
                value: 'OVERWRITE',
                label: eligibilityQuery.data && !eligibilityQuery.data.eligible
                  ? '全量重构（不可用）'
                  : '全量重构（空账套）',
              },
            ]} />
          {importMode === 'OVERWRITE' && eligibilityQuery.data && !eligibilityQuery.data.eligible && (
            <Tooltip title={`账套不满足全量重构条件：${eligibilityQuery.data.blockers.map((b) => b.message).join('；')}`}>
              <Tag color="error">不可重构</Tag>
            </Tooltip>
          )}
          <Upload accept={format === 'KINGDEE' ? '.xls,.xlsx' : '.xlsx'} showUploadList={false} beforeUpload={(file) => {
            const name = file.name.toLowerCase()
            if ((!name.endsWith('.xlsx') && (format !== 'KINGDEE' || !name.endsWith('.xls'))) || file.size > 10 * 1024 * 1024) {
              message.error(format === 'KINGDEE' ? '仅支持不超过 10 MiB 的 .xls/.xlsx 文件' : '仅支持不超过 10 MiB 的 .xlsx 文件')
              return Upload.LIST_IGNORE
            }
            upload.mutate(file)
            return false
          }}>
            <Button icon={<UploadOutlined />} loading={upload.isPending}>上传预检</Button>
          </Upload>
        </>}
      </div>
    </div>
    {accounts.some((account) => account.legacyCode) &&
      <Alert showIcon type="warning" message="存在无法自动推断层级的遗留编码；可继续记账，但已使用科目的核心属性会锁定。" />}
    <div className="financial-grid-card">
    <Table<AccountTree> className="financial-table account-tree" size="small" tableLayout="fixed"
      locale={{ emptyText: <EmptyState>{filtering ? '没有匹配的科目' : '此类别暂无科目'}</EmptyState> }}
      rowClassName={(row) => row.children?.length ? 'account-parent' : ''}
      rowKey="id"
      loading={loading}
      dataSource={tree}
      pagination={false}
      expandable={{
        indentSize: 12, expandedRowKeys: visibleExpandedKeys,
        onExpandedRowsChange: (keys) => setExpandedRowKeys(keys.map(String)),
      }}
      columns={[
        { title: '编码', width: 166, dataIndex: 'code', render: (value, account) =>
          <><span>{value}</span>{account.legacyCode && <Tag color="warning">遗留</Tag>}</> },
        { title: '名称', dataIndex: 'name' },
        { title: '余额方向', width: 84, render: (_, account) => account.normalBalance === 'CREDIT' ? '贷' : '借' },
        { title: '控制', width: 124, render: (_, account) => <Space wrap size={4}>
          {account.cashFlowRequired && <Tag>现金流</Tag>}
          {account.quantityEnabled && <Tag>数量：{account.unitName}</Tag>}
          {account.dimensionRequirements.map((item) =>
            <Tag key={item.dimensionTypeId}>{item.name}{item.required ? '*' : ''}</Tag>)}
        </Space> },
        { title: '状态', width: 72, render: (_, account) => <ActiveTag status={account.status} /> },
        ...(writable ? [{ title: '操作', width: 228, render: (_: unknown, account: AccountTree) => <Space size={0}>
          <Button type="link" size="small" onClick={() => openEdit(account)}>编辑</Button>
          {account.level < 4 && <Tooltip title={account.hasBusinessUsage ? '已有业务，不能再新增子科目' : ''}>
            <Button type="link" size="small" disabled={account.hasBusinessUsage} onClick={() => openCreate(account)}>新增子科目</Button>
          </Tooltip>}
          <Button type="link" size="small" onClick={() => patchStatus.mutate({
            account, next: account.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE',
          })}>{account.status === 'ACTIVE' ? '停用' : '启用'}</Button>
          <Button type="link" size="small" danger disabled={account.isTemplate || !account.isLeaf || account.hasBusinessUsage}
            onClick={() => modal.confirm({
              title: `删除科目 ${account.code}？`,
              content: '删除后不可恢复。',
              okType: 'danger',
              onOk: () => remove.mutateAsync(account),
            })}>删除</Button>
        </Space> }] : []),
      ]}
    />
    </div>
    <Modal width={600} title={editing ? `编辑 ${editing.code}` : parent ? `新增 ${parent.code} 的子科目` : '新增一级科目'}
      open={formOpen} onCancel={() => setFormOpen(false)} onOk={() => form.submit()}
      confirmLoading={save.isPending} destroyOnHidden>
      <Form form={form} layout="vertical" onFinish={(value) => save.mutate(value)}>
        {editing?.coreLocked && <Alert type="info" showIcon message="已有已记账凭证或已确认期初余额，仅名称和状态可修改。" />}
        {parent && nextChildCodeFailed && <Alert type="warning" showIcon
          message="未能生成推荐编码，请手动填写子级编码段"
          description={errorText(nextChildCodeQuery.error)} />}
        {formParent ? <Form.Item label="科目编码"
          extra={`父科目编码 ${formParent.code} 已固定，只能修改子级编码段`}>
          <Space.Compact block>
            <Input aria-label="父科目编码" value={formParent.code} readOnly tabIndex={-1}
              style={{ flex: '0 0 auto', width: `${formParent.code.length + 3}ch` }} />
            <Form.Item name="childCodeSuffix" noStyle rules={[
              { required: true, message: '请输入子级编码段' },
              { pattern: /^\d+$/, message: '子级编码段只能包含数字' },
              ...(childCodeWidth ? [{ len: childCodeWidth, message: `子级编码段必须为 ${childCodeWidth} 位` }] : []),
            ]}>
              <Input aria-label="科目编码"
                disabled={Boolean(editing?.coreLocked || editing?.isTemplate || (parent && nextChildCodeQuery.isFetching))}
                maxLength={childCodeWidth || 32 - formParent.code.length}
                inputMode="numeric"
                placeholder={parent && nextChildCodeQuery.isFetching ? '正在生成推荐编码…' : undefined} />
            </Form.Item>
          </Space.Compact>
        </Form.Item> : <Form.Item name="code" label="科目编码" rules={[{ required: true }, { max: 32 }]}>
          <Input disabled={Boolean(editing?.coreLocked || editing?.isTemplate)} />
        </Form.Item>}
        <Form.Item name="name" label="科目名称" rules={[{ required: true }, { max: 200 }, { pattern: /^[^-]*$/, message: '科目名称不能包含半角连接符“-”，该字符用于分隔科目层级' }]}><Input /></Form.Item>
        {!editing && !parent && <Form.Item name="standardAccountKey" label="法定报表归类"
          extra="稳定归类不会随科目名称或编码修改"
          rules={[{ required: true, message: '请选择法定报表归类' }]}>
          <Select showSearch optionFilterProp="label" options={standardKeyOptions}
            placeholder="选择一个已安装的准则科目归类" />
        </Form.Item>}
        <Space style={{ width: '100%' }} align="start">
          <Form.Item name="category" label="类别" rules={[{ required: true }]}>
            <Select disabled={Boolean(parent || editing?.parentId || editing?.coreLocked || editing?.isTemplate)}
              style={{ width: 180 }} options={Object.entries(ACCOUNT_CATEGORY_LABELS)
                .map(([value, label]) => ({ value, label }))} />
          </Form.Item>
          <Form.Item name="normalBalance" label="余额方向" rules={[{ required: true }]}>
            <Select disabled={Boolean(editing)}
              style={{ width: 150 }} options={[{ value: 'DEBIT', label: '借' }, { value: 'CREDIT', label: '贷' }]} />
          </Form.Item>
        </Space>
        <Form.Item name="cashFlowRequired" valuePropName="checked"><Checkbox disabled={editing?.coreLocked}>现金流项目必填</Checkbox></Form.Item>
        <Form.Item name="defaultCashFlowItemId" label="默认现金流项目">
          <Select allowClear disabled={editing?.coreLocked} options={(cashFlowItems.data || [])
            .map((item) => ({ value: item.id, label: `${item.code} ${item.name}` }))} />
        </Form.Item>
        <Form.Item name="quantityEnabled" valuePropName="checked"><Checkbox disabled={editing?.coreLocked}>启用数量金额核算</Checkbox></Form.Item>
        <Form.Item noStyle shouldUpdate={(before, after) => before.quantityEnabled !== after.quantityEnabled}>
          {({ getFieldValue }) => getFieldValue('quantityEnabled') &&
            <Form.Item name="unitName" label="固定单位" rules={[{ required: true }, { max: 64 }]}>
              <Input disabled={editing?.coreLocked} />
            </Form.Item>}
        </Form.Item>
        <Form.Item name="dimensionTypeIds" label="辅助核算类型">
          <Select mode="multiple" disabled={editing?.coreLocked} options={dimensionTypes
            .map((item) => ({ value: item.id, label: `${item.code} ${item.name}` }))} />
        </Form.Item>
        <Form.Item name="requiredDimensionTypeIds" label="其中必填的辅助类型">
          <Select mode="multiple" disabled={editing?.coreLocked} options={dimensionTypes
            .map((item) => ({ value: item.id, label: `${item.code} ${item.name}` }))} />
        </Form.Item>
      </Form>
    </Modal>
    <Modal title={`科目导入预检：${preview?.filename || ''}（${preview?.mode === 'OVERWRITE' ? '全量重构' : '增量追加'}）`} width={1000}
      open={Boolean(preview)} onCancel={() => setPreview(null)}
      footer={<Space>
        <Button onClick={() => setPreview(null)}>关闭</Button>
        {preview?.status === 'COMMITTED' ? (
          <Tag color="success">已提交</Tag>
        ) : (
          <Button
            type="primary"
            danger={preview?.mode === 'OVERWRITE'}
            loading={commit.isPending}
            disabled={!preview || preview.errorCount > 0}
            onClick={() => {
              if (!preview) return
              if (preview.mode === 'OVERWRITE') {
                const targetRuleStr = `4-${preview.targetCodeRule.level2Width}-${preview.targetCodeRule.level3Width}-${preview.targetCodeRule.level4Width}`
                modal.confirm({
                  title: '确认进行全量重构？',
                  content: `此操作将清空账套现有全部 ${preview.deleteCount} 个科目，并将编码规则设置为 ${targetRuleStr}，然后写入 ${preview.insertCount} 个新科目。此操作不可逆！`,
                  okText: '确认全量替换',
                  okType: 'danger',
                  onOk: () => commit.mutate(),
                })
              } else {
                modal.confirm({
                  title: '确认追加导入科目？',
                  content: `将新增 ${preview.insertCount} 个科目。`,
                  okText: '确认追加',
                  onOk: () => commit.mutate(),
                })
              }
            }}
          >
            {preview?.mode === 'OVERWRITE' ? '一次确认并全量替换' : '一次确认并追加提交'}
          </Button>
        )}
      </Space>}>
      {preview && (
        <Space direction="vertical" size={12} style={{ width: '100%' }}>
          {preview.mode === 'OVERWRITE' ? (
            <Alert
              showIcon
              type={preview.errorCount > 0 ? 'error' : 'warning'}
              message={
                <span>
                  <b>全量重构模式</b>：将删除账套现有全部 <b>{preview.deleteCount}</b> 个科目，新建 <b>{preview.insertCount}</b> 个科目。
                </span>
              }
            />
          ) : (
            <Alert
              showIcon
              type={preview.errorCount > 0 ? 'error' : 'info'}
              message={
                <span>
                  <b>增量追加模式</b>：将新增 <b>{preview.insertCount}</b> 个科目，现有科目保持不变。
                </span>
              }
            />
          )}

          {preview.currentCodeRule && preview.targetCodeRule && (
            <Card size="small" style={{ background: '#fafafa' }}>
              <Space direction="vertical" size={4}>
                <div>
                  <b>编码规则：</b>
                  {`4-${preview.currentCodeRule.level2Width}-${preview.currentCodeRule.level3Width}-${preview.currentCodeRule.level4Width}`}
                  {preview.mode === 'OVERWRITE' &&
                    (preview.currentCodeRule.level2Width !== preview.targetCodeRule.level2Width ||
                      preview.currentCodeRule.level3Width !== preview.targetCodeRule.level3Width ||
                      preview.currentCodeRule.level4Width !== preview.targetCodeRule.level4Width) && (
                      <span style={{ color: '#fa8c16', marginLeft: 8 }}>
                        → 变更后目标规则：
                        <b>{`4-${preview.targetCodeRule.level2Width}-${preview.targetCodeRule.level3Width}-${preview.targetCodeRule.level4Width}`}</b>
                      </span>
                    )}
                </div>
                {preview.mode === 'OVERWRITE' && preview.codeRuleSources && (
                  <div style={{ color: '#8c8c8c', fontSize: 12 }}>
                    规则来源：
                    二级 [{formatRuleSource(preview.codeRuleSources.level2)}] ·
                    三级 [{formatRuleSource(preview.codeRuleSources.level3)}] ·
                    四级 [{formatRuleSource(preview.codeRuleSources.level4)}]
                  </div>
                )}
              </Space>
            </Card>
          )}

          {preview.warnings && preview.warnings.length > 0 && (
            <Alert
              showIcon
              type="warning"
              message={
                <ul style={{ margin: 0, paddingLeft: 18 }}>
                  {preview.warnings.map((w, idx) => (
                    <li key={idx}>{w}</li>
                  ))}
                </ul>
              }
            />
          )}

          {preview.blockers && preview.blockers.length > 0 && (
            <Alert
              showIcon
              type="error"
              message={
                <div>
                  <b>账套不满足重构条件（阻断）：</b>
                  <ul style={{ margin: 0, paddingLeft: 18 }}>
                    {preview.blockers.map((b, idx) => (
                      <li key={idx}>{b.message}</li>
                    ))}
                  </ul>
                </div>
              }
            />
          )}

          {preview.errorCount > 0 && (
            <Alert
              showIcon
              type="error"
              message={`共发现 ${preview.errorCount} 个阻断问题，请修正文件或账套状态后再试。`}
            />
          )}

          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span>共 {preview.rowCount} 行科目数据</span>
            {preview.errorCount > 0 && (
              <Checkbox
                checked={showOnlyErrors}
                onChange={(e) => setShowOnlyErrors(e.target.checked)}
              >
                仅显示有问题的行 ({preview.errors ? preview.errors.filter((e) => e.rowNo !== null).length : preview.errorCount})
              </Checkbox>
            )}
          </div>

          <Table
            rowKey="rowNo"
            size="small"
            pagination={{ pageSize: 20 }}
            dataSource={
              showOnlyErrors
                ? preview.rows.filter((row) => row.issues.some((i) => i.startsWith('ERROR:')))
                : preview.rows
            }
            columns={[
              { title: '行号', dataIndex: 'rowNo', width: 65 },
              { title: '科目编码', dataIndex: 'accountCode', width: 120 },
              { title: '科目名称', render: (_, row) => row.cleanedData.name },
              {
                title: '类别 / 方向',
                width: 160,
                render: (_, row) =>
                  `${ACCOUNT_CATEGORY_LABELS[row.cleanedData.category as AccountCategoryTab] || row.cleanedData.category || '-'} / ${
                    row.cleanedData.normalBalance === 'CREDIT' ? '贷' : '借'
                  }`,
              },
              {
                title: '控制项',
                width: 140,
                render: (_, row) => (
                  <Space wrap size={2}>
                    {row.cleanedData.cashFlowRequired === 'true' && <Tag>现金流</Tag>}
                    {row.cleanedData.quantityEnabled === 'true' && (
                      <Tag>数量:{row.cleanedData.unitName || ''}</Tag>
                    )}
                  </Space>
                ),
              },
              {
                title: '预检结果',
                render: (_, row) => {
                  const errors = row.issues.filter((i) => i.startsWith('ERROR:'))
                  const otherIssues = row.issues.filter((i) => !i.startsWith('ERROR:'))
                  if (errors.length === 0 && otherIssues.length === 0) {
                    return <Tag color="success">通过</Tag>
                  }
                  return (
                    <Space wrap size={4}>
                      {errors.map((issue) => (
                        <Tag color="error" key={issue}>
                          {ISSUE_LABELS[issue] || issue}
                        </Tag>
                      ))}
                      {otherIssues.map((issue) => (
                        <Tag color="warning" key={issue}>
                          {ISSUE_LABELS[issue] || issue}
                        </Tag>
                      ))}
                    </Space>
                  )
                },
              },
            ]}
          />
        </Space>
      )}
    </Modal>
  </Space>
}

function buildTree(accounts: Account[]): AccountTree[] {
  const nodes = new Map(accounts.map((account) => [account.id, { ...account } as AccountTree]))
  const roots: AccountTree[] = []
  for (const node of nodes.values()) {
    const parent = node.parentId ? nodes.get(node.parentId) : undefined
    if (parent) (parent.children ||= []).push(node)
    else roots.push(node)
  }
  const sort = (rows: AccountTree[]) => rows.sort((a, b) => a.code.localeCompare(b.code))
    .forEach((row) => row.children && sort(row.children))
  sort(roots)
  return roots
}

function matchesCategory(account: Account, category: AccountCategoryTab) {
  return account.category === category
}

function wasCreatedInPeriod(createdAt: string | null, period: Period) {
  if (!createdAt) return false
  const timestamp = Date.parse(createdAt)
  const start = Date.parse(`${period.startDate}T00:00:00+08:00`)
  const end = Date.parse(`${period.endDate}T00:00:00+08:00`) + 24 * 60 * 60 * 1000
  return Number.isFinite(timestamp) && timestamp >= start && timestamp < end
}

function filterTree(nodes: AccountTree[], matches: (account: Account) => boolean): AccountTree[] {
  return nodes.flatMap((node) => {
    const children = filterTree(node.children || [], matches)
    return matches(node) || children.length ? [{ ...node, children: children.length ? children : undefined }] : []
  })
}

function expandedKeysFor(nodes: AccountTree[]): string[] {
  return nodes.flatMap((node) => node.children?.length ? [node.id, ...expandedKeysFor(node.children)] : [])
}

function errorText(error: unknown): string {
  return error instanceof ApiError ? error.message : '操作失败，请稍后重试'
}
