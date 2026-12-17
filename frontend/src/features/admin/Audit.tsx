import { useState } from 'react'
import { Search } from 'lucide-react'
import { date, enc, parse, send, useData } from '../../api/http'
import type { Page } from '../../api/types'
import { Action, Dialog, ErrorText, Pager, State } from '../../ui/Common'
import { Badge, Details, Identifier, PageTitle, useListParams } from './Common'
type Change = {
  id: string
  bizType: string
  bizId: string
  operationType: string
  actionDesc: string
  operatorName: string
  operatorId: string
  operatorRole: string
  success: boolean
  errorMessage: string
  createTime: string
  beforeSnapshot: string
  afterSnapshot: string
  changeDiff: string
  className: string
  methodName: string
}
const root = '/biz-change-logs'
const fields = {
  operatorName: '操作人',
  bizType: '业务类型',
  bizId: '业务 ID',
  operationType: '操作类型',
}
function ChangeView({ id, close }: { id: string; close: () => void }) {
  const q = useData<Change>(root + '/' + enc(id)),
    x = q.data
  return (
    <Dialog title="操作详情" close={close}>
      <State q={q} />
      {x && (
        <>
          <div className="row split">
            <strong>{x.actionDesc || x.operationType}</strong>
            <Badge value={x.success ? 'SUCCESS' : 'FAILED'} />
          </div>
          <p>
            {x.operatorName || x.operatorId || '系统'} · {date(x.createTime)}
          </p>
          <ErrorText value={x.errorMessage} />
          <dl>
            <dt>业务类型</dt>
            <dd>{x.bizType}</dd>
            <dt>业务 ID</dt>
            <dd>
              <Identifier value={x.bizId} />
            </dd>
            <dt>操作类型</dt>
            <dd>{x.operationType}</dd>
            <dt>方法</dt>
            <dd>
              {x.className} {x.methodName}
            </dd>
          </dl>
          {x.changeDiff && (
            <>
              <h3>变更内容</h3>
              <Details value={x.changeDiff} />
            </>
          )}
          {x.beforeSnapshot && (
            <details>
              <summary>变更前</summary>
              <Details value={x.beforeSnapshot} />
            </details>
          )}
          {x.afterSnapshot && (
            <details>
              <summary>变更后</summary>
              <Details value={x.afterSnapshot} />
            </details>
          )}
        </>
      )}
    </Dialog>
  )
}
export default function Audit({ size }: { size: number }) {
  const { page, p, query, change, reset, update } = useListParams(size)
  const filters = query([...Object.keys(fields), 'success'])
  const q = useData<Page<Change>>(root + '?' + filters)
  const policy = useData<{ enabled: boolean; days: number }>(root + '/policy')
  const [active, set] = useState('')
  async function download() {
    const params = new URLSearchParams(filters)
    params.delete('current')
    params.delete('size')
    const response = await send(root + '/export?' + params)
    if (!response.ok || !response.headers.get('content-type')?.includes('text/csv')) {
      await parse(response)
      throw Error('导出格式异常')
    }
    const a = document.createElement('a')
    a.href = URL.createObjectURL(await response.blob())
    a.download = 'audit-log-' + new Date().toISOString().slice(0, 10) + '.csv'
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1000)
  }
  return (
    <main className="page admin">
      <PageTitle
        title="操作审计"
        note={
          policy.data?.enabled
            ? '记录保留 ' + policy.data.days + ' 天，导出使用当前查询条件。'
            : '查询管理操作及变更记录。'
        }
        refresh={() => {
          q.refetch()
          policy.refetch()
        }}
      >
        <Action title="导出 CSV" run={download} />
      </PageTitle>
      <State q={policy} />
      <form
        className="toolbar row filters"
        key={p.toString()}
        onSubmit={(e) => {
          e.preventDefault()
          const form = new FormData(e.currentTarget)
          update(
            Object.fromEntries(
              [...Object.keys(fields), 'success'].map((k) => [k, String(form.get(k)).trim()]),
            ),
          )
        }}
      >
        {Object.entries(fields).map(([key, label]) => (
          <input
            key={key}
            aria-label={label}
            placeholder={label}
            name={key}
            defaultValue={p.get(key) || ''}
          />
        ))}
        <select name="success" aria-label="操作结果" defaultValue={p.get('success') || ''}>
          <option value="">全部结果</option>
          <option value="true">成功</option>
          <option value="false">失败</option>
        </select>
        <button className="primary">
          <Search />
          查询
        </button>
        <button
          type="button"
          onClick={(e) => {
            e.currentTarget.form?.reset()
            reset()
          }}
        >
          重置
        </button>
      </form>
      <State q={q} />
      {q.data && !q.error && (
        <>
          <div className="gridtable audits">
            <div className="tablehead">
              <span>操作 / 业务 ID</span>
              <span>业务类型</span>
              <span>操作人</span>
              <span>结果</span>
              <span>时间</span>
              <span>详情</span>
            </div>
            {q.data.records.map((x) => (
              <div key={x.id} className="record">
                <div>
                  {x.actionDesc || x.operationType}
                  <Identifier value={x.bizId} />
                </div>
                <span>{x.bizType}</span>
                <span>{x.operatorName || x.operatorId || '—'}</span>
                <Badge value={x.success ? 'SUCCESS' : 'FAILED'} />
                <small>{date(x.createTime)}</small>
                <button onClick={() => set(x.id)}>查看</button>
              </div>
            ))}
            {!q.data.records.length && <p className="empty">没有符合条件的操作记录。</p>}
          </div>
          <Pager page={page} size={size} total={q.data.total} set={change} />
        </>
      )}
      {active && <ChangeView id={active} close={() => set('')} />}
    </main>
  )
}
