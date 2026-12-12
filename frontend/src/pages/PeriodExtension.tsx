import { Alert, Button, DatePicker, Space } from 'antd'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import type { Dayjs } from 'dayjs'
import { apiFetch } from '../api/client'
import type { ApiAuth } from '../api/client'

export function PeriodExtension({ ledgerId, auth, owner }: { ledgerId: string; auth: ApiAuth; owner: boolean }) {
  const [month, setMonth] = useState<Dayjs | null>(null)
  const client = useQueryClient()
  const extend = useMutation({
    mutationFn: () => apiFetch(`/ledgers/${ledgerId}/periods:extend`, auth, { method: 'POST', body: JSON.stringify({ targetMonth: month?.format('YYYY-MM') }) }),
    onSuccess: () => client.invalidateQueries({ queryKey: ['periods', ledgerId] }),
  })
  if (!owner) return null
  return <Space className="period-extension" direction="vertical" style={{ width: '100%', marginBottom: 16 }}>
    <Space wrap><DatePicker picker="month" aria-label="追加期间至月份" value={month} onChange={(value) => { setMonth(value); extend.reset() }} disabled={extend.isPending} /><Button disabled={!month} loading={extend.isPending} onClick={() => extend.mutate()}>连续追加至该月</Button></Space>
    <span>仅向后补齐月份，单次最多 120 个月。前期余额尚未就绪时，请等待或处理失败后重试。</span>
    {extend.isError && <Alert type="error" message={extend.error instanceof Error ? extend.error.message : '期间追加失败'} />}
    {extend.isSuccess && <Alert type="success" message="期间已补齐至所选月份，重复请求不会重复建期。" />}
  </Space>
}
