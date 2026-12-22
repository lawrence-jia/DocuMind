import { useState, type FormEvent } from 'react'
import { api, message, refresh } from '../../api/http'
import type { User } from '../../api/types'
import { Action, ErrorText } from '../../ui/Common'

export function passwordProblem(password: string) {
  const length = Array.from(password).length
  return !password.trim() || length < 8 || length > 64 || new TextEncoder().encode(password).length > 72
    ? '密码需为 8 至 64 个字符，UTF-8 编码不超过 72 字节'
    : ''
}

export default function Account({ user }: { user: User }) {
  const fixedName = user.username.toLowerCase() === 'admin'
  const [busy, wait] = useState(false),
    [error, fail] = useState(''),
    [ok, success] = useState('')
  async function submit(e: FormEvent<HTMLFormElement>, path: string) {
    e.preventDefault()
    if (busy) return
    const form = e.currentTarget,
      data = new FormData(form)
    fail('')
    success('')
    if (path === 'password') {
      const issue = passwordProblem(String(data.get('newPassword') ?? ''))
      if (issue) return fail(issue)
    }
    const avatar = path === 'avatar'
    const file = data.get('file')
    if (avatar && (!(file instanceof File) || !file.size || file.size > 2 * 1024 * 1024))
      return fail('头像须为不超过 2 MiB 的 PNG 或 JPEG 图片')
    wait(true)
    try {
      await api(
        '/user/' + path,
        avatar ? 'POST' : 'PUT',
        avatar
          ? data
          : path === 'preferences'
            ? { theme: data.get('theme'), pageSize: Number(data.get('pageSize')) }
            : path === 'me'
              ? { username: String(data.get('username')).trim(), avatar: user.avatar }
              : Object.fromEntries(data),
      )
      if (path === 'password') {
        window.dispatchEvent(new Event('expired'))
        return
      }
      if (avatar) form.reset()
      await refresh('/user/me')
      success('已保存')
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <main className="page narrow">
      <h1>账户设置</h1>
      <div className="feedback">
        <ErrorText value={error} />
        {ok && <p role="status">{ok}</p>}
      </div>
      <section>
        <h2>个人资料</h2>
        <form onSubmit={(e) => submit(e, 'me')}>
          <label>
            用户名
            <input
              name="username"
              required
              maxLength={64}
              readOnly={fixedName}
              defaultValue={user.username}
            />
          </label>
          {fixedName ? (
            <small>默认管理员用户名不可修改</small>
          ) : (
            <button disabled={busy}>保存资料</button>
          )}
        </form>
        <form onSubmit={(e) => submit(e, 'avatar')}>
          <label>
            头像
            {user.avatar && /^https?:\/\//i.test(user.avatar) && (
              <span className="avatar">
                <img src={user.avatar} loading="lazy" referrerPolicy="no-referrer" alt="当前头像" />
              </span>
            )}
            <input name="file" required type="file" accept="image/jpeg,image/png" />
          </label>
          <div className="row">
            <button disabled={busy}>上传头像</button>
            <Action
              title="移除头像"
              confirm="恢复为默认头像？"
              run={async () => {
                await api('/user/avatar', 'DELETE')
                await refresh('/user/me')
              }}
            />
          </div>
        </form>
      </section>
      <section>
        <h2>阅读偏好</h2>
        <form onSubmit={(e) => submit(e, 'preferences')}>
          <div className="row">
            <label>
              外观
              <select name="theme" defaultValue={user.preferences?.theme}>
                <option value="system">跟随系统</option>
                <option value="light">浅色</option>
                <option value="dark">深色</option>
              </select>
            </label>
            <label>
              每页显示
              <select name="pageSize" defaultValue={user.preferences?.pageSize}>
                {[10, 20, 50].map((n) => (
                  <option key={n}>{n}</option>
                ))}
              </select>
            </label>
          </div>
          <button disabled={busy}>保存偏好</button>
        </form>
      </section>
      <section>
        <h2>修改密码</h2>
        <form onSubmit={(e) => submit(e, 'password')}>
          <label>
            当前密码
            <input required name="currentPassword" autoComplete="current-password" type="password" />
          </label>
          <label>
            新密码
            <input
              required
              name="newPassword"
              autoComplete="new-password"
              type="password"
              minLength={8}
            />
          </label>
          <small>修改成功后，所有已登录设备都需要重新登录。</small>
          <button disabled={busy}>修改密码</button>
        </form>
      </section>
    </main>
  )
}
