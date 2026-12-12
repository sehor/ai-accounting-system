import { Alert, App as AntApp, Button, Card, DatePicker, Empty, Form, Input, Modal, Select, Space, Spin, Table, Typography } from 'antd'
import type { FormInstance } from 'antd'
import { ArrowLeftOutlined, CheckCircleFilled, DeleteOutlined, ExclamationCircleFilled, PlusOutlined } from '@ant-design/icons'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import dayjs, { type Dayjs } from 'dayjs'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useNavigate, useParams } from 'react-router-dom'
import { apiData, apiHeaders, createIdempotencyKey, openApiClient, ApiError } from '../api/client'
import type { components } from '../api/generated'
import { useAuth } from '../auth/AuthProvider'
import { clearWorkspaceTabDirty, setWorkspaceTabDirty } from '../components/workspaceDirty'
import { useWorkspaceTabs } from '../components/workspaceTabs'
import { voucherTotals } from '../features/vouchers/money'
import { isSourceVoucher, voucherSourceLabel } from '../features/vouchers/source'
import { cashFlowAccountReferences, cashFlowItemCodes, definitionFromJson } from '../features/reportFormulas/types'
import type { AccountReference } from '../features/reportFormulas/types'

export { VoucherListPage } from './VoucherListPage'

type Account = components['schemas']['Account']
type DimensionType = components['schemas']['DimensionType']
type DimensionValue = components['schemas']['LedgerDimensionValue']
type Period = components['schemas']['Period']
type Voucher = components['schemas']['Voucher']
type VoucherCreateRequest = components['schemas']['VoucherCreateRequest']
type VoucherUpdateRequest = components['schemas']['VoucherUpdateRequest']
type CashFlowItem = components['schemas']['LedgerCashFlowItem']

const STANDARD_CASH_FLOW_ACCOUNT_KEYS = [
  'ASSET.CASH',
  'ASSET.BANK_DEPOSIT',
  'ASSET.OTHER_MONETARY_FUNDS',
] as const

type VoucherForm = { periodId?: string; voucherDate: Dayjs; voucherType: string; voucherNumber?: string; summary?: string; lines: Array<{ accountId?: string; side: 'DEBIT' | 'CREDIT'; currency: string; originalAmount: string; exchangeRate: string; summary?: string; cashFlowItemId?: string; quantity?: string; unitPrice?: string; dimensionValues?: Record<string, string> }> }
const emptyLines: VoucherForm['lines'] = []
const blankLine = (): VoucherForm['lines'][number] => ({ side: 'DEBIT', currency: 'CNY', originalAmount: '', exchangeRate: '1' })
const fiveBlankLines = () => Array.from({ length: 5 }, blankLine)
export const voucherAmountPattern = /^-?\d+(?:\.\d+)?$/
type PeriodDateRange = Pick<Period, 'startDate' | 'endDate' | 'status'>

export interface CashFlowLineValidation {
  lineIndex: number
  message: string
}

export class CashFlowValidationError extends Error {
  readonly lines: CashFlowLineValidation[]

  constructor(lines: CashFlowLineValidation[]) {
    super(lines.map((line) => line.message).join('；'))
    this.name = 'CashFlowValidationError'
    this.lines = lines
  }
}

/** Resolve formula references with the same leaf-account semantics as the backend. */
export function resolveCashFlowAccountIds(references: AccountReference[], accounts: Account[]): Set<string> {
  const standardKeys = new Set<string>([
    ...STANDARD_CASH_FLOW_ACCOUNT_KEYS,
    ...references
      .filter((reference) => reference.type === 'STANDARD_ACCOUNT_KEY')
      .map((reference) => reference.value),
  ])
  const concreteIds = new Set(references
    .filter((reference) => reference.type === 'ACCOUNT_ID')
    .map((reference) => reference.value))
  const accountsById = new Map(accounts.map((account) => [account.id, account]))
  const result = new Set<string>()

  for (const account of accounts) {
    if (!account.isLeaf) continue
    const visited = new Set<string>()
    let current: Account | undefined = account
    while (current && !visited.has(current.id)) {
      if (concreteIds.has(current.id)
        || current.cashFlowRequired
        || Boolean(current.standardAccountKey && standardKeys.has(current.standardAccountKey))) {
        result.add(account.id)
        break
      }
      visited.add(current.id)
      current = current.parentId ? accountsById.get(current.parentId) : undefined
    }
  }
  return result
}

/**
 * Frontend mirror of the backend cash-flow classification constraint. Cash lines are
 * lines whose account belongs to the fixed standard cash keys, the published formula's
 * compatible cash account set, or is flagged `cashFlowRequired`. Pure cash internal
 * transfers stay optional; a compound voucher with non-cash lines requires every cash
 * line to carry an active item
 * referenced by the published CASH_FLOW formula.
 *
 * Pass `reportableItems: null` when the published formula is unavailable so the
 * required-check is skipped (the backend then decides).
 */
export function validateCashFlowLines(
  lines: VoucherForm['lines'],
  isCashAccount: (accountId?: string) => boolean,
  reportableItems: CashFlowItem[] | null,
): CashFlowLineValidation[] {
  if (!reportableItems) return []
  const cashIndexes = lines
    .map((line, index) => ({ line, index }))
    .filter(({ line }) => isCashAccount(line.accountId))
  if (cashIndexes.length === 0) return []
  const hasNonCashLine = lines.some((line) => Boolean(line.accountId) && !isCashAccount(line.accountId))
  if (!hasNonCashLine) return []
  const reportableIds = new Set(reportableItems.map((item) => item.id))
  const errors: CashFlowLineValidation[] = []
  for (const { line, index } of cashIndexes) {
    if (!line.cashFlowItemId) {
      errors.push({ lineIndex: index, message: `第 ${index + 1} 条分录的现金收支必须选择现金流项目` })
    } else if (!reportableIds.has(line.cashFlowItemId)) {
      errors.push({ lineIndex: index, message: `第 ${index + 1} 条分录使用的现金流项目不在当前报表公式中（或已停用）` })
    }
  }
  return errors
}

