import { useEffect, useState } from 'react'
import { Check, ChevronRight, RotateCcw, Search, X, SlidersHorizontal, LockKeyhole } from 'lucide-react'
import { api, cache, message, refresh } from '../../api/http'
import { Dialog, ErrorText } from '../../ui/Common'

export const settingsPath = '/admin/system/settings'
type Value = string | number | boolean
type Change = Value | null
type Item = {
  key: string
  section: string
  group: string
  label: string
  kind: 'text' | 'integer' | 'decimal' | 'secret' | 'select' | 'boolean' | 'readonly'
  value: Value
  active: Value
  base: Value
  choices: string[]
  min?: number
  max?: number
  overridden: boolean
  pending: boolean
}
export type Settings = {
  revision: string
  managed: boolean
  applying: boolean
  rolledBack: boolean
  items: Item[]
}
type Command = 'apply' | 'discard' | 'save'
const notes: Record<string, string> = {
  'JEV 证据判定': '判断召回内容能否支撑回答。推理强度仅用于 openai-chat 协议。',
  'JEV 合批': '仅适用于 systemone。隔离域留空时按用户隔离，指定相同域会合并不同用户的请求。',
  向量模型: '已有索引依赖当前模型和维度，切换模型需要重建向量索引。',
  向量批处理: 'USER 按用户隔离。SHARED 允许多个用户共享合批，仅适合可信的单租户环境。',
  资源限流: '共享并发池时，JEV 和向量请求使用对话模型的并发上限。',
  生成与兜底: '严格模式只依据知识库，混合模式会标注补充知识，开放模式允许直接生成。',
  上传与解析: '单文件和单次请求还受部署中的上传限制约束。',
  对话模型: '模型标识用于业务引用。更换上游时请修改模型名称和服务地址，视觉模型需要支持图片。',
  反馈召回: '选择检索时启用的反馈通道，全部关闭时沿用原始排序。',
  链路写入: '异步写入可以合并多条记录，队列容量不能小于写入批量。',
  重排模型: '重排服务需要先部署并启用候选模型。',
}
const choices: Record<string, string> = {
  FIXED: '固定文案',
  MODEL: '模型回答',
  STRICT: '严格溯源',
  HYBRID_LABELED: '混合并标注',
  OPEN: '开放回答',
  USER: '按用户隔离',
  SHARED: '共享批次',
}
function display(item: Item, value: Value) {
  if (item.key.endsWith('.apiKey')) return value ? '已配置' : '未配置'
  if (typeof value === 'boolean') return value ? '开启' : '关闭'
  return choices[String(value)] || String(value) || '未指定'
}
const clean = (text: string) => text.toLowerCase().replace(/[\s._-]/g, '')
function matches(i: Item, term: string) {
  return clean(
    [i.label, i.key, i.group, i.section, i.kind === 'secret' ? '' : i.value].join(' '),
  ).includes(clean(term))
}
function Field({ item: i, change, edit }: { item: Item; change?: Change; edit: (v?: Change) => void }) {
  const secret = i.kind === 'secret',
    fixed = i.kind === 'readonly',
    numeric = i.kind === 'integer' || i.kind === 'decimal'
  const value = change === null ? i.base : (change ?? i.value)
  const changed = change !== undefined
  const id = 'setting-' + i.key
  const clear = secret && change === ''
  const full = i.key.endsWith('.url') || i.key.endsWith('fallbackFixedMessage') || secret
  return (
    <div className={'setting-field' + (full ? ' wide' : '') + (changed || i.pending ? ' modified' : '')}>
      <div className="row split setting-label">
        <label htmlFor={id}>
          {i.label}
          {fixed && <LockKeyhole aria-label="只读" />}
        </label>
        {changed ? (
          <button className="text-control" onClick={() => edit()}>
            撤销
          </button>
        ) : i.overridden ? (
          <button
            className="text-control"
            title={'恢复部署值 · ' + display(i, i.base)}
            onClick={() => edit(null)}
          >
            <RotateCcw />
            恢复默认
          </button>
        ) : null}
      </div>
      {fixed ? (
        <output id={id}>{display(i, value)}</output>
      ) : i.kind === 'boolean' ? (
        <button
          id={id}
          className="toggle-line"
          role="switch"
          aria-checked={Boolean(value)}
          onClick={() => edit(!value)}
        >
          <span aria-hidden="true" />
          {display(i, value)}
        </button>
      ) : i.kind === 'select' ? (
        <select id={id} value={String(value)} onChange={(e) => edit(e.target.value)}>
          {[...new Set([...i.choices, String(value)])].map((c) => (
            <option key={c} value={c}>
              {display(i, c)}
            </option>
          ))}
        </select>
      ) : secret ? (
        <div className="row secret-input">
          <input
            id={id}
            type="password"
            autoComplete="new-password"
            maxLength={4096}
            placeholder={clear ? '应用后清空密钥' : display(i, value) + ' · 输入新密钥替换'}
            value={typeof change === 'string' ? change : ''}
            onChange={(e) => edit(e.target.value || undefined)}
          />
          {i.value && !changed && (
            <button onClick={() => edit('')} className="text-control">
              清空密钥
            </button>
          )}
        </div>
      ) : (
        <input
          id={id}
          type={numeric ? 'number' : 'text'}
          min={i.min}
          max={i.max}
          step={i.kind === 'integer' ? 1 : 'any'}
          value={String(value)}
          autoComplete="off"
          maxLength={4096}
          onChange={(e) =>
            edit(numeric && e.target.value !== '' ? e.target.valueAsNumber : e.target.value)
          }
        />
      )}
      <div className="row split field-hint">
        <small title={i.key}>{i.key}</small>
        {numeric && (
          <small>
            {i.min} – {i.max}
          </small>
        )}
      </div>
      {i.key.endsWith('.url') && !fixed && (
        <small className="origin-note">
          可直接修改路径。切换来源需先在部署中放行，并替换或清空密钥。
        </small>
      )}
      {(i.pending || changed) && (
        <small className="setting-note">
          {changed ? (change === null ? '将恢复默认' : '未保存') : '待应用'} · 运行中{' '}
          {display(i, i.active)}
        </small>
      )}
    </div>
  )
}

