import { useState, type FormEvent } from 'react'
import { UserRound, LockKeyhole, ArrowRight, Eye, EyeOff } from 'lucide-react'
import { api, identify, message } from '../../api/http'
import { Brand, ErrorText } from '../../ui/Common'
import Landscape from './Landscape'
export default function Login({
  onLogin,
  management,
}: {
  onLogin: (token: string) => void
  management: boolean
}) {
  const [busy, set] = useState(false),
    [error, fail] = useState(''),
    [show, toggle] = useState(false)
  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const form = new FormData(e.currentTarget)
    set(true)
    fail('')
    try {
      const { token } = await api<{ token: string }>('/auth/login', 'POST', {
        username: String(form.get('username')).trim(),
        password: form.get('password'),
      })
      if (!token) throw Error('未获得登录凭证')
      identify(token)
      sessionStorage.setItem('documind.session', token)
      onLogin(token)
    } catch (e) {
      fail(message(e))
    } finally {
      set(false)
    }
  }
  return (
    <main className="login">
      <section className="cover">
        <Landscape />
        <Brand />
        <h1>
          {management ? (
            '管理中心'
          ) : (
            <>
              让每一次回答，
              <br />
              都有出处。
            </>
          )}
        </h1>
      </section>
      <section className="entry">
        <form onSubmit={submit}>
          <h1>欢迎回来</h1>
          <p>{management ? '使用管理员账号登录 DocuMind。' : '登录 DocuMind，进入你的工作区。'}</p>
          <label>
            用户名
            <span className="input">
              <UserRound />
              <input required autoComplete="username" name="username" placeholder="请输入用户名" />
            </span>
          </label>
          <label>
            密码
            <span className="input">
              <LockKeyhole />
              <input
                required
                name="password"
                type={show ? 'text' : 'password'}
                autoComplete="current-password"
                placeholder="请输入密码"
              />
              <button
                className="icon"
                type="button"
                aria-label={show ? '隐藏密码' : '显示密码'}
                onClick={() => toggle(!show)}
              >
                {show ? <EyeOff /> : <Eye />}
              </button>
            </span>
          </label>
          <ErrorText value={error} />
          <button className="primary" disabled={busy}>
            {busy ? '登录中…' : '登录'}
            <ArrowRight />
          </button>
        </form>
      </section>
    </main>
  )
}
