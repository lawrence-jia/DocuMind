import { useState, type FormEvent } from 'react'
import { Plus } from 'lucide-react'
import { api, enc, message, refresh, useData } from '../../api/http'
import type { Page } from '../../api/types'
import { Action, Dialog, ErrorText, Pager, State } from '../../ui/Common'
import { SearchBox } from '../knowledge/Knowledge'
import { PageTitle, useListParams } from './Common'
interface Mapping {
  id: string
  sourceTerm: string
  targetTerm: string
  priority: number
  enabled: boolean
  remark: string
}
const root = '/mappings'
export default function Mappings({ size }: { size: number }) {
  const { page, p, query, update, reset, change } = useListParams(size)
  const [editing, set] = useState<Mapping | null>(),
    [busy, wait] = useState(false),
    [error, fail] = useState('')
  const q = useData<Page<Mapping>>(root + '?' + query(['keyword']))
  const keyword = p.get('keyword') || ''
  function edit(x: Mapping | null) {
    fail('')
    set(x)
  }
  function reload() {
    refresh(root)
    refresh('/biz-change-logs')
  }
  async function save(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const data = new FormData(e.currentTarget)
    const term = (k: string) => String(data.get(k)).trim()
    const body = {
      sourceTerm: term('sourceTerm'),
      targetTerm: term('targetTerm'),
      priority: Number(data.get('priority')),
      remark: term('remark'),
      matchType: 1,
      enabled: data.has('enabled'),
    }
    if (!body.sourceTerm || !body.targetTerm) return fail('请填写原词和目标词')
    if ([body.sourceTerm, body.targetTerm].some((s) => Array.from(s).length > 128))
      return fail('原词和目标词各不能超过 128 个字符')
    if (Array.from(body.remark).length > 255) return fail('备注不能超过 255 个字符')
    wait(true)
    fail('')
    try {
      await api(editing ? root + '/' + enc(editing.id) : root, editing ? 'PUT' : 'POST', body)
      if (!editing) reset()
      set(undefined)
      reload()
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <main className="page admin">
      <PageTitle title="术语映射" note="按字面子串匹配查询中的术语。" refresh={q.refetch}>
        <button className="primary" onClick={() => edit(null)}>
          <Plus />
          新建映射
        </button>
      </PageTitle>
      <div className="toolbar row split">
        <SearchBox keyword={keyword} change={(_, keyword) => update({ keyword })} hint="搜索映射词" />
        {keyword && <button onClick={reset}>清除筛选</button>}
      </div>
      <State q={q} />
      {q.data && !q.error && (
        <>
          <div className="gridtable mappings">
            <div className="tablehead">
              <span>原词</span>
              <span>目标词</span>
              <span>优先级</span>
              <span>状态</span>
              <span>备注</span>
              <span>操作</span>
            </div>
            {q.data.records.map((m) => (
              <div key={m.id} className="record">
                <strong>{m.sourceTerm}</strong>
                <span>
                  <small className="mobile-label">映射至 </small>
                  {m.targetTerm}
                </span>
                <span>
                  <small className="mobile-label">优先级 </small>
                  {m.priority}
                </span>
                <span>{m.enabled ? '启用' : '停用'}</span>
                <small>{m.remark || '—'}</small>
                <div className="row operations">
                  <button onClick={() => edit(m)}>编辑</button>
                  <Action
                    danger
                    title="删除"
                    confirm={'删除「' + m.sourceTerm + '」到「' + m.targetTerm + '」的映射？'}
                    run={async () => {
                      await api(root + '/' + enc(m.id), 'DELETE')
                      if (q.data?.records.length === 1 && page > 1) change(page - 1)
                      reload()
                    }}
                  />
                </div>
              </div>
            ))}
            {!q.data.records.length && <p className="empty">未找到映射规则。</p>}
          </div>
          <Pager page={page} set={change} size={size} total={q.data.total} />
        </>
      )}
      {editing !== undefined && (
        <Dialog title={editing ? '编辑映射' : '新建映射'} close={() => !busy && set(undefined)}>
          <form onSubmit={save}>
            <label>
              原词
              <input name="sourceTerm" required defaultValue={editing?.sourceTerm} />
            </label>
            <label>
              目标词
              <input name="targetTerm" required defaultValue={editing?.targetTerm} />
            </label>
            <label>
              优先级
              <input
                name="priority"
                required
                type="number"
                min={0}
                max={100000}
                defaultValue={editing?.priority ?? 0}
              />
            </label>
            <label>
              备注
              <input name="remark" defaultValue={editing?.remark} />
            </label>
            <label className="check">
              <input type="checkbox" name="enabled" defaultChecked={editing?.enabled ?? true} />
              启用规则
            </label>
            <ErrorText value={error} />
            <div className="row end">
              <button disabled={busy} className="primary">
                保存映射
              </button>
            </div>
          </form>
        </Dialog>
      )}
    </main>
  )
}
