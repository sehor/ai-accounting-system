import { Empty, Tag, Typography } from 'antd'
import type { ReactNode } from 'react'

export function PageHeader({ title, actions, count }: { title: string; actions?: ReactNode; count?: number }) {
  return <header className="page-heading workspace-heading">
    <div className="page-heading-title-row">
      <Typography.Title level={1}>{title}</Typography.Title>
      {count != null && <span className="workspace-count">{count}</span>}
    </div>
    {actions && <div className="workspace-actions">{actions}</div>}
  </header>
}

export function FilterBar({ children, actions }: { children: ReactNode; actions?: ReactNode }) {
  return <div className="filter-bar">
    <div className="filter-fields">{children}</div>
    {actions && <div className="workspace-actions">{actions}</div>}
  </div>
}

export function EmptyState({ children }: { children: ReactNode }) {
  return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={children} />
}

export function ActiveTag({ status, active = '启用' }: { status: string; active?: string }) {
  const enabled = status === 'ACTIVE'
  return <Tag bordered={false} color={enabled ? 'success' : 'default'}>
    {enabled ? active : status === 'INACTIVE' ? '停用' : status}
  </Tag>
}

export function standardName(code: string, version: string) {
  const name = code === 'SME' ? '小企业会计准则' : code === 'CAS' || code === 'GENERAL' ? '企业会计准则' : code
  return version ? `${name} · ${version}` : name
}