export const dateBelongsToPeriod = (period: PeriodDateRange | undefined, date: Dayjs | undefined) => {
  const value = date?.format('YYYY-MM-DD')
  return Boolean(value && period && period.startDate <= value && value <= period.endDate)
}
export const openPeriodForDate = <T extends PeriodDateRange>(periods: T[], date: Dayjs | undefined) => {
  return periods.find((period) => period.status === 'OPEN' && dateBelongsToPeriod(period, date))
}
export function buildVoucherRequestBody(value: VoucherForm, existingVoucher: false): VoucherCreateRequest
export function buildVoucherRequestBody(value: VoucherForm, existingVoucher: true, expectedVersion: number): VoucherUpdateRequest
export function buildVoucherRequestBody(value: VoucherForm, existingVoucher: boolean, expectedVersion?: number): VoucherCreateRequest | VoucherUpdateRequest {
  const common = {
    voucherDate: value.voucherDate.format('YYYY-MM-DD'),
    voucherType: value.voucherType,
    summary: value.summary,
    lines: value.lines.map(({ dimensionValues, ...line }) => ({
    ...line,
    originalAmount: String(line.originalAmount),
    exchangeRate: String(line.exchangeRate),
    dimensions: Object.entries(dimensionValues || {})
      .filter(([, dimensionValueId]) => Boolean(dimensionValueId))
      .map(([dimensionTypeId, dimensionValueId]) => ({ dimensionTypeId, dimensionValueId })),
    })),
  }
  if (!existingVoucher) return common
  if (expectedVersion === undefined || !value.periodId || !value.voucherNumber) {
    throw new Error('已保存凭证缺少版本、会计期间或凭证号。')
  }
  return { ...common, expectedVersion, periodId: value.periodId, voucherNumber: value.voucherNumber }
}

function groupAmount(value: string) {
  if (!/^-?\d+(\.\d+)?$/.test(value)) return value
  const [whole, fraction = ''] = value.split('.')
  // Keep meaningful sub-cent digits. Formatting must never modify the form value.
  const decimals = fraction.replace(/0+$/, '').padEnd(2, '0')
  return `${whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',')}.${decimals}`
}

function advanceEntry(event: React.KeyboardEvent<HTMLTableRowElement>) {
  const target = event.target
  if (event.key !== 'Enter' || event.nativeEvent.isComposing || event.defaultPrevented
    || !(target instanceof HTMLInputElement) || target.getAttribute('role') === 'combobox') return
  event.preventDefault()
  const fields = Array.from(event.currentTarget.closest('tbody')?.querySelectorAll<HTMLInputElement>(
    'input:not(:disabled)',
  ) ?? []).filter((field) => field.getClientRects().length > 0)
  const index = fields.indexOf(target)
  if (index >= 0) fields[index + 1]?.focus()
}

function VoucherAmountCell({ form, fieldName, side, onChange }: {
  form: FormInstance<VoucherForm>
  fieldName: number
  side: 'DEBIT' | 'CREDIT'
  onChange: () => void
}) {
  const [editing, setEditing] = useState(false)
  const activeSide = Form.useWatch(['lines', fieldName, 'side'], form)
  const amount = Form.useWatch(['lines', fieldName, 'originalAmount'], form)
  const sideLabel = side === 'DEBIT' ? '借方' : '贷方'
  const visibleAmount = activeSide === side && amount && Number(amount) !== 0 ? amount : ''
  return <Input className="voucher-amount-input" inputMode="decimal" value={editing ? visibleAmount : groupAmount(visibleAmount)}
    data-negative={Number(visibleAmount) < 0} onFocus={() => setEditing(true)} onBlur={() => setEditing(false)}
    aria-label={`第 ${fieldName + 1} 条分录${sideLabel}金额`}
    onChange={(event) => {
      const lines = [...(form.getFieldValue('lines') || [])]
      lines[fieldName] = { ...lines[fieldName], side, originalAmount: event.target.value }
      form.setFieldsValue({ lines })
      onChange()
    }} />
}

function VoucherDimensionFields({ form, fieldName, accountsById, dimensionTypesById, dimensionValuesByType }: {
  form: FormInstance<VoucherForm>
  fieldName: number
  accountsById: Map<string, Account>
  dimensionTypesById: Map<string, DimensionType>
  dimensionValuesByType: Map<string, DimensionValue[]>
}) {
  const accountId = Form.useWatch(['lines', fieldName, 'accountId'], form)
  const requirements = accountsById.get(accountId ?? '')?.dimensionRequirements || []

  if (requirements.length === 0) return null

  return <Space className="voucher-dimensions" direction="vertical" size={4}>
    {requirements.map((requirement) => {
      const dimensionType = dimensionTypesById.get(requirement.dimensionTypeId)
      const name = dimensionType?.name || requirement.name
      const label = `${name}${requirement.required ? '（必填）' : ''}`
      return <Form.Item
        key={requirement.dimensionTypeId}
        name={[fieldName, 'dimensionValues', requirement.dimensionTypeId]}
        label={label}
        required={requirement.required}
        rules={requirement.required ? [{ required: true, message: `请选择${name}` }] : undefined}
      >
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          aria-label={`第 ${fieldName + 1} 条分录${label}`}
          options={(dimensionValuesByType.get(requirement.dimensionTypeId) || [])
            .filter((value) => value.status === 'ACTIVE')
            .map((value) => ({ value: value.id, label: `${value.code} ${value.name}` }))}
        />
      </Form.Item>
    })}
  </Space>
}

