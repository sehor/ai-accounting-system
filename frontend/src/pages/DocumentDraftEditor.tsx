import { Alert, Button, Card, DatePicker, Form, Input, Modal, Select, Space, Tag } from 'antd'
import { useQuery } from '@tanstack/react-query'
import dayjs from 'dayjs'
import { useState } from 'react'
import { apiData, apiFetch, apiHeaders, openApiClient } from '../api/client'
import type { components } from '../api/generated'
import { useAuth } from '../auth/AuthProvider'

type Line = Omit<components['schemas']['VoucherLineRequest'], 'exchangeRate' | 'originalAmount'> & {
  exchangeRate?: number | string | null; originalAmount?: number | string | null
}
export type DocumentDraft = components['schemas']['DocumentVoucherDraft']

export function DocumentDraftEditor({ ledgerId, initial, onClose, onPosted }: {
  ledgerId: string; initial: DocumentDraft; onClose: () => void; onPosted: (id: string) => void
}) {
  const { session } = useAuth()
  const [draft, setDraft] = useState(initial)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [dirty, setDirty] = useState(false)
  const [form] = Form.useForm()
  const lines: Line[] = Form.useWatch('lines', form) || []
  const base = `/ledgers/${ledgerId}/documents/${draft.documentId}/voucher-draft`
  const accounts = useQuery({ queryKey: ['accounts', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/accounts', { headers: apiHeaders(session!), params: { path: { ledgerId } } })) })
  const cashFlow = useQuery({ queryKey: ['cash-flow-items', ledgerId], queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}/cash-flow-items', { headers: apiHeaders(session!), params: { path: { ledgerId } } })) })
  const dimensionIds = [...new Set((accounts.data || []).filter(a => lines.some(l => l.accountId === a.id)).flatMap(a => a.dimensionRequirements.map(d => d.dimensionTypeId)))].sort()
  const dimensions = useQuery({ queryKey: ['dimension-values', ledgerId, dimensionIds], queryFn: () => apiData(openApiClient.POST('/v1/ledgers/{ledgerId}/dimension-values:batch', { headers: apiHeaders(session!), params: { path: { ledgerId } }, body: { dimensionTypeIds: dimensionIds } })), enabled: dimensionIds.length > 0 })
  const posted = draft.status === 'CONFIRMED'
  const initialValues = { ...initial.content, voucherDate: initial.content.voucherDate ? dayjs(initial.content.voucherDate) : null,
    lines: initial.content.lines.map(line => ({ ...line, dimensionValues: Object.fromEntries((line.dimensions || []).map(d => [d.dimensionTypeId, d.dimensionValueId])) })) }
  const close = () => {
    if (dirty) Modal.confirm({ title: '放弃尚未保存的草稿修改？', onOk: onClose })
    else onClose()
  }
  const save = async () => {
    const values = form.getFieldsValue()
    const content = { voucherDate: values.voucherDate?.format('YYYY-MM-DD') || null, summary: values.summary || null,
      lines: (values.lines || []).map((line: Line & { dimensionValues?: Record<string, string> }) => {
        const { dimensionValues, ...fields } = line
        return { ...fields, accountId: line.accountId || null, dimensions: Object.entries(dimensionValues || {}).filter(([, value]) => value).map(([dimensionTypeId, dimensionValueId]) => ({ dimensionTypeId, dimensionValueId })) }
      }) }
    const result = await apiFetch<DocumentDraft>(base, session!, { method: 'PUT', body: JSON.stringify({ expectedVersion: draft.version, content }) })
    setDraft(result); setDirty(false)
    return result
  }
  const perform = async (confirm: boolean) => {
    setBusy(true); setError('')
    try {
      const saved = await save()
      if (confirm) {
        const voucher = await apiFetch<components['schemas']['Voucher']>(`${base}:confirm`, session!, { method: 'POST', body: JSON.stringify({ expectedVersion: saved.version }) })
        onPosted(voucher.id)
      }
    } catch (e) { setError(e instanceof Error ? e.message : '草稿操作失败') }
    finally { setBusy(false) }
  }
  return <Modal open width={1000} title={<Space>票据凭证草稿<Tag color={posted ? 'green' : 'orange'}>{posted ? '已确认' : '待确认'}</Tag></Space>} onCancel={busy ? undefined : close} maskClosable={false} footer={posted
    ? <Button type="primary" onClick={() => draft.voucherId && onPosted(draft.voucherId)}>查看凭证</Button>
    : <Space><Button onClick={close} disabled={busy}>关闭</Button><Button loading={busy} onClick={() => void perform(false)}>保存草稿</Button><Button type="primary" loading={busy} onClick={() => Modal.confirm({ title: '确认补全信息并记账？', content: '将按填写的业务日期和分录生成凭证并记账。', onOk: () => perform(true) })}>确认并记账</Button></Space>}>
    <Space direction="vertical" style={{ width: '100%' }}>
      <Alert type="info" showIcon message="保存草稿不影响余额。核对日期、科目和辅助信息后，点击确认并记账。" />
      {!posted && <Alert type="warning" message={dirty ? '有未保存修改；保存后刷新待补项。' : draft.pendingFields.length ? draft.pendingFields.join('；') : '字段已填写，记账时还将校验期间、借贷平衡及科目规则。'} />}
      {error && <Alert type="error" showIcon message={error} />}
      {(accounts.isError || dimensions.isError || cashFlow.isError) && <Alert type="error" message="部分科目或辅助资料读取失败，请重新打开草稿后再确认。" />}
      <Form form={form} layout="vertical" initialValues={initialValues} disabled={posted || busy} onValuesChange={() => setDirty(true)}>
        <Space align="start"><Form.Item name="voucherDate" label="业务日期"><DatePicker aria-label="业务日期" /></Form.Item><Form.Item name="summary" label="凭证摘要"><Input maxLength={1000} /></Form.Item></Space>
        <Form.List name="lines">{(fields, { add, remove }) => <Space direction="vertical" style={{ width: '100%' }}>{fields.map(({ key, name }) => {
          const account = accounts.data?.find(a => a.id === lines[name]?.accountId)
          return <Card key={key} size="small" title={`分录 ${name + 1}`} extra={<Button type="text" disabled={posted || busy} onClick={() => remove(name)}>删除</Button>}>
            <Space wrap align="start">
              <Form.Item name={[name, 'accountId']} label="科目"><Select aria-label={`分录 ${name + 1} 科目`} allowClear showSearch optionFilterProp="label" style={{ width: 270 }} loading={accounts.isLoading} options={(accounts.data || []).filter(a => a.isLeaf && a.status === 'ACTIVE').map(a => ({ value: a.id, label: `${a.code} ${a.fullName || a.name}` }))} onChange={() => form.setFieldValue(['lines', name, 'dimensionValues'], {})} /></Form.Item>
              <Form.Item name={[name, 'side']} label="方向"><Select style={{ width: 90 }} options={[{ value: 'DEBIT', label: '借' }, { value: 'CREDIT', label: '贷' }]} /></Form.Item>
              <Form.Item name={[name, 'currency']} label="币种"><Input style={{ width: 80 }} maxLength={3} /></Form.Item>
              <Form.Item name={[name, 'originalAmount']} label="原币金额"><Input style={{ width: 130 }} /></Form.Item>
              <Form.Item name={[name, 'exchangeRate']} label="汇率"><Input style={{ width: 100 }} /></Form.Item>
              <Form.Item name={[name, 'summary']} label="分录摘要"><Input maxLength={1000} /></Form.Item>
              <Form.Item name={[name, 'cashFlowItemId']} label="现金流项目"><Select allowClear style={{ width: 220 }} options={(cashFlow.data || []).filter(i => i.status === 'ACTIVE').map(i => ({ value: i.id, label: `${i.code} ${i.name}` }))} /></Form.Item>
              {account?.quantityEnabled && <><Form.Item name={[name, 'quantity']} label={`数量（${account.unitName || ''}）`}><Input /></Form.Item><Form.Item name={[name, 'unitPrice']} label="单价"><Input /></Form.Item></>}
              {account?.dimensionRequirements.map(d => <Form.Item key={d.dimensionTypeId} name={[name, 'dimensionValues', d.dimensionTypeId]} label={`${d.name}${d.required ? '（必填）' : ''}`}><Select allowClear style={{ width: 180 }} loading={dimensions.isLoading} options={(dimensions.data?.groups.find(g => g.dimensionTypeId === d.dimensionTypeId)?.values || []).filter(v => v.status === 'ACTIVE').map(v => ({ value: v.id, label: `${v.code} ${v.name}` }))} /></Form.Item>)}
            </Space>
          </Card>
        })}<Button disabled={posted || busy} onClick={() => add({ side: 'DEBIT', currency: '', exchangeRate: '', originalAmount: '' })}>添加分录</Button></Space>}</Form.List>
      </Form>
    </Space>
  </Modal>
}