export default function SettingsEditor({ settings: s }: { settings: Settings }) {
  const [section, setSection] = useState('模型'),
    [group, setGroup] = useState(''),
    [search, find] = useState('')
  const [changes, setChanges] = useState<Record<string, Change>>({})
  const [version, setVersion] = useState(''),
    [busy, setBusy] = useState(false),
    [error, fail] = useState(''),
    [notice, notify] = useState('')
  const [confirm, ask] = useState<Command | null>(null)
  const edited = s.items.filter((i) => changes[i.key] !== undefined)
  const pending = s.items.filter((i) => i.pending)
  const dirty = edited.length > 0,
    stale = dirty && version !== s.revision
  const disabled = busy || s.applying || !s.managed
  const sections = [...new Set(s.items.map((i) => i.section))]
  const items = s.items.filter((i) => (search.trim() ? matches(i, search) : i.section === section))
  const groups = [...new Set(items.map((i) => i.group))]
  const current = groups.includes(group) ? group : groups[0]
  const visible = items.filter((i) => i.group === current)
  const invalid = edited.find((i) => {
    const v = changes[i.key]
    if (v === null || i.min == null || i.max == null) return false
    return (
      typeof v !== 'number' ||
      !Number.isFinite(v) ||
      v < i.min ||
      v > i.max ||
      (i.kind === 'integer' && !Number.isInteger(v))
    )
  })
  function edit(i: Item, change?: Change) {
    if (!dirty) setVersion(s.revision)
    const next = { ...changes }
    if (change === undefined || change === i.value) delete next[i.key]
    else next[i.key] = change
    setChanges(next)
    fail('')
    notify('')
  }
  function reset() {
    setChanges({})
    fail('')
    notify('')
  }
  useEffect(() => {
    if (!dirty) return
    function warn(event: BeforeUnloadEvent) {
      event.preventDefault()
      event.returnValue = true
    }
    window.addEventListener('beforeunload', warn)
    return () => window.removeEventListener('beforeunload', warn)
  }, [dirty])
  useEffect(() => {
    if (!s.applying) return
    let stopped = false
    let timer: number
    const end = Date.now() + 200000
    async function poll() {
      try {
        const view = await api<Settings>(settingsPath)
        if (stopped) return
        if (!view.applying) {
          cache.setQueryData([settingsPath], view)
          notify(view.rolledBack ? '' : '配置已应用，服务已恢复。')
          refresh('/admin/system')
          refresh('/rag/settings')
          return
        }
      } catch {
        /* The JVM is unavailable during restart. */
      }
      if (stopped) return
      if (Date.now() > end) {
        fail('未能确认服务状态，请检查部署日志后刷新。')
        return
      }
      timer = window.setTimeout(poll, 2000)
    }
    timer = window.setTimeout(poll, 2000)
    return () => {
      stopped = true
      window.clearTimeout(timer)
    }
  }, [s.applying])
  async function run(command: Command) {
    ask(null)
    setBusy(true)
    fail('')
    notify('')
    try {
      const result =
        command === 'save'
          ? await api<Settings>(settingsPath, 'PUT', { revision: version, changes })
          : await api<Settings>(settingsPath + '/' + command, 'POST', { revision: s.revision })
      cache.setQueryData([settingsPath], result)
      reset()
      if (command === 'save')
        notify(result.items.some((i) => i.pending) ? '已保存草稿，应用后生效。' : '已恢复运行配置。')
      if (command === 'discard') notify('已撤回草稿。')
    } catch (e) {
      fail(message(e))
      if (message(e).includes('配置已更新')) refresh(settingsPath)
    } finally {
      setBusy(false)
    }
  }
  const affected = confirm === 'save' ? edited : pending
  return (
    <div className="settings-editor">
      <div className="row split settings-heading">
        <div className="row">
          <h2>运行配置</h2>
          <small className="config-status">
            {s.applying ? (
              '正在应用'
            ) : dirty ? (
              edited.length + ' 项未保存'
            ) : pending.length ? (
              pending.length + ' 项待应用'
            ) : (
              <>
                <Check />
                已生效
              </>
            )}
          </small>
        </div>
        <div className="row">
          {dirty ? (
            <button onClick={reset} disabled={busy}>
              放弃修改
            </button>
          ) : (
            pending.length > 0 && (
              <button onClick={() => ask('discard')} disabled={disabled}>
                撤回草稿
              </button>
            )
          )}
          <button disabled={disabled || !dirty || stale || !!invalid} onClick={() => ask('save')}>
            保存草稿
          </button>
          <button
            className="primary"
            disabled={disabled || dirty || !pending.length}
            onClick={() => ask('apply')}
          >
            应用配置
          </button>
        </div>
      </div>
      {!s.managed && <p>当前为只读模式。请使用部署脚本启动后端以管理配置。</p>}
      {s.applying && <p role="status">正在重启后端并检查服务状态，请稍候…</p>}
      {s.rolledBack && (
        <ErrorText value="上次应用失败，已恢复原配置。请检查服务日志并修改或撤回草稿。" />
      )}
      {notice && (
        <p className="notice" role="status">
          {notice}
        </p>
      )}
      <ErrorText
        value={
          stale
            ? '配置已被更新，请放弃本地修改后重新编辑。'
            : invalid
              ? invalid.label +
                ' 的值应在 ' +
                invalid.min +
                ' 至 ' +
                invalid.max +
                ' 之间' +
                (invalid.kind === 'integer' ? '，且为整数' : '')
              : error
        }
      />
      <div className="row split config-nav">
        <div className="row tabs">
          {sections.map((t) => (
            <button
              key={t}
              aria-pressed={!search && t === section}
              onClick={() => {
                setSection(t)
                setGroup('')
                find('')
              }}
            >
              {t}
            </button>
          ))}
        </div>
        <div className="input">
          <Search />
          <input
            type="search"
            aria-label="搜索配置"
            placeholder="搜索配置名或参数"
            value={search}
            onChange={(e) => {
              find(e.target.value)
              setGroup('')
            }}
          />
          {search && (
            <button className="icon" aria-label="清除搜索" onClick={() => find('')}>
              <X />
            </button>
          )}
        </div>
      </div>
      {!current ? (
        <p className="empty">没有匹配的配置，请尝试其他关键词。</p>
      ) : (
        <div className="config-body">
          <nav aria-label="配置分组">
            {groups.map((g) => (
              <button key={g} aria-pressed={g === current} onClick={() => setGroup(g)}>
                <span>{g}</span>
                {items.some((i) => i.group === g && (i.pending || changes[i.key] !== undefined)) && (
                  <i aria-label="有修改" />
                )}
                <ChevronRight />
              </button>
            ))}
          </nav>
          <div className="config-card">
            <div className="row split">
              <h3>{current}</h3>
              <small className="row">
                <SlidersHorizontal />
                {visible.length} 项
              </small>
            </div>
            {notes[current] && <p>{notes[current]}</p>}
            <fieldset disabled={disabled || stale} className="setting-fields" key={current}>
              {visible.map((i) => (
                <Field key={i.key} item={i} change={changes[i.key]} edit={(v) => edit(i, v)} />
              ))}
            </fieldset>
          </div>
        </div>
      )}
      {confirm && (
        <Dialog
          title={
            confirm === 'save'
              ? '保存配置草稿'
              : confirm === 'discard'
                ? '撤回待应用的配置'
                : '应用配置并重启后端'
          }
          close={() => ask(null)}
        >
          <p>
            {confirm === 'save'
              ? '草稿由管理员共享，保存后不会影响正在运行的服务。'
              : confirm === 'discard'
                ? '以下修改将被丢弃，服务继续使用当前配置。'
                : '后端将短暂离线，进行中的问答和上传可能中断。若启动失败，系统会自动回退。'}
          </p>
          <div className="change-review">
            {affected.map((i) => {
              const v = changes[i.key]
              const next =
                confirm === 'discard'
                  ? i.active
                  : confirm === 'apply'
                    ? i.value
                    : v === null
                      ? i.base
                      : v
              return (
                <div key={i.key}>
                  <small>
                    {i.group} / {i.label}
                  </small>
                  <div>
                    {i.kind === 'secret'
                      ? confirm === 'discard'
                        ? '撤回密钥变更'
                        : next
                          ? '更新密钥'
                          : '清空密钥'
                      : display(i, confirm === 'apply' ? i.active : i.value) + ' → ' + display(i, next)}
                  </div>
                </div>
              )
            })}
          </div>
          <div className="row end">
            <button onClick={() => ask(null)}>取消</button>
            <button
              className="primary"
              disabled={disabled || (confirm === 'save' && (stale || !!invalid))}
              onClick={() => run(confirm)}
            >
              {confirm === 'save' ? '确认保存' : confirm === 'discard' ? '确认撤回' : '确认应用并重启'}
            </button>
          </div>
        </Dialog>
      )}
    </div>
  )
}
