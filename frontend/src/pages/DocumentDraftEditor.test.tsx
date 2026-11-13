import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest'
import { Modal } from 'antd'
import { apiFetch, openApiClient } from '../api/client'
import { DocumentDraftEditor, type DocumentDraft } from './DocumentDraftEditor'

vi.mock('../auth/AuthProvider', () => ({ useAuth: () => ({ session: { localUserId: 'owner' } }) }))
vi.mock('../api/client', async (original) => ({
  ...await original<typeof import('../api/client')>(), apiFetch: vi.fn(),
  openApiClient: { GET: vi.fn(), POST: vi.fn() },
}))
const initial: DocumentDraft = {
  id: 'draft', documentId: 'document', extractionId: 'extraction', status: 'DRAFT', version: 0,
  content: { voucherDate: null, summary: '原始摘要', lines: [
    { side: 'DEBIT', currency: 'CNY', originalAmount: '12.34', exchangeRate: '1' },
    { side: 'CREDIT', currency: 'CNY', originalAmount: '12.34', exchangeRate: '1' },
  ] }, pendingFields: ['业务日期待确认', '第 1 行科目待确认'], voucherId: null,
}
beforeAll(() => {
  window.matchMedia = () => ({ matches: false, media: '', onchange: null, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn(), dispatchEvent: vi.fn() })
  const computed = window.getComputedStyle
  window.getComputedStyle = ((element: Element) => computed(element)) as typeof window.getComputedStyle
})
beforeEach(() => {
  vi.mocked(openApiClient.GET).mockResolvedValue({ data: [], response: new Response(null, { status: 200 }) } as never)
  vi.mocked(apiFetch).mockResolvedValue({ ...initial, version: 1 })
})
afterEach(() => { cleanup(); Modal.destroyAll(); vi.restoreAllMocks(); vi.clearAllMocks() })
const show = () => {
  const onPosted = vi.fn()
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <DocumentDraftEditor ledgerId="ledger" initial={initial} onClose={vi.fn()} onPosted={onPosted} />
  </QueryClientProvider>)
  return onPosted
}

it('keeps missing dates and accounts incomplete and saves without posting', async () => {
  const onPosted = show()
  expect(screen.getByLabelText('业务日期')).toHaveValue('')
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }))
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(1))
  const [, , options] = vi.mocked(apiFetch).mock.calls[0]
  expect(options?.method).toBe('PUT')
  expect(JSON.parse(options!.body as string)).toMatchObject({ expectedVersion: 0, content: { voucherDate: null, lines: [{ accountId: null }, { accountId: null }] } })
  expect(onPosted).not.toHaveBeenCalled()
})

it('keeps the draft visible and explains a failed save', async () => {
  vi.mocked(apiFetch).mockRejectedValue(new Error('草稿已变更，请重新读取'))
  show()
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }))
  expect(await screen.findByText('草稿已变更，请重新读取')).toBeInTheDocument()
  expect(screen.getByText('票据凭证草稿')).toBeInTheDocument()
})

it('saves the latest version before explicit confirmation and retains server errors', async () => {
  vi.spyOn(Modal, 'confirm').mockImplementation((config) => { void config.onOk?.(); return { destroy: vi.fn(), update: vi.fn() } })
  vi.mocked(apiFetch).mockResolvedValueOnce({ ...initial, version: 7 }).mockRejectedValueOnce(new Error('业务日期待确认'))
  const onPosted = show()
  fireEvent.click(screen.getByRole('button', { name: '确认并记账' }))
  expect(await screen.findByText('业务日期待确认', { exact: true })).toBeInTheDocument()
  expect(apiFetch).toHaveBeenCalledTimes(2)
  const [path, , options] = vi.mocked(apiFetch).mock.calls[1]
  expect(path).toContain('voucher-draft:confirm')
  expect(JSON.parse(options!.body as string)).toEqual({ expectedVersion: 7 })
  expect(onPosted).not.toHaveBeenCalled()
})
