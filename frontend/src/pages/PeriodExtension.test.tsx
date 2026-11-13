import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { afterEach, beforeAll, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import { PeriodExtension } from './PeriodExtension'

vi.mock('../api/client', () => ({ apiFetch: vi.fn() }))
beforeAll(() => {
  window.matchMedia = () => ({ matches: false, media: '', onchange: null, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn(), dispatchEvent: vi.fn() })
})
afterEach(() => { cleanup(); vi.resetAllMocks() })
function show(owner = true) {
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { mutations: { retry: false } } })}>
    <PeriodExtension ledgerId="ledger" auth={{ localUserId: 'owner' }} owner={owner} />
  </QueryClientProvider>)
}
it('hides extension from other roles', () => {
  show(false)
  expect(screen.queryByRole('button')).toBeNull()
  expect(apiFetch).not.toHaveBeenCalled()
})
it('requires a month and sends the chosen target', async () => {
  vi.mocked(apiFetch).mockResolvedValue([])
  show()
  const button = screen.getByRole('button', { name: '连续追加至该月' })
  expect(button).toBeDisabled()
  const input = screen.getByLabelText('追加期间至月份')
  fireEvent.change(input, { target: { value: '2027-03' } })
  fireEvent.keyDown(input, { key: 'Enter', code: 'Enter' })
  await waitFor(() => expect(button).not.toBeDisabled())
  fireEvent.click(button)
  await waitFor(() => expect(apiFetch).toHaveBeenCalledTimes(1))
  expect(JSON.parse(vi.mocked(apiFetch).mock.calls[0][2]!.body as string)).toEqual({ targetMonth: '2027-03' })
  expect(await screen.findByText(/期间已补齐/)).toBeInTheDocument()
})
it('shows projection errors without success feedback', async () => {
  vi.mocked(apiFetch).mockRejectedValue(new Error('前期余额投影未完成'))
  show()
  fireEvent.change(screen.getByLabelText('追加期间至月份'), { target: { value: '2027-03' } })
  fireEvent.keyDown(screen.getByLabelText('追加期间至月份'), { key: 'Enter', code: 'Enter' })
  await waitFor(() => expect(screen.getByRole('button', { name: '连续追加至该月' })).not.toBeDisabled())
  fireEvent.click(screen.getByRole('button', { name: '连续追加至该月' }))
  expect(await screen.findByText('前期余额投影未完成')).toBeInTheDocument()
  expect(screen.queryByText(/期间已补齐/)).toBeNull()
})
