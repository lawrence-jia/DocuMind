import { NavLink } from 'react-router-dom'
import {
  ChartNoAxesCombined,
  Workflow,
  Library,
  UsersRound,
  MessagesSquare,
  BookA,
  ScrollText,
  Activity,
} from 'lucide-react'
const groups = [
  {
    name: '运行分析',
    links: [
      ['/admin', '运行概览', ChartNoAxesCombined],
      ['/admin/traces', '链路管理', Workflow],
      ['/admin/feedback', '问答反馈', MessagesSquare],
    ],
  },
  {
    name: '知识维护',
    links: [
      ['/knowledge', '知识库', Library],
      ['/admin/mappings', '术语映射', BookA],
    ],
  },
  {
    name: '平台管理',
    links: [
      ['/admin/users', '用户管理', UsersRound],
      ['/admin/audit', '操作审计', ScrollText],
      ['/admin/system', '系统诊断', Activity],
    ],
  },
] as const
export default function Navigation() {
  return (
    <nav className="management" aria-label="管理中心">
      {groups.map((g) => (
        <div key={g.name}>
          <h3>{g.name}</h3>
          {g.links.map(([url, label, Icon]) => (
            <NavLink key={url} end={url === '/admin'} to={url}>
              <Icon />
              {label}
            </NavLink>
          ))}
        </div>
      ))}
    </nav>
  )
}
