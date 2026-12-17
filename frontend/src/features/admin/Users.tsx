import { useState, type FormEvent } from 'react'
import { UserPlus, ShieldCheck, UserRound } from 'lucide-react'
import { api, date, enc, message, refresh, useData } from '../../api/http'
import type { Page, User } from '../../api/types'
import { State, ErrorText, Dialog, Pager, Action } from '../../ui/Common'
import { SearchBox } from '../knowledge/Knowledge'
import { Identifier, PageTitle, useListParams } from './Common'
interface Member {
  id: string
  username: string
  role: string
  createTime: string
  updateTime: string
}
function UserForm({
  member,
  close,
  saved,
}: {
  member: Member | null
  close: () => void
  saved: (note: string) => void
}) {
  const [busy, wait] = useState(false),
    [error, fail] = useState(''),
    [role, choose] = useState(member?.role || 'user')
  async function save(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const data = new FormData(e.currentTarget),
      username = String(data.get('username')).trim(),
      password = String(data.get('password') || '')
    if (!username) return fail('请输入用户名')
    if (password !== String(data.get('repeat') || '')) return fail('两次输入的密码不一致')
    if (
      password &&
      ([...password].length < 8 ||
        [...password].length > 64 ||
        new TextEncoder().encode(password).length > 72)
    )
      return fail('密码需为 8 至 64 个字符，UTF-8 编码不超过 72 字节')
    const changes = {
      ...(username !== member?.username && { username }),
      ...(role !== member?.role && { role }),
      ...(password && { password }),
    }
    if (!Object.keys(changes).length) return fail('没有需要保存的更改')
    if (
      role === 'admin' &&
      role !== member?.role &&
      !confirm('授予「' + username + '」管理员权限？该账号将能管理人员、知识库和查看问答链路。')
    )
      return
    if (
      member &&
      (password || role !== member.role) &&
      !confirm('将使「' + member.username + '」的现有登录失效。确认继续？')
    )
      return
    wait(true)
    fail('')
    try {
      await api(member ? '/users/' + enc(member.id) : '/users', member ? 'PUT' : 'POST', changes)
      saved('已' + (member ? '更新' : '创建') + '账号「' + username + '」')
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <Dialog title={member ? '编辑用户' : '新建用户'} close={() => !busy && close()}>
      {member && <Identifier value={member.id} />}
      <form onSubmit={save}>
        <label>
          用户名
          <input
            name="username"
            autoComplete="off"
            required
            maxLength={64}
            defaultValue={member?.username}
          />
        </label>
        <label>
          账号角色
          <select value={role} onChange={(e) => choose(e.target.value)}>
            <option value="user">普通用户</option>
            <option value="admin">管理员</option>
          </select>
        </label>
        <small>
          {role === 'admin'
            ? '可访问管理中心、所有问答链路和用户资料。'
            : '仅访问问答工作区和本人账户设置。'}
        </small>
        <label>
          {member ? '重置密码（留空保留原密码）' : '登录密码'}
          <input
            type="password"
            autoComplete="new-password"
            name="password"
            required={!member}
            placeholder="8 至 64 个字符"
          />
        </label>
        <label>
          确认密码
          <input type="password" autoComplete="new-password" name="repeat" required={!member} />
        </label>
        <ErrorText value={error} />
        <div className="row end">
          <button type="button" disabled={busy} onClick={close}>
            取消
          </button>
          <button className="primary" disabled={busy}>
            {busy ? '提交中…' : member ? '保存修改' : '创建账号'}
          </button>
        </div>
      </form>
    </Dialog>
  )
}
export default function Users({ user, size }: { user: User; size: number }) {
  const list = useListParams(size)
  const q = useData<Page<Member>>('/users?' + list.query(['keyword']))
  const [member, select] = useState<Member | null>(),
    [notice, say] = useState('')
  const keyword = list.p.get('keyword') || ''
  function saved(note: string) {
    if (member === null || (q.data?.records.length === 1 && note.startsWith('已删除'))) list.reset()
    select(undefined)
    say(note)
    refresh('/users?')
    refresh('/biz-change-logs')
    refresh('/admin/dashboard')
  }
  return (
    <main className="page admin">
      <PageTitle title="用户管理" note="管理登录账号、角色和密码。" refresh={q.refetch}>
        <button className="primary" onClick={() => select(null)}>
          <UserPlus />
          新建用户
        </button>
      </PageTitle>
      <div className="toolbar row split">
        <SearchBox
          keyword={keyword}
          change={(_, keyword) => {
            say('')
            list.update({ keyword })
          }}
          hint="搜索用户名"
        />
        {keyword && <button onClick={list.reset}>清除筛选</button>}
      </div>
      {notice && (
        <p role="status" className="notice">
          {notice}
        </p>
      )}
      <State q={q} />
      {q.data && !q.error && (
        <>
          <div className="gridtable members">
            <div className="tablehead">
              <span>用户名 / ID</span>
              <span>角色</span>
              <span>创建时间</span>
              <span>最近更新</span>
              <span>操作</span>
            </div>
            {q.data.records.map((m) => (
              <div className="record" key={m.id}>
                <div className="identity">
                  {m.role === 'admin' ? <ShieldCheck /> : <UserRound />}
                  <div>
                    <strong>{m.username}</strong>
                    {user.userId === m.id && <small> · 本人</small>}
                    <Identifier value={m.id} />
                  </div>
                </div>
                <div>{m.role === 'admin' ? '管理员' : '普通用户'}</div>
                <small>
                  <span className="mobile-label">创建 </span>
                  {date(m.createTime)}
                </small>
                <small>
                  <span className="mobile-label">更新 </span>
                  {date(m.updateTime)}
                </small>
                {m.username.toLowerCase() === 'admin' ? (
                  <small>系统保留</small>
                ) : user.userId === m.id ? (
                  <small>在账户设置中修改</small>
                ) : (
                  <div className="row operations">
                    <button onClick={() => select(m)}>编辑</button>
                    <Action
                      danger
                      title="删除"
                      confirm={
                        '删除账号「' + m.username + '」并注销其现有登录？该用户名将无法重新注册。'
                      }
                      run={async () => {
                        await api('/users/' + enc(m.id), 'DELETE')
                        saved('已删除账号「' + m.username + '」')
                      }}
                    />
                  </div>
                )}
              </div>
            ))}
            {!q.data.records.length && <p className="empty">没有匹配的用户。</p>}
          </div>
          <Pager total={q.data.total} size={size} page={list.page} set={list.change} />
        </>
      )}
      {member !== undefined && (
        <UserForm member={member} close={() => select(undefined)} saved={saved} />
      )}
    </main>
  )
}
