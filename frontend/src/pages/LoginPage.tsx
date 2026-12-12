import { Alert, Button, Card, Form, Input, Space, Typography } from 'antd'
import {
  BookOutlined, LoginOutlined, UserOutlined,
} from '@ant-design/icons'
import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { ApiError, apiData, apiHeaders, openApiClient } from '../api/client'
import { createLocalSession, isLocalAuthEnabled, isOidcConfigured, startOidcLogin } from '../auth/session'
import { useAuth } from '../auth/AuthProvider'

export function LoginPage() {
  const navigate = useNavigate()
  const { signIn } = useAuth()
  const [error, setError] = useState<string>()
  const [submitting, setSubmitting] = useState(false)
  const localEnabled = isLocalAuthEnabled()

  const submitLocal = async ({ username }: { username: string }) => {
    setError(undefined)
    setSubmitting(true)
    const session = createLocalSession(username)
    try {
      const user = await apiData(openApiClient.GET('/v1/me', { headers: apiHeaders(session) }))
      signIn({ ...session, localUserId: user.id })
      navigate('/ledgers', { replace: true })
    } catch (cause) {
      setError(cause instanceof ApiError && cause.problem.code === 'UNKNOWN_LOCAL_USER'
        ? '用户不存在，请确认用户名。'
        : cause instanceof ApiError && cause.status === 401
        ? '后端未开启本地登录，请设置 LOCAL_USER_HEADER_ENABLED=true 并重启后端。'
        : '无法连接后端，请确认后端已在 8080 端口启动。')
    } finally {
      setSubmitting(false)
    }
  }

  const loginOidc = async () => { try { await startOidcLogin() } catch { setError('无法打开身份认证服务，请检查 OIDC 配置。') } }

  return <main className="login-page">
    <section className="login-auth-pane">
      <Card className="login-card">
        <Space direction="vertical" size={22} className="login-content">
          <header className="login-heading">
            <span className="brand-icon"><BookOutlined /></span>
            <div>
              <Typography.Title level={1}>AI 财务系统</Typography.Title>
              <Typography.Text type="secondary">登录财务工作台</Typography.Text>
            </div>
          </header>

          {error && <Alert role="alert" type="error" showIcon message={error} />}

          {isOidcConfigured() && <Button type="primary" size="large" block icon={<LoginOutlined />} onClick={loginOidc}>使用企业账号登录</Button>}

          {localEnabled && <Form layout="vertical" initialValues={{ username: 'admin' }} onFinish={submitLocal}>
            <Typography.Title level={2}>本地开发登录</Typography.Title>
            <Form.Item name="username" label="用户名" rules={[
              { required: true, message: '请输入用户名' },
              { pattern: /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/, message: '用户名只能包含字母、数字、点、下划线和短横线' },
            ]}>
              <Input size="large" prefix={<UserOutlined style={{ color: '#94a3b8' }} />} placeholder="输入本地开发用户名，如 admin" autoComplete="username" maxLength={64} />
            </Form.Item>
            <Button
              className="login-submit-btn"
              type={isOidcConfigured() ? 'default' : 'primary'}
              htmlType="submit"
              block
              loading={submitting}
            >进入本地工作台</Button>
          </Form>}

          {!isOidcConfigured() && !localEnabled && <Alert type="warning" showIcon message="未配置登录方式" description="请配置 OIDC，或仅在本地开发环境开启本地登录。" />}

          <footer className="login-footer">
            <Typography.Text type="secondary">{localEnabled ? '本地开发环境已开启免密登录。' : '请使用企业账号登录。'}</Typography.Text>
          </footer>
        </Space>
      </Card>
    </section>
  </main>
}
