const actions: Record<string, string> = {
  STANDARD: '标准检索',
  QUICK: '快速召回',
  EXPAND: '扩大召回',
  PLAN_SEARCH: '规划补查',
  SEARCH: '工具检索',
  READ: '阅读证据',
  FINISH: '选定证据',
  REVALIDATE: '原文复核',
}

const reasons: Record<string, string> = {
  SUFFICIENT: '证据充分',
  AGENT_FINISH: '智能体结束检索',
  FIXED_QUERIES: '固定检索词',
  JEV_DISABLED: '未启用证据判定',
  JEV_UNAVAILABLE: '证据判定服务不可用',
  AGENT_DISABLED: '未启用工具循环',
  TOOLS_DISABLED: '工具不可用',
  FOLLOW_UP_DISABLED: '未启用补查',
  LOAD_LIMIT: '资源压力过高',
  RECALL_UNAVAILABLE: '补充检索不可用，保留已验证的证据',
  OVERLAP_PLATEAU: '本轮证据与上一轮高度重合',
  NO_PROGRESS: '连续两次补查没有新证据',
  NO_NEW_HANDLES: '没有可继续阅读的片段',
  NO_NEW_QUERIES: '没有新的检索词',
  STEP_LIMIT: '达到工具步数上限',
  INPUT_LIMIT: '达到输入上限',
  INVALID_ACTION: '规划结果无效',
  PLANNER_UNAVAILABLE: '规划服务不可用',
  SOURCE_CHANGED: '原文版本已变化',
}

export const quality = {
  SUFFICIENT: '证据充分',
  PARTIAL: '证据不足',
  EMPTY: '未命中',
  UNCHECKED: '未判定充分性',
}

export type RetrievalPath = {
  rounds?: {
    action: string
    quality: keyof typeof quality
    ranking: string
    stages: string[]
    assessment: string
    degraded: boolean
    queries: string[]
    missing: string[]
    added: string[]
    dropped: string[]
    selected: string[]
    read: string[]
  }[]
  stopReason?: string
}

export function RetrievalRounds({ rounds, stopReason }: RetrievalPath) {
  if (!rounds?.length) return null
  return (
    <section>
      <h3>检索步骤 · {rounds.length}</h3>
      {rounds.map((r, index) => (
        <details key={index}>
          <summary>
            {index + 1}. {actions[r.action] || r.action} · {quality[r.quality]} · 保留 {r.selected.length} 条
          </summary>
          {r.ranking && <p>排序方式 · {r.ranking}</p>}
          {r.assessment && (
            <p>
              证据判定 ·{' '}
              {r.assessment === 'STATISTICAL'
                ? '统计放行'
                : r.assessment === 'CACHED'
                  ? '复用上次判定'
                  : r.assessment}
            </p>
          )}
          {r.degraded && <p>部分检索通道不可用</p>}
          {[
            ['缺失信息', r.missing],
            ['检索词', r.queries],
            ['候选阶段', r.stages],
            ['阅读片段', r.read],
            ['新增片段', r.added],
            ['移除片段', r.dropped],
            ['保留片段', r.selected],
          ].map(([label, items]) =>
            Array.isArray(items) && items.length > 0 ? (
              <p key={String(label)}>
                {label} · {items.join('、')}
              </p>
            ) : null,
          )}
        </details>
      ))}
      {stopReason && <p>停止原因 · {reasons[stopReason] || stopReason}</p>}
    </section>
  )
}

export function RecordedRounds({ data }: { data: string }) {
  if (!data) return null
  try {
    const path: RetrievalPath = JSON.parse(data)
    return Array.isArray(path?.rounds) ? <RetrievalRounds {...path} /> : null
  } catch {
    return null
  }
}