function VoucherCashFlowItemCell({ form, fieldName, accountsById, lines, reportableItems, allItems, isCashAccount, policyReady }: {
  form: FormInstance<VoucherForm>
  fieldName: number
  accountsById: Map<string, Account>
  lines: VoucherForm['lines']
  reportableItems: CashFlowItem[]
  allItems: CashFlowItem[]
  isCashAccount: (accountId?: string) => boolean
  policyReady: boolean
}) {
  const accountId = Form.useWatch(['lines', fieldName, 'accountId'], form)
  const currentItemId = Form.useWatch(['lines', fieldName, 'cashFlowItemId'], form)
  const account = accountId ? accountsById.get(accountId) : undefined
  const isCash = isCashAccount(accountId)
  // Auto-fill the account's default item once the item catalogue is available and the
  // default is still active and referenced by the published formula.
  useEffect(() => {
    if (!isCash || reportableItems.length === 0) return
    const defaultItemId = account?.defaultCashFlowItemId
    if (defaultItemId && reportableItems.some((item) => item.id === defaultItemId)
      && !form.getFieldValue(['lines', fieldName, 'cashFlowItemId'])) {
      form.setFieldValue(['lines', fieldName, 'cashFlowItemId'], defaultItemId)
    }
  }, [account, fieldName, form, isCash, reportableItems])
  if (!isCash) return null
  const hasNonCashLine = lines.some((line, index) =>
    index !== fieldName && Boolean(line.accountId) && !isCashAccount(line.accountId))
  const required = policyReady && hasNonCashLine
  const options = reportableItems.map((item) => ({ value: item.id, label: `${item.code} ${item.name}` }))
  // Keep a stale persisted item visible (clearly marked) instead of showing a raw id.
  if (currentItemId && !reportableItems.some((item) => item.id === currentItemId)) {
    const stale = allItems.find((item) => item.id === currentItemId)
    options.push({
      value: currentItemId,
      label: stale ? `${stale.code} ${stale.name}（已停用或不在公式中）` : `${currentItemId}（已失效）`,
    })
  }
  return <Form.Item
    name={[fieldName, 'cashFlowItemId']}
    rules={required ? [{ required: true, message: '请选择现金流项目' }] : undefined}
  >
    <Select
      allowClear
      showSearch
      optionFilterProp="label"
      aria-label={`第 ${fieldName + 1} 条分录现金流项目`}
      loading={!policyReady}
      disabled={!policyReady}
      placeholder={!policyReady ? '正在读取现金流分类规则' : required ? '选择现金流项目（必选）' : '内部划转，可不选'}
      options={options}
    />
  </Form.Item>
}

type PendingCreateAttempt = {
  idempotencyKey: string
  body: VoucherCreateRequest
  serializedBody: string
}

const VOUCHER_STATUS_META: Record<string, { label: string; className: string }> = {
  DRAFT: { label: '草稿', className: 'is-draft' },
  VALIDATED: { label: '已校验', className: 'is-validated' },
  SUBMITTED: { label: '待审核', className: 'is-submitted' },
  APPROVED: { label: '已审核', className: 'is-approved' },
  POSTED: { label: '已记账', className: 'is-posted' },
  REJECTED: { label: '已退回', className: 'is-draft' },
}

function formatRmbUppercase(value: number): string {
  if (!Number.isFinite(value) || value === 0) return ''
  const negative = value < 0
  const cents = Math.round(Math.abs(value) * 100)
  if (cents > 99999999999999) return ''
  const digits = '零壹贰叁肆伍陆柒捌玖'
  const units = ['', '拾', '佰', '仟']
  const bigUnits = ['', '万', '亿', '兆']
  const integerPart = Math.floor(cents / 100)
  const jiao = Math.floor((cents % 100) / 10)
  const fen = cents % 10

  let intStr = ''
  if (integerPart > 0) {
    let n = integerPart
    let unitIdx = 0
    let needZero = false
    while (n > 0) {
      const section = n % 10000
      if (section > 0) {
        let secStr = ''
        let zeroFlag = false
        for (let i = 0; i < 4; i += 1) {
          const d = Math.floor(section / Math.pow(10, i)) % 10
          if (d === 0) {
            if (secStr && !zeroFlag) {
              secStr = digits[0] + secStr
              zeroFlag = true
            }
          } else {
            secStr = digits[d] + units[i] + secStr
            zeroFlag = false
          }
        }
        intStr = secStr + bigUnits[unitIdx] + (needZero ? digits[0] : '') + intStr
        needZero = section < 1000
      } else if (intStr) {
        needZero = true
      }
      n = Math.floor(n / 10000)
      unitIdx += 1
    }
    intStr += '元'
  }

  let decStr = ''
  if (jiao === 0 && fen === 0) {
    decStr = '整'
  } else {
    if (jiao > 0) decStr += `${digits[jiao]}角`
    else if (integerPart > 0) decStr += '零'
    if (fen > 0) decStr += `${digits[fen]}分`
  }

  return `${negative ? '负' : ''}${intStr}${decStr}`
}

function isDefiniteCreateValidationRejection(error: unknown): boolean {
  if (!(error instanceof ApiError)) return false
  if (error.problem.retryable === true) return false
  return error.status === 400 || error.status === 422
}

