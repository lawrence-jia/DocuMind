import { useMemo, useState, type ReactNode } from 'react'
import Markdown, { type Components } from 'react-markdown'
import gfm from 'remark-gfm'
import { FileText, BookOpen } from 'lucide-react'
import type { Source } from '../../api/types'
import { enc } from '../../api/http'
import { Dialog, Resource } from '../../ui/Common'
function Evidence({ source, close }: { source: Source; close: () => void }) {
  const locators = source.fileType === 'pdf'
    ? (source.sourceLocators ?? []).filter(
        ({ page, source_hash }) => page != null && Number.isInteger(page) && page > 0 && source_hash?.trim(),
      )
    : []
  const [index, set] = useState(0),
    location = locators[index]
  return (
    <Dialog title="核对来源" side close={close}>
      <div className="evidence">
        <BookOpen />
        <small>引用 {source.index}</small>
        <h2>{source.docName || source.docId}</h2>
        {source.snippet && <blockquote>{source.snippet}</blockquote>}
        {location ? (
          <>
            {locators.length > 1 && (
              <select aria-label="原文位置" value={index} onChange={(e) => set(Number(e.target.value))}>
                {locators.map((l, i) => (
                  <option key={i} value={i}>
                    第 {l.page} 页
                  </option>
                ))}
              </select>
            )}
            <p>原文 · 第 {location.page} 页</p>
            <Resource
              key={index}
              alt={'第 ' + location.page + ' 页'}
              path={
                '/sources/docs/' +
                enc(source.docId) +
                '/pages/' +
                location.page +
                '?hash=' +
                enc(location.source_hash!)
              }
            />
          </>
        ) : (
          <p>没有可用的原文页定位。{source.snippet ? '仅展示检索片段。' : '未返回片段。'}</p>
        )}
        <small>
          文档 ID · {source.docId}
          <br />
          分块 ID · {source.chunkId}
        </small>
      </div>
    </Dialog>
  )
}
export default function Answer({ text, sources = [] }: { text: string; sources?: Source[] }) {
  const [selected, set] = useState<Source>()
  const components = useMemo<Components>(() => {
    function inline(children: ReactNode) {
      return (Array.isArray(children) ? children : [children]).map((c) => {
        if (typeof c !== 'string' || !sources.length) return c
        const parts: ReactNode[] = []
        let cursor = 0
        for (const match of c.matchAll(/\[(?:来源)?\d+\]|【(?:来源)?\d+】/g)) {
          const token = match[0]
          const start = match.index
          const end = start + token.length
          const digits = token.slice(1, -1).replace('来源', '')
          if (!token.includes('来源')) {
            const index = token[0] === '[' && start > cursor && /[A-Za-z_$0-9)\]]/.test(c[start - 1])
            const lineStart = c.lastIndexOf('\n', start) + 1
            const heading = !c.slice(lineStart, start).trim() && /^[ \t]*[^\s[【]/u.test(c.slice(end))
            if (index || heading || /^[12]\d{3}$/.test(digits) || c[end] === '(') continue
          }
          const source = sources.find((x) => x.index === Number(digits))
          if (!source) continue
          parts.push(
            c.slice(cursor, start),
            <button
              key={start}
              aria-label={'引用 ' + source.index + ' ' + source.docName}
              onClick={() => set(source)}
              className="cite"
            >
              {source.index}
            </button>,
          )
          cursor = end
        }
        parts.push(c.slice(cursor))
        return parts
      })
    }
    return {
      img: () => null,
      a: ({ href, children }) =>
        href && /^https?:\/\//i.test(href) ? (
          <a target="_blank" rel="noopener noreferrer" href={href}>
            {children}
          </a>
        ) : (
          <>{children}</>
        ),
      p: ({ children }) => <p>{inline(children)}</p>,
      li: ({ children }) => <li>{inline(children)}</li>,
      td: ({ children }) => <td>{inline(children)}</td>,
      strong: ({ children }) => <strong>{inline(children)}</strong>,
    }
  }, [sources])
  return (
    <div className="answer">
      <Markdown skipHtml remarkPlugins={[gfm]} components={components}>
        {text}
      </Markdown>
      {sources.length > 0 && (
        <div className="sources">
          <small>参考资料 · {sources.length}</small>
          {sources.map((s) => (
            <button key={s.index} title={s.docName} onClick={() => set(s)}>
              <FileText />
              <span>
                {s.index} · {s.docName || s.docId}
              </span>
            </button>
          ))}
        </div>
      )}
      {selected && <Evidence source={selected} close={() => set(undefined)} />}
    </div>
  )
}
