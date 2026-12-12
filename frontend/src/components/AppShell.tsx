import {
  App as AntApp, Avatar, Button, Dropdown, Layout, Menu, Select, Spin, Tabs, Tag, Tooltip, Typography,
} from 'antd'
import {
  ApartmentOutlined, AppstoreOutlined, BarChartOutlined, BookOutlined, DashboardOutlined,
  DatabaseOutlined, DownOutlined, EditOutlined, FileAddOutlined, LogoutOutlined,
  MenuFoldOutlined, MenuOutlined, MenuUnfoldOutlined, PaperClipOutlined, PlusOutlined,
  ReadOutlined, SafetyCertificateOutlined, SettingOutlined, TeamOutlined, UnorderedListOutlined,
} from '@ant-design/icons'
import { skipToken, useQuery } from '@tanstack/react-query'
import { Suspense, useEffect, useMemo, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { useLocation, useNavigate, useOutlet } from 'react-router-dom'
import { apiData, apiHeaders, openApiClient } from '../api/client'
import { useAuth } from '../auth/AuthProvider'
import { logoutOidc, isOidcConfigured } from '../auth/session'
import { clearWorkspaceTabDirty, isWorkspaceTabDirty } from './workspaceDirty'
import { WorkspaceTabSearchProvider } from './workspaceSearch'
import { WorkspaceTabsProvider } from './workspaceTabs'

const { Header, Sider, Content } = Layout
const TAB_STORAGE_PREFIX = 'ai-accounting.tabs.'
const DEFAULT_OPEN_KEYS = ['vouchers-group']

type WorkspaceTab = {
  id: string
  title: string
  location: string
  closable: boolean
}

function ledgerIdFromPath(pathname: string): string | undefined {
  return pathname.match(/^\/ledgers\/([^/]+)\//)?.[1]
}

export function describeTab(pathname: string, search: string): WorkspaceTab | undefined {
  const ledgerId = ledgerIdFromPath(pathname)
  if (!ledgerId) return undefined
  const base = `/ledgers/${ledgerId}`
  const location = `${pathname}${search}`
  if (pathname === `${base}/overview`) return { id: 'home', title: '首页', location, closable: false }
  if (pathname === `${base}/vouchers`) return { id: 'vouchers', title: '查凭证', location, closable: true }
  if (pathname === `${base}/vouchers/new`) return { id: 'voucher-new', title: '录凭证', location, closable: true }
  const voucherId = pathname.match(/\/vouchers\/([^/]+)$/)?.[1]
  if (voucherId) return { id: `voucher-${voucherId}`, title: `凭证 ${voucherId.slice(0, 6)}`, location, closable: true }
  const bookType = pathname.match(/\/books\/([^/]+)$/)?.[1]
  if (bookType) return {
    id: `book-${bookType}`,
    title: { 'trial-balance': '科目余额表', 'general-ledger': '总账', 'sub-ledger': '明细账', 'dimension-ledger': '辅助核算账' }[bookType] || '账簿',
    location,
    closable: true,
  }
  const reportType = pathname.match(/\/reports\/([^/]+)$/)?.[1]
  if (reportType) return {
    id: `report-${reportType}`,
    title: { 'balance-sheet': '资产负债表', 'income-statement': '利润表', 'cash-flow': '现金流量表', 'trial-balance': '科目余额表' }[reportType] || '报表',
    location,
    closable: true,
  }
  if (pathname.includes('/fixed-assets')) return { id: 'fixed-assets', title: '固定资产', location, closable: true }
  if (pathname.includes('/documents')) return { id: 'documents', title: '附件与提取', location, closable: true }
  if (pathname.includes('/accounts')) return { id: 'accounts', title: '科目', location, closable: true }
  if (pathname.includes('/settings')) return { id: 'settings', title: '账套设置', location, closable: true }
  if (pathname.includes('/audit')) return { id: 'audit', title: '审计日志', location, closable: true }
  return { id: pathname, title: '工作页', location, closable: true }
}

function readTabs(storageKey: string): WorkspaceTab[] {
  try {
    const value = JSON.parse(localStorage.getItem(storageKey) || '[]') as WorkspaceTab[]
    return Array.isArray(value) ? value.filter((tab) => tab.id && tab.location && tab.title) : []
  } catch {
    return []
  }
}

function standardLabel(code?: string): string | undefined {
  if (!code) return undefined
  const upper = code.toUpperCase()
  if (upper === 'SME') return '小企业准则'
  if (upper === 'CAS' || upper === 'GENERAL') return '企业准则'
  return upper
}

function VoucherTabTitle({ ledgerId, voucherId }: { ledgerId: string; voucherId: string }) {
  // Observe the editor's cached voucher without fetching every restored tab.
  const { data } = useQuery<{ voucherType: string; voucherNumber: string | number }>({
    queryKey: ['voucher', ledgerId, voucherId], queryFn: skipToken,
  })
  return data ? `凭证 ${data.voucherType}-${data.voucherNumber}` : '凭证详情'
}

export function AppShell() {
  const { session, signOut } = useAuth()
  const navigate = useNavigate()
  const location = useLocation()
  const outlet = useOutlet()
  const ledgerId = ledgerIdFromPath(location.pathname)
  const userKey = session?.localUserId || session?.localUserName || 'oidc-user'
  const storageKey = ledgerId ? `${TAB_STORAGE_PREFIX}${userKey}.${ledgerId}` : ''
  const [tabs, setTabs] = useState<WorkspaceTab[]>([])
  const [tabsLedgerId, setTabsLedgerId] = useState<string>()
  const [menuCollapsed, setMenuCollapsed] = useState(false)
  const [isMobile, setIsMobile] = useState(false)
  const [openKeys, setOpenKeys] = useState<string[]>(DEFAULT_OPEN_KEYS)
  const cache = useRef(new Map<string, ReactNode>())
  const currentTab = describeTab(location.pathname, location.search)
  const currentTabId = currentTab?.id
  const currentTabTitle = currentTab?.title
  const currentTabLocation = currentTab?.location
  const currentTabClosable = currentTab?.closable
  const activeTabRef = useRef<string | undefined>(undefined)
  activeTabRef.current = currentTabId

  const ledgers = useQuery({
    queryKey: ['ledgers'],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers', { headers: apiHeaders(session!) })),
    enabled: Boolean(session),
  })
  const ledgerProfile = useQuery({
    queryKey: ['ledger-profile', ledgerId],
    queryFn: () => apiData(openApiClient.GET('/v1/ledgers/{ledgerId}', { params: { path: { ledgerId: ledgerId! } }, headers: apiHeaders(session!) })),
    enabled: Boolean(session && ledgerId),
  })
  const smeLedger = ledgerProfile.data?.accountingStandardCode?.toUpperCase() === 'SME'
  const me = useQuery({
    queryKey: ['me'],
    queryFn: () => apiData(openApiClient.GET('/v1/me', { headers: apiHeaders(session!) })),
    enabled: Boolean(session),
  })

  useEffect(() => {
    if (!ledgerId) {
      setTabs([])
      setTabsLedgerId(undefined)
      cache.current.clear()
      return
    }
    const home: WorkspaceTab = {
      id: 'home', title: '首页', location: `/ledgers/${ledgerId}/overview`, closable: false,
    }
    const restored = readTabs(`${TAB_STORAGE_PREFIX}${userKey}.${ledgerId}`)
      .filter((tab) => tab.location.startsWith(`/ledgers/${ledgerId}/`))
    const merged = [home, ...restored.filter((tab) => tab.id !== 'home')]
    setTabs(merged)
    setTabsLedgerId(ledgerId)
    cache.current.clear()
  }, [ledgerId, userKey])

  useEffect(() => {
    if (!currentTabId || !currentTabTitle || !currentTabLocation || tabsLedgerId !== ledgerId) return
    const nextTab: WorkspaceTab = {
      id: currentTabId,
      title: currentTabTitle,
      location: currentTabLocation,
      closable: currentTabClosable ?? true,
    }
    setTabs((current) => {
      const existing = current.find((tab) => tab.id === currentTabId)
      if (existing?.location === currentTabLocation && existing.title === currentTabTitle) return current
      return existing
        ? current.map((tab) => tab.id === currentTabId ? nextTab : tab)
        : [...current, nextTab]
    })
  }, [currentTabClosable, currentTabId, currentTabLocation, currentTabTitle, ledgerId, tabsLedgerId])

  useEffect(() => {
    if (storageKey && tabsLedgerId === ledgerId && tabs.length) {
      localStorage.setItem(storageKey, JSON.stringify(tabs))
    }
  }, [ledgerId, storageKey, tabs, tabsLedgerId])

  if (currentTab && currentTabLocation) cache.current.set(currentTab.id,
    <WorkspaceTabSearchProvider tabId={currentTab.id} location={currentTabLocation} activeTabRef={activeTabRef}>
      {outlet}
    </WorkspaceTabSearchProvider>,
  )

  const selectedKey = useMemo(() => {
    const path = location.pathname
    if (path.includes('/vouchers/new')) return 'voucher-new'
    if (path.includes('/vouchers')) return 'vouchers'
    if (path.includes('/books/trial-balance')) return 'trial-balance'
    if (path.includes('/books/general-ledger')) return 'general-ledger'
    if (path.includes('/books/sub-ledger')) return 'sub-ledger'
    if (path.includes('/books/dimension-ledger')) return 'dimension-ledger'
    if (path.includes('/reports/balance-sheet')) return 'balance-sheet'
    if (path.includes('/reports/income-statement')) return 'income-statement'
    if (path.includes('/reports/cash-flow')) return 'cash-flow'
    if (path.includes('/fixed-assets')) return 'fixed-assets'
    if (path.includes('/documents')) return 'documents'
    if (path.includes('/accounts')) return 'accounts'
    if (path.includes('/settings')) return 'settings'
    if (path.includes('/audit')) return 'audit'
    if (path === '/ledgers') return 'ledgers'
    if (path.startsWith('/admin')) return 'admin'
    return 'overview'
  }, [location.pathname])

  const activeGroup = location.pathname.includes('/books/') ? 'books-group'
    : location.pathname.includes('/reports/') ? 'reports-group'
      : location.pathname.includes('/vouchers') ? 'vouchers-group' : undefined
  useEffect(() => {
    if (activeGroup) setOpenKeys((keys) => keys.includes(activeGroup) ? keys : [...keys, activeGroup])
  }, [activeGroup])

  const go = (suffix: string) => {
    if (!ledgerId) return
    navigate(`/ledgers/${ledgerId}/${suffix}`)
    if (isMobile) setMenuCollapsed(true)
  }

  const removeTab = (tabId: string, options?: { discardChanges?: boolean }) => {
    const target = tabs.find((tab) => tab.id === tabId)
    if (!target?.closable) return
    if (!options?.discardChanges && isWorkspaceTabDirty(tabId)
      && !window.confirm('关闭凭证标签？未保存的修改将丢失。')) return
    const index = tabs.findIndex((tab) => tab.id === tabId)
    const remaining = tabs.filter((tab) => tab.id !== tabId)
    cache.current.delete(tabId)
    clearWorkspaceTabDirty(tabId)
    setTabs(remaining)
    if (currentTab?.id === tabId) navigate((remaining[index] || remaining[index - 1] || remaining[0]).location)
  }
  const closeOthers = () => {
    if (!currentTab) return
    const closing = tabs.filter((tab) => tab.closable && tab.id !== currentTab.id)
    if (closing.some((tab) => isWorkspaceTabDirty(tab.id))
      && !window.confirm('关闭其他标签？未保存的凭证修改将丢失。')) return
    closing.forEach((tab) => { cache.current.delete(tab.id); clearWorkspaceTabDirty(tab.id) })
    setTabs((current) => current.filter((tab) => !tab.closable || tab.id === currentTab.id))
  }
  const closeAll = () => {
    const closing = tabs.filter((tab) => tab.closable)
    if (closing.some((tab) => isWorkspaceTabDirty(tab.id))
      && !window.confirm('关闭全部标签？未保存的凭证修改将丢失。')) return
    closing.forEach((tab) => { cache.current.delete(tab.id); clearWorkspaceTabDirty(tab.id) })
    setTabs((current) => current.filter((tab) => !tab.closable))
    if (ledgerId) navigate(`/ledgers/${ledgerId}/overview`)
  }
  const handleLogout = async () => {
    Object.keys(localStorage).filter((key) => key.startsWith(`${TAB_STORAGE_PREFIX}${userKey}.`))
      .forEach((key) => localStorage.removeItem(key))
    signOut()
    if (isOidcConfigured()) await logoutOidc().catch(() => navigate('/login', { replace: true }))
    else navigate('/login', { replace: true })
  }

  const collapsedRail = menuCollapsed && !isMobile
  const showQuickEntry = ledgerId && !['home', 'vouchers', 'voucher-new'].includes(currentTabId || '')
  const currentStandard = standardLabel(ledgerProfile.data?.accountingStandardCode)

  return <WorkspaceTabsProvider value={{ closeTab: removeTab }}><AntApp>
    <a className="skip-link" href="#workspace-content">跳到主要内容</a>
    <Layout className="app-shell">
      <Sider
        breakpoint="lg"
        collapsedWidth={isMobile ? 0 : 64}
        collapsed={menuCollapsed}
        onBreakpoint={(broken) => {
          setIsMobile(broken)
          setMenuCollapsed(broken)
        }}
        onCollapse={setMenuCollapsed}
        trigger={null}
        theme="dark"
        width={192}
        id="main-navigation"
        className="main-sider"
      >
        <div className={`brand-mark${collapsedRail ? ' brand-mark-collapsed' : ''}`}>
          <span className="brand-icon"><BookOutlined /></span>
          {!collapsedRail && <div className="brand-text">
            <span className="brand-name">AI 财务</span>
            <span className="brand-sub">智能会计系统</span>
          </div>}
        </div>
        <div className="sider-menu-scroll">
          <Menu
            mode="inline"
            theme="dark"
            aria-label="主菜单"
            selectedKeys={[selectedKey]}
            openKeys={collapsedRail ? undefined : openKeys}
            onOpenChange={(keys) => setOpenKeys(keys)}
            items={ledgerId ? [
              { key: 'overview', icon: <DashboardOutlined />, label: '首页概览', onClick: () => go('overview') },
              { key: 'vouchers-group', icon: <EditOutlined />, label: '凭证管理', children: [
                { key: 'voucher-new', icon: <FileAddOutlined />, label: '录凭证', onClick: () => go('vouchers/new') },
                { key: 'vouchers', icon: <UnorderedListOutlined />, label: '查凭证', onClick: () => go('vouchers') },
              ] },
              { key: 'books-group', icon: <ReadOutlined />, label: '会计账簿', children: [
                { key: 'trial-balance', label: '科目余额表', onClick: () => go('books/trial-balance') },
                { key: 'general-ledger', label: '总账', onClick: () => go('books/general-ledger') },
                { key: 'sub-ledger', label: '明细账', onClick: () => go('books/sub-ledger') },
                { key: 'dimension-ledger', label: '辅助核算账', onClick: () => go('books/dimension-ledger') },
              ] },
              { key: 'reports-group', icon: <BarChartOutlined />, label: '财务报表', children: [
                { key: 'balance-sheet', label: '资产负债表', onClick: () => go('reports/balance-sheet') },
                { key: 'income-statement', label: '利润表', onClick: () => go('reports/income-statement') },
                ...(smeLedger ? [{ key: 'cash-flow', label: '现金流量表', onClick: () => go('reports/cash-flow') }] : []),
              ] },
              { type: 'divider' as const, style: { borderColor: 'rgba(148, 163, 184, 0.14)', margin: '8px 16px' } },
              { key: 'fixed-assets', icon: <DatabaseOutlined />, label: '固定资产', onClick: () => go('fixed-assets') },
              { key: 'documents', icon: <PaperClipOutlined />, label: '附件与提取', onClick: () => go('documents') },
              { key: 'accounts', icon: <ApartmentOutlined />, label: '会计科目', onClick: () => go('accounts') },
              { key: 'settings', icon: <SettingOutlined />, label: '账套设置', onClick: () => go('settings/periods') },
              { key: 'audit', icon: <SafetyCertificateOutlined />, label: '审计日志', onClick: () => go('audit') },
              ...(me.data?.displayName?.toLowerCase() === 'admin'
                ? [{ key: 'admin', icon: <TeamOutlined />, label: '平台管理', onClick: () => { navigate('/admin'); if (isMobile) setMenuCollapsed(true) } }]
                : []),
            ] : [
              { key: 'ledgers', icon: <AppstoreOutlined />, label: '全部账套', onClick: () => navigate('/ledgers') },
              ...(me.data?.displayName?.toLowerCase() === 'admin'
                ? [{ key: 'admin', icon: <TeamOutlined />, label: '平台管理', onClick: () => navigate('/admin') }]
                : []),
            ]}
          />
        </div>
        {ledgerId && <div className="sider-footer">
          <Tooltip title={collapsedRail ? '全部账套' : undefined} placement="right">
            <button
              type="button"
              className={`sider-ledgers-btn${collapsedRail ? ' sider-ledgers-btn-collapsed' : ''}`}
              onClick={() => { navigate('/ledgers'); if (isMobile) setMenuCollapsed(true) }}
            >
              <AppstoreOutlined />
              {!collapsedRail && <span>全部账套</span>}
            </button>
          </Tooltip>
        </div>}
      </Sider>
      <Layout className="workspace-layout">
        <Header className="app-header">
          <div className="app-header-context">
            <Button
              type="text"
              className="sider-collapse-trigger"
              aria-label={menuCollapsed ? '展开主菜单' : '收起主菜单'}
              aria-expanded={!menuCollapsed}
              aria-controls="main-navigation"
              icon={menuCollapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
              onClick={() => setMenuCollapsed((collapsed) => !collapsed)}
            />
            <Button
              type="text"
              className="mobile-menu-trigger"
              aria-label={menuCollapsed ? '展开主菜单' : '收起主菜单'}
              aria-expanded={!menuCollapsed}
              aria-controls="main-navigation"
              icon={<MenuOutlined />}
              onClick={() => setMenuCollapsed((collapsed) => !collapsed)}
            />
            <div className="ledger-context-pill">
              <span className="ledger-context-label">账套</span>
              <Select
                aria-label="选择账套"
                placeholder="选择账套"
                className="ledger-select"
                loading={ledgers.isLoading}
                value={ledgerId}
                options={(ledgers.data || []).map((ledger) => ({ label: ledger.name, value: ledger.id }))}
                onChange={(id) => navigate(`/ledgers/${id}/overview`)}
              />
              {currentStandard && <Tag className="ledger-standard-badge">
                {currentStandard}{ledgerProfile.data?.baseCurrency ? ` · ${ledgerProfile.data.baseCurrency}` : ''}
              </Tag>}
            </div>
          </div>
          <div className="app-header-actions">
            {showQuickEntry && <Button
              type="primary"
              className="header-quick-voucher"
              icon={<PlusOutlined />}
              onClick={() => go('vouchers/new')}
            >录凭证</Button>}
            {showQuickEntry && <span className="header-divider" aria-hidden="true" />}
            <Dropdown trigger={['click']} menu={{ items: [
              { key: 'logout', label: '退出', icon: <LogoutOutlined />, onClick: handleLogout },
            ] }}>
              <button type="button" className="app-header-user" aria-label="用户菜单">
                {me.isLoading ? <Spin size="small" /> : <Avatar size={28}>{(me.data?.displayName || '用').slice(0, 1).toUpperCase()}</Avatar>}
                <Typography.Text className="current-user">{me.data?.displayName || '当前用户'}</Typography.Text>
                <DownOutlined />
              </button>
            </Dropdown>
          </div>
        </Header>
        {ledgerId && <div className="workspace-tabs-bar">
          <Tabs
            type="editable-card"
            hideAdd
            activeKey={currentTab?.id}
            onChange={(key) => {
              const tab = tabs.find((item) => item.id === key)
              if (tab) navigate(tab.location)
            }}
            onEdit={(targetKey, action) => action === 'remove' && removeTab(String(targetKey))}
            items={tabs.map((tab) => ({
              key: tab.id,
              label: tab.id.startsWith('voucher-') && tab.id !== 'voucher-new'
                ? <VoucherTabTitle ledgerId={ledgerId} voucherId={tab.id.slice('voucher-'.length)} /> : tab.title,
              closable: tab.closable,
            }))}
          />
          <Dropdown menu={{ items: [
            { key: 'others', label: '关闭其他标签', onClick: closeOthers },
            { key: 'all', label: '关闭全部标签', onClick: closeAll },
          ] }}>
            <Button className="workspace-tabs-menu-btn" size="small" aria-label="标签关闭选项" icon={<DownOutlined />} />
          </Dropdown>
        </div>}
        <Content id="workspace-content" className="app-content">
          {!currentTab ? outlet : tabs.map((tab) => <div
            key={tab.id}
            hidden={tab.id !== currentTab.id}
            aria-hidden={tab.id !== currentTab.id}
            className="workspace-panel"
          >
            <Suspense fallback={<div className="route-loading" role="status"><Spin /></div>}>
              {cache.current.get(tab.id)}
            </Suspense>
          </div>)}
        </Content>
      </Layout>
    </Layout>
  </AntApp></WorkspaceTabsProvider>
}