export function VoucherEditorPage() {
  const { ledgerId = '', voucherId } = useParams(); const { session } = useAuth(); const client = useQueryClient(); const navigate = useNavigate(); const { modal, message } = AntApp.useApp(); const { closeTab } = useWorkspaceTabs(); const [form] = Form.useForm<VoucherForm>(); const [commentAction, setCommentAction] = useState<'approve' | 'reject' | null>(null); const [pendingAction, setPendingAction] = useState<string | null>(null)
  const [savedVoucher, setSavedVoucher] = useState<Voucher | null>(null)
  const pendingCreateRef = useRef<PendingCreateAttempt | null>(null)
  const tabId = voucherId === 'new' ? 'voucher-new' : `voucher-${voucherId}`; const [dirty, setDirty] = useState(false)
  useEffect(() => {
    pendingCreateRef.current = null
    setSavedVoucher(null)
  }, [ledgerId, voucherId])
  const accounts = useQuery({ queryKey: ['accounts', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/accounts', { headers: apiHeaders(session!), params: { path: { ledgerId } } })), enabled: Boolean(session && ledgerId) })
  const ledger = useQuery({ queryKey: ['ledger', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}', { headers: apiHeaders(session!), params: { path: { ledgerId } } })), enabled: Boolean(session && ledgerId) })
  const dimensionTypes = useQuery({ queryKey: ['dimension-types', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/dimension-types', { headers: apiHeaders(session!), params: { path: { ledgerId } } })), enabled: Boolean(session && ledgerId) })
  const periods = useQuery({ queryKey: ['periods', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/periods', { headers: apiHeaders(session!), params: { path: { ledgerId } } })), enabled: Boolean(session && ledgerId) })
  const voucher = useQuery({ queryKey: ['voucher', ledgerId, voucherId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/vouchers/{voucherId}', { headers: apiHeaders(session!), params: { path: { ledgerId, voucherId: voucherId! } } })), enabled: Boolean(session && ledgerId && voucherId && voucherId !== 'new') })
  const cashFlowCheckEnabled = ledger.data?.cashFlowCheckEnabled === true
  const cashFlowItems = useQuery({ queryKey: ['cash-flow-items', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/cash-flow-items', { headers: apiHeaders(session!), params: { path: { ledgerId } } })), enabled: Boolean(session && ledgerId && cashFlowCheckEnabled) })
  const cashFlowFormula = useQuery({ queryKey: ['report-formula', ledgerId, 'CASH_FLOW'], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/report-formulas/{code}', { headers: apiHeaders(session!), params: { path: { ledgerId, code: 'CASH_FLOW' } } })), enabled: Boolean(session && ledgerId && cashFlowCheckEnabled) })
  const accountsById = useMemo(() => new Map((accounts.data || []).map((account) => [account.id, account])), [accounts.data])
  const reportableCashFlowItemCodes = useMemo(() => {
    const definition = cashFlowFormula.data?.publishedDefinition
    return definition ? new Set(cashFlowItemCodes(definitionFromJson(definition))) : new Set<string>()
  }, [cashFlowFormula.data])
  const reportableCashFlowItems = useMemo(() => (cashFlowItems.data || [])
    .filter((item) => item.status === 'ACTIVE' && reportableCashFlowItemCodes.has(item.code)), [cashFlowItems.data, reportableCashFlowItemCodes])
  const publishedCashFlowDefinition = cashFlowFormula.data?.publishedDefinition
  const cashFlowPolicyReady = Boolean(publishedCashFlowDefinition)
    && cashFlowFormula.isSuccess && cashFlowItems.isSuccess && accounts.isSuccess
  const cashFlowFormulaMissing = cashFlowFormula.error instanceof ApiError
    && cashFlowFormula.error.problem.code === 'STATUTORY_FORMULA_NOT_FOUND'
  const cashFlowPolicyLoadFailed = (cashFlowFormula.isError && !cashFlowFormulaMissing)
    || (Boolean(publishedCashFlowDefinition) && cashFlowItems.isError)
  // Cash accounts are the fixed standard keys plus published-formula compatibility
  // references, expanded to leaf accounts. The legacy `cashFlowRequired` flag is
  // honoured as an additional signal.
  const cashAccountIds = useMemo(() => {
    const definition = publishedCashFlowDefinition
    if (!definition) return new Set<string>()
    return resolveCashFlowAccountIds(
      cashFlowAccountReferences(definitionFromJson(definition)),
      accounts.data || [],
    )
  }, [accounts.data, publishedCashFlowDefinition])
  const isCashAccount = (accountId?: string) => Boolean(accountId) && cashAccountIds.has(accountId!)
  const watchedLines = Form.useWatch('lines', form)
  const lines = watchedLines ?? emptyLines
  const dimensionTypesById = useMemo(() => new Map((dimensionTypes.data || []).map((type) => [type.id, type])), [dimensionTypes.data])
  const requiredDimensionTypeIds = useMemo(() => Array.from(new Set(lines.flatMap((line) => (
    accountsById.get(line.accountId || '')?.dimensionRequirements.map((requirement) => requirement.dimensionTypeId) || []
  )))).sort(), [accountsById, lines])
  const dimensionValues = useQuery({
    queryKey: ['dimension-values', ledgerId, requiredDimensionTypeIds],
    queryFn: () => apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/dimension-values:batch', {
      headers: apiHeaders(session!),
      params: { path: { ledgerId } },
      body: { dimensionTypeIds: requiredDimensionTypeIds },
    })),
    enabled: Boolean(session && ledgerId && requiredDimensionTypeIds.length),
  })
  const dimensionValuesByType = new Map<string, DimensionValue[]>(
    (dimensionValues.data?.groups || []).map((group) => [group.dimensionTypeId, group.values]),
  )
  const totals = useMemo(() => voucherTotals(lines), [lines])
  const hasDebitAmount = lines.some((line) => line.side === 'DEBIT' && Boolean(line.originalAmount) && Number(line.originalAmount) !== 0)
  const hasCreditAmount = lines.some((line) => line.side === 'CREDIT' && Boolean(line.originalAmount) && Number(line.originalAmount) !== 0)
  const persistedVoucher = voucher.data || savedVoucher
  const status = persistedVoucher?.status
  const voucherPeriod = periods.data?.find((period) => period.id === persistedVoucher?.periodId)
  const closedPeriod = Boolean(persistedVoucher) && voucherPeriod?.status === 'CLOSED'
  const sourceManaged = isSourceVoucher(persistedVoucher)
  const sourceLabel = voucherSourceLabel(persistedVoucher?.sourceType)
  const editable = !persistedVoucher || (!sourceManaged && voucherPeriod?.status === 'OPEN')
  const sendCreateAttempt = async (attempt: PendingCreateAttempt): Promise<Voucher> => {
    pendingCreateRef.current = attempt
    try {
      const created = await apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers', {
        headers: { ...apiHeaders(session!), 'Idempotency-Key': attempt.idempotencyKey },
        params: { path: { ledgerId } },
        body: attempt.body,
      }))
      pendingCreateRef.current = null
      return created
    } catch (error) {
      if (isDefiniteCreateValidationRejection(error)) pendingCreateRef.current = null
      throw error
    }
  }
  const save = useMutation({
    mutationFn: async (value: VoucherForm) => {
      if (sourceManaged) {
        throw new Error(`该凭证来源于${sourceLabel}，由来源业务托管，不可直接修改。`)
      }
      const validation = cashFlowCheckEnabled ? validateCashFlowLines(value.lines, isCashAccount, cashFlowPolicyReady ? reportableCashFlowItems : null) : []
      if (validation.length > 0) throw new CashFlowValidationError(validation)
      const targetVoucher = persistedVoucher
      const targetVoucherId = targetVoucher?.id
      const openPeriod = targetVoucher ? undefined : openPeriodForDate(periods.data || [], value.voucherDate)
      if (!targetVoucher && !openPeriod) {
        throw new Error('凭证日期不属于任何开放会计期间，请选择未结账期间内的日期。')
      }
      if (targetVoucher && !dateBelongsToPeriod(voucherPeriod, value.voucherDate)) {
        throw new Error(`凭证保存后不能修改会计期间，日期必须保留在 ${voucherPeriod?.periodCode || '原会计期间'}。`)
      }
      if (targetVoucher && targetVoucherId) {
        const requestValue = { ...value, periodId: targetVoucher.periodId, voucherNumber: targetVoucher.voucherNumber ?? undefined, voucherType: targetVoucher.voucherType }
        const body = buildVoucherRequestBody(requestValue, true, targetVoucher.version)
        return apiData(openApiClient.PUT('/v1/ledgers/{ledgerId}/vouchers/{voucherId}', { headers: apiHeaders(session!), params: { path: { ledgerId, voucherId: targetVoucherId } }, body }))
      }
      const nextBody = buildVoucherRequestBody(value, false)
      const nextSerialized = JSON.stringify(nextBody)
      const pending = pendingCreateRef.current
      if (!pending) {
        return sendCreateAttempt({ idempotencyKey: createIdempotencyKey(), body: nextBody, serializedBody: nextSerialized })
      }
      if (pending.serializedBody === nextSerialized) {
        return sendCreateAttempt(pending)
      }
      let confirmedVoucher: Voucher
      try {
        confirmedVoucher = await sendCreateAttempt(pending)
      } catch (error) {
        if (!isDefiniteCreateValidationRejection(error)) throw error
        return sendCreateAttempt({ idempotencyKey: createIdempotencyKey(), body: nextBody, serializedBody: nextSerialized })
      }
      if (voucherId === 'new') setSavedVoucher(confirmedVoucher)
      client.setQueryData(['voucher', ledgerId, confirmedVoucher.id], confirmedVoucher)
      const confirmedPeriod = periods.data?.find((period) => period.id === confirmedVoucher.periodId)
      if (confirmedPeriod && !dateBelongsToPeriod(confirmedPeriod, value.voucherDate)) {
        throw new Error(`凭证保存后不能修改会计期间，日期必须保留在 ${confirmedPeriod.periodCode}。`)
      }
      const updateBody = buildVoucherRequestBody({
        ...value,
        periodId: confirmedVoucher.periodId,
        voucherNumber: confirmedVoucher.voucherNumber ?? undefined,
        voucherType: confirmedVoucher.voucherType,
      }, true, confirmedVoucher.version)
      return apiData(openApiClient.PUT('/v1/ledgers/{ledgerId}/vouchers/{voucherId}', {
        headers: apiHeaders(session!),
        params: { path: { ledgerId, voucherId: confirmedVoucher.id } },
        body: updateBody,
      }))
    },
    onSuccess: (value) => {
      pendingCreateRef.current = null
      const wasExisting = voucherId !== 'new' || savedVoucher !== null
      if (voucherId === 'new') setSavedVoucher(value)
      setDirty(false)
      clearWorkspaceTabDirty(tabId)
      client.setQueryData(['voucher', ledgerId, value.id], value)
      void client.invalidateQueries({ queryKey: ['vouchers', ledgerId] })
      message.success(wasExisting ? '凭证修改成功' : '凭证保存成功')
    },
    onError: (error) => {
      if (error instanceof CashFlowValidationError) {
        modal.error({ title: '现金流项目未分类', content: <ul style={{ margin: 0, paddingLeft: 20 }}>{error.lines.map((line) => <li key={line.lineIndex}>{line.message}</li>)}</ul> })
        return
      }
      message.error(error instanceof ApiError && error.problem.code === 'VOUCHER_NOT_BALANCED'
        ? '借贷金额不平衡，凭证未保存。'
        : error instanceof ApiError && error.problem.code === 'VOUCHER_PERIOD_IMMUTABLE'
          ? '凭证保存后不能修改会计期间。'
          : error instanceof ApiError && (error.problem.code === 'CASH_FLOW_CLASSIFICATION_REQUIRED' || error.problem.code === 'CASH_FLOW_ITEM_NOT_REPORTABLE')
            ? '现金流项目不符合当前公式要求：' + error.message
            : error instanceof ApiError || error instanceof Error ? error.message : '凭证保存失败，请稍后重试。')
    },
  })
  const action = async (name: 'validate' | 'submit' | 'approve' | 'reject' | 'post', body?: { comment: string }): Promise<boolean> => {
    const requiresCashFlowValidation = name === 'validate' || name === 'submit' || name === 'post'
    const validation = cashFlowCheckEnabled && requiresCashFlowValidation
      ? validateCashFlowLines(form.getFieldValue('lines') || [], isCashAccount, cashFlowPolicyReady ? reportableCashFlowItems : null)
      : []
    if (validation.length > 0) {
      modal.error({ title: '现金流项目未分类', content: <ul style={{ margin: 0, paddingLeft: 20 }}>{validation.map((line) => <li key={line.lineIndex}>{line.message}</li>)}</ul> })
      return false
    }
    if (!voucherId || voucherId === 'new' || pendingAction) return false; setPendingAction(name); try { const request = { headers: apiHeaders(session!), params: { path: { ledgerId, voucherId } } }; if (name === 'validate') await apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:validate', request)); if (name === 'submit') await apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:submit', request)); if (name === 'approve') await apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:approve', { ...request, body: body! })); if (name === 'reject') await apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:reject', { ...request, body: body! })); if (name === 'post') await apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/vouchers/{voucherId}:post', request)); await voucher.refetch(); void client.invalidateQueries({ queryKey: ['vouchers', ledgerId] }); return true } catch (error) { modal.error(error instanceof ApiError && error.problem.code === 'RESOURCE_VERSION_CONFLICT' ? { title: '凭证已被其他人修改', content: '请刷新后确认是否放弃本地修改。' } : error instanceof ApiError && (error.problem.code === 'CASH_FLOW_CLASSIFICATION_REQUIRED' || error.problem.code === 'CASH_FLOW_ITEM_NOT_REPORTABLE') ? { title: '现金流项目不符合要求', content: error.message } : { title: '凭证操作失败', content: error instanceof ApiError ? error.message : '请稍后重试。' }); return false } finally { setPendingAction(null) } }
  const removeVoucher = async () => { if (!voucherId || voucherId === 'new' || pendingAction) return; setPendingAction('delete'); try { await apiData(openApiClient.DELETE('/v1/ledgers/{ledgerId}/vouchers/{voucherId}', { headers: apiHeaders(session!), params: { path: { ledgerId, voucherId } } })); clearWorkspaceTabDirty(tabId); client.removeQueries({ queryKey: ['voucher', ledgerId, voucherId], exact: true }); void client.invalidateQueries({ queryKey: ['vouchers', ledgerId] }); message.success('凭证删除成功'); closeTab(tabId, { discardChanges: true }); navigate(`/ledgers/${ledgerId}/vouchers`) } catch (error) { message.error(error instanceof ApiError ? error.message : '删除凭证失败，请稍后重试。'); throw error } finally { setPendingAction(null) } }
  const initial = voucher.data ? { ...voucher.data, voucherDate: dayjs(voucher.data.voucherDate), lines: voucher.data.lines.map((line) => ({ ...line, originalAmount: line.originalAmount, exchangeRate: line.exchangeRate, dimensionValues: Object.fromEntries(line.dimensions.map((dimension) => [dimension.dimensionTypeId, dimension.dimensionValueId])) })) } : { voucherDate: dayjs(), voucherType: '记', lines: fiveBlankLines() }
  useEffect(() => { if (voucher.data) form.setFieldsValue({ ...voucher.data, voucherDate: dayjs(voucher.data.voucherDate), lines: voucher.data.lines.map((line) => ({ ...line, originalAmount: line.originalAmount, exchangeRate: line.exchangeRate, dimensionValues: Object.fromEntries(line.dimensions.map((dimension) => [dimension.dimensionTypeId, dimension.dimensionValueId])) })) } as VoucherForm) }, [voucher.data, form])
  useEffect(() => { setWorkspaceTabDirty(tabId, dirty); if (!dirty) return; const beforeUnload = (event: BeforeUnloadEvent) => { event.preventDefault() }; window.addEventListener('beforeunload', beforeUnload); return () => window.removeEventListener('beforeunload', beforeUnload) }, [dirty, tabId])
  useEffect(() => () => clearWorkspaceTabDirty(tabId), [tabId])
  if (voucher.isError) return <Alert type="error" message="凭证读取失败" />
  if (voucherId !== 'new' && (voucher.isLoading || periods.isLoading)) return <Space role="status"><Spin /><Typography.Text>正在读取凭证会计期间</Typography.Text></Space>
  if (persistedVoucher && (periods.isError || !voucherPeriod)) return <Alert type="error" message="凭证所属会计期间读取失败，当前凭证不可编辑" />
  const statusInfo = persistedVoucher?.status ? VOUCHER_STATUS_META[persistedVoucher.status] : undefined
  const balanceDiff = totals.debit.minus(totals.credit)
  const hasAnyAmount = hasDebitAmount || hasCreditAmount
  const isBalanced = hasAnyAmount && balanceDiff.isZero()
  const rmbUppercase = isBalanced ? formatRmbUppercase(totals.debit.toNumber()) : ''

  return <Space direction="vertical" size={14} className="voucher-editor-shell">
    <div className="voucher-page-toolbar">
      <div className="voucher-toolbar-left">
        <Button type="text" size="small" icon={<ArrowLeftOutlined />} onClick={() => navigate(`/ledgers/${ledgerId}/vouchers`)}>返回列表</Button>
        {persistedVoucher ? (
          <span className={`voucher-status-pill ${statusInfo?.className || ''}`}>
            <span>{statusInfo?.label || persistedVoucher.status}</span>
          </span>
        ) : (
          <span className="voucher-status-pill is-new">新凭证</span>
        )}
        {dirty && editable && <span className="voucher-dirty-badge"><span className="voucher-dirty-dot" />未保存修改</span>}
      </div>

    </div>
    {cashFlowCheckEnabled && cashFlowPolicyLoadFailed && <Alert
      type="warning"
      showIcon
      message="现金流分类规则读取失败"
      description="当前页面不会使用不完整的规则执行前端校验，保存或状态操作仍以后端校验结果为准。请刷新后重试。"
      action={<Button size="small" onClick={() => { void cashFlowFormula.refetch(); void cashFlowItems.refetch() }}>重试</Button>}
    />}
    {sourceManaged && <Alert
      type="info"
      showIcon
      message={`来源凭证：${sourceLabel}`}
      description="该凭证由来源业务自动生成并托管，当前仅支持查看，不可直接编辑或删除，请前往对应来源业务处理。"
    />}
    <Card className={`voucher-editor-card${closedPeriod ? ' voucher-editor-card-closed' : ''}`}>
      {closedPeriod && <div className="voucher-closed-stamp" role="status">已结账</div>}
      <div inert={!editable ? true : undefined} aria-label={!editable ? (closedPeriod ? '已结账凭证，只读' : `来源凭证（${sourceLabel}），只读`) : undefined}>
      <Form className="voucher-editor-form" form={form} layout="vertical" initialValues={initial} onValuesChange={() => setDirty(true)} onFinish={(value) => save.mutate(value as VoucherForm)}>
      <div className="voucher-document-header">
        <div className="voucher-header-fields">
          <Form.Item name="voucherType" hidden><Input /></Form.Item><Form.Item name="voucherNumber" hidden><Input /></Form.Item><Form.Item name="periodId" hidden><Input /></Form.Item>
          {persistedVoucher ? <Typography.Text className="voucher-number-display">凭证号 {persistedVoucher.voucherType}-{persistedVoucher.voucherNumber}</Typography.Text> : <Typography.Text className="voucher-number-pending">凭证号由系统保存时自动生成</Typography.Text>}
        </div>
        <div className="voucher-document-title">
          <Typography.Title level={1}>记账凭证</Typography.Title>
          {persistedVoucher
            ? <Typography.Text className="voucher-period-caption">会计期间 {voucherPeriod?.periodCode || '—'}（保存后不可修改）</Typography.Text>
            : <Typography.Text className="voucher-period-caption" type="secondary">会计期间由凭证日期自动确定</Typography.Text>}
        </div>
        <div className="voucher-header-fields voucher-header-fields-right">
          <Form.Item name="voucherDate" label="日期" rules={[{ required: true }]}><DatePicker aria-label="凭证日期" disabledDate={(date) => persistedVoucher ? !dateBelongsToPeriod(voucherPeriod, date) : !openPeriodForDate(periods.data || [], date)} /></Form.Item>
        </div>
      </div>
      <Form.List name="lines">{(fields, { add, remove }) => <>
        <Table className="voucher-entry-table" bordered size="middle" pagination={false} tableLayout="fixed" scroll={{ x: 704, y: 'max(170px, calc(100vh - 404px))' }}
          onRow={() => ({ onKeyDown: advanceEntry })} rowKey="key" dataSource={fields}
          locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无分录" /> }}
          columns={[
            { title: '行号', width: 64, align: 'center', render: (_, field) => <div className="voucher-row-index">
              <span>{field.name + 1}</span>
              <div className="voucher-line-actions">
                <Button size="small" type="text" icon={<PlusOutlined />} title="插入" aria-label={`在第 ${field.name + 1} 条分录前插入`}
                  onClick={() => add({ side: 'DEBIT', currency: 'CNY', originalAmount: '', exchangeRate: '1' }, field.name)} />
                <Button size="small" type="text" danger icon={<DeleteOutlined />} title="删除" aria-label={`删除第 ${field.name + 1} 条分录`} onClick={() => remove(field.name)} />
              </div>
            </div> },
            { title: '摘要', render: (_, field) => <><Form.Item name={[field.name, 'side']} hidden><Input /></Form.Item><Form.Item name={[field.name, 'currency']} hidden><Input /></Form.Item><Form.Item name={[field.name, 'exchangeRate']} hidden><Input /></Form.Item><Form.Item name={[field.name, 'originalAmount']} hidden><Input /></Form.Item><Form.Item name={[field.name, 'summary']}><Input placeholder="输入业务摘要" aria-label={`第 ${field.name + 1} 条分录摘要`} /></Form.Item></> },
            { title: '会计科目', width: '32%', render: (_, field) => <><Form.Item name={[field.name, 'accountId']}><Select showSearch optionFilterProp="label" placeholder="选择末级科目" aria-label={`第 ${field.name + 1} 条分录会计科目`} onChange={(accountId) => {
              const allowedDimensionTypeIds = new Set(accountsById.get(accountId)?.dimensionRequirements.map((requirement) => requirement.dimensionTypeId) || [])
              const currentDimensionValues = form.getFieldValue(['lines', field.name, 'dimensionValues']) || {}
              form.setFieldValue(['lines', field.name, 'dimensionValues'], Object.fromEntries(
                Object.entries(currentDimensionValues).filter(([dimensionTypeId]) => allowedDimensionTypeIds.has(dimensionTypeId)),
              ))
              // Reset the cash-flow item on account change; the item cell auto-fills the
              // new account's default once the reportable item catalogue is available.
              if (cashFlowCheckEnabled) form.setFieldValue(['lines', field.name, 'cashFlowItemId'], undefined)
            }} options={(accounts.data || []).filter((account) => account.status === 'ACTIVE' && account.isLeaf).map((account) => ({ value: account.id, label: `${account.code} ${account.fullName || account.name}` }))} /></Form.Item>
              <VoucherDimensionFields form={form} fieldName={field.name} accountsById={accountsById} dimensionTypesById={dimensionTypesById} dimensionValuesByType={dimensionValuesByType} />
              {cashFlowCheckEnabled && <VoucherCashFlowItemCell form={form} fieldName={field.name} accountsById={accountsById} lines={lines} reportableItems={reportableCashFlowItems} allItems={cashFlowItems.data || []} isCashAccount={isCashAccount} policyReady={cashFlowPolicyReady} />}
            </> },
            { title: '借方金额', width: 154, align: 'right', className: 'voucher-amount-column voucher-debit-column', render: (_, field) => <VoucherAmountCell form={form} fieldName={field.name} side="DEBIT" onChange={() => setDirty(true)} /> },
            { title: '贷方金额', width: 154, align: 'right', className: 'voucher-amount-column voucher-credit-column', render: (_, field) => <VoucherAmountCell form={form} fieldName={field.name} side="CREDIT" onChange={() => setDirty(true)} /> },
          ]}
          summary={() => <Table.Summary fixed><Table.Summary.Row className="voucher-total-row">
            <Table.Summary.Cell index={0} colSpan={3}>
              <div className="voucher-total-label-cell">
                <span className="voucher-total-chinese">{rmbUppercase ? `人民币大写：${rmbUppercase}` : ''}</span>
                <span>合计（本位币）</span>
              </div>
            </Table.Summary.Cell>
            <Table.Summary.Cell index={3} className={`voucher-total-amount${hasAnyAmount && !isBalanced ? ' is-mismatch' : ''}`}>{groupAmount(totals.debit.toFixed(2))}</Table.Summary.Cell>
            <Table.Summary.Cell index={4} className={`voucher-total-amount${hasAnyAmount && !isBalanced ? ' is-mismatch' : ''}`}>{groupAmount(totals.credit.toFixed(2))}</Table.Summary.Cell>
          </Table.Summary.Row></Table.Summary>}
        />
        <div className="voucher-editor-footer">
          <div className="voucher-editor-footer-left">
            {editable && <Button className="voucher-add-line" icon={<PlusOutlined />} onClick={() => add({ side: 'DEBIT', currency: 'CNY', originalAmount: '', exchangeRate: '1' })}>新增分录</Button>}
            {editable && <span className="entry-hint">Enter 下一项 · Tab 切换字段</span>}
          </div>
          <div className="voucher-editor-footer-right">
            {hasAnyAmount && (isBalanced ? (
              <span className="voucher-balance-pill is-balanced">
                <CheckCircleFilled /> 借贷平衡
              </span>
            ) : (
              <span className="voucher-balance-pill is-unbalanced">
                <ExclamationCircleFilled /> 借贷差额 {balanceDiff.abs().toFixed(2)}
              </span>
            ))}
            {voucherId && voucherId !== 'new' && editable && <Button danger loading={pendingAction === 'delete'} disabled={Boolean(pendingAction)} onClick={() => modal.confirm({ title: '删除凭证？', content: '删除后会同步冲减余额投影。', okText: '删除', okButtonProps: { danger: true }, cancelText: '取消', onOk: removeVoucher })}>删除凭证</Button>}
            {voucherId && voucherId !== 'new' && editable && <>
              {status === 'DRAFT' && <Button loading={pendingAction === 'validate'} disabled={Boolean(pendingAction)} onClick={() => void action('validate')}>校验</Button>}
              {status === 'VALIDATED' && (voucher.data?.approvalRequired ? <Button loading={pendingAction === 'submit'} disabled={Boolean(pendingAction)} onClick={() => void action('submit')}>提交</Button> : <Button type="primary" loading={pendingAction === 'post'} disabled={Boolean(pendingAction)} onClick={() => void action('post')}>记账</Button>)}
              {status === 'SUBMITTED' && <><Button disabled={Boolean(pendingAction)} onClick={() => setCommentAction('approve')}>审批</Button><Button disabled={Boolean(pendingAction)} onClick={() => setCommentAction('reject')}>退回</Button></>}
              {status === 'APPROVED' && <Button type="primary" loading={pendingAction === 'post'} disabled={Boolean(pendingAction)} onClick={() => void action('post')}>记账</Button>}
            </>}
            {editable && <Button type="primary" htmlType="submit" loading={save.isPending} disabled={Boolean(pendingAction)}>{persistedVoucher ? '保存修改' : '保存并记账'}</Button>}
          </div>
        </div>
      </> }</Form.List>
    </Form></div></Card>
    <Modal open={Boolean(commentAction)} title="填写原因" okText="确认" cancelText="取消" confirmLoading={Boolean(pendingAction)} onCancel={() => setCommentAction(null)} onOk={async () => { const value = (document.querySelector('#voucher-action-comment') as HTMLInputElement)?.value; if (value && await action(commentAction || 'approve', { comment: value })) setCommentAction(null) }}><Input id="voucher-action-comment" placeholder="原因不能为空" /></Modal>
  </Space>
}
