import { useState } from 'react'
import { Database, HardDrive, Layers3, Network, FileText, ChevronDown } from 'lucide-react'
import { date, useData } from '../../api/http'
import type { RagSettings } from '../../api/types'
import { State, ErrorText } from '../../ui/Common'
import { Badge, ms, PageTitle } from './Common'
import SettingsEditor, { settingsPath, type Settings } from './SettingsEditor'
import './system.css'

type Info = {
  build: {
    name: string
    version: string
    revision: string
    javaVersion: string
    startedAt: number
    buildTime?: string
  }
  docreader: { type: string; address: string }
  targetSchemaVersion: string
  database: { type: string; origin: string; credentialsConfigured: boolean }
  redis: { type: string; host: string; port: number; authenticationConfigured: boolean }
  messageQueue: { type: string; origins: string[] }
  storage: {
    type: string
    origin: string
    publicOrigin: string
    documentBucket: string
    assetBucket: string
    region: string
  }
}
type Health = {
  status: string
  checkedAt: number
  cached: boolean
  checks: {
    name: string
    status: string
    durationMs: number
    error: string
    details?: { ocr?: boolean; languages?: string[] }
  }[]
}
const services = {
  database: ['数据库', Database],
  redis: ['缓存', Layers3],
  messageQueue: ['消息队列', Network],
  storage: ['对象存储', HardDrive],
  docreader: ['文档解析', FileText],
} as const

function ServiceDetails({ v }: { v: Info }) {
  const limits = useData<RagSettings>('/rag/settings')
  const details: Record<string, string | number | undefined> = {
    应用版本: [v.build.name, v.build.version].filter(Boolean).join(' '),
    修订版本: v.build.revision,
    构建时间: date(v.build.buildTime),
    启动时间: date(v.build.startedAt),
    'Java 版本': v.build.javaVersion,
    目标数据库版本: v.targetSchemaVersion,
    数据库: [v.database.type, v.database.origin].join(' · '),
    数据库凭证: v.database.credentialsConfigured ? '已配置' : '未配置',
    缓存: v.redis.host + ':' + v.redis.port,
    缓存认证: v.redis.authenticationConfigured ? '已配置' : '未配置',
    消息队列: v.messageQueue.origins.join('、'),
    存储服务: v.storage.origin,
    'DocReader gRPC': v.docreader?.address,
    公开地址: v.storage.publicOrigin,
    存储区域: v.storage.region,
    文档桶: v.storage.documentBucket,
    资源桶: v.storage.assetBucket,
    单文件上限: limits.data && limits.data.upload.maxFileSize / 1048576 + ' MiB',
    请求上限: limits.data && limits.data.upload.maxRequestSize / 1048576 + ' MiB',
    索引向量维度: limits.data?.rag.default.dimension,
  }
  return (
    <div className="deployment">
      <State q={limits} />
      {Object.entries(details).map(([name, value]) => (
        <div key={name}>
          <small>{name}</small>
          <div>{value || '—'}</div>
        </div>
      ))}
    </div>
  )
}

export default function System() {
  const info = useData<Info>('/admin/system'),
    health = useData<Health>('/admin/system/health')
  const settings = useData<Settings>(settingsPath)
  const [expanded, expand] = useState(false)
  const h = health.data,
    v = info.data
  const reload = () => {
    info.refetch()
    health.refetch()
    settings.refetch()
  }
  return (
    <main className="page admin system-page">
      <PageTitle title="系统诊断" note="检查基础服务，管理模型和问答链路的运行参数。" refresh={reload}>
        {v && (
          <button onClick={() => expand(!expanded)} aria-expanded={expanded}>
            部署详情 <ChevronDown />
          </button>
        )}
      </PageTitle>
      <State q={info} />
      <State q={health} />
      {h && !health.error && (
        <>
          <div className="service-strip">
            {Object.entries(services).map(([name, [label, Icon]]) => {
              const check = h.checks.find((c) => c.name === name)
              return (
                <div key={name}>
                  <div className="row split">
                    <span className="row">
                      <Icon />
                      {label}
                    </span>
                    <Badge value={check?.status || 'CHECKING'} />
                  </div>
                  <small>
                    {v?.[name as keyof typeof services].type || '—'} ·{' '}
                    {check ? ms(check.durationMs) : '检查中'}
                    {name === 'docreader' && check?.status === 'UP' && (
                      <span className="ocr-status">
                        {check.details?.ocr
                          ? 'OCR · ' + check.details.languages?.filter((l) => l !== 'osd').join(' / ')
                          : 'OCR 未启用'}
                      </span>
                    )}
                  </small>
                  <ErrorText value={check?.error} />
                </div>
              )
            })}
          </div>
          <div className="row split health-caption">
            <div className="row">
              <Badge value={h.status} />
              <small>已检查服务连通性与解析格式，未调用模型推理</small>
            </div>
            <small>
              {h.cached ? '缓存结果' : '最近检查'} · {date(h.checkedAt)}
            </small>
          </div>
        </>
      )}
      {expanded && v && <ServiceDetails v={v} />}
      <State q={settings} />
      {settings.data && <SettingsEditor settings={settings.data} />}
    </main>
  )
}
