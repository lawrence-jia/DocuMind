import { useCallback, useEffect, useMemo, useRef, useState, type ComponentType, type KeyboardEvent } from "react";
import { Link, Outlet, useLocation, useNavigate } from "react-router-dom";
import {
  ChevronDown,
  ChevronsLeft,
  ChevronsRight,
  Database,
  LayoutDashboard,
  LogOut,
  Menu,
  MessageSquare,
  KeyRound,
  Search,
  ShieldCheck,
  Settings,
  Users,
  Workflow
} from "lucide-react";
import { useAuthStore } from "@/stores/authStore";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger
} from "@/components/ui/dropdown-menu";
import { AccountSettingsDialog } from "@/components/layout/AccountSettingsDialog";
import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";
import {
  getKnowledgeBases,
  searchKnowledgeDocuments,
  type KnowledgeBase,
  type KnowledgeDocumentSearchItem
} from "@/services/knowledgeService";
import { useDrawerFocus } from "@/components/layout/useDrawerFocus";
import { BrandMark } from "@/components/common/BrandMark";
import { Avatar } from "@/components/common/Avatar";

type MenuItem = {
  path: string;
  label: string;
  icon: ComponentType<{ className?: string }>;
};

type MenuGroup = {
  title: string;
  items: MenuItem[];
};

const menuGroups: MenuGroup[] = [
  {
    title: "导航",
    items: [
      {
        path: "/admin/dashboard",
        label: "工作台概览",
        icon: LayoutDashboard
      },
      {
        path: "/admin/knowledge",
        label: "知识库管理",
        icon: Database
      },
      {
        path: "/admin/mappings",
        label: "关键词映射",
        icon: KeyRound
      },
      {
        path: "/admin/traces",
        label: "链路追踪",
        icon: Workflow
      },
      {
        path: "/admin/change-logs",
        label: "审计日志",
        icon: ShieldCheck
      },
    ]
  },
  {
    title: "设置",
    items: [
      {
        path: "/admin/users",
        label: "用户管理",
        icon: Users
      },
      {
        path: "/admin/settings",
        label: "系统设置",
        icon: Settings
      },
    ]
  }
];

const breadcrumbMap: Record<string, string> = {
  dashboard: "工作台概览",
  knowledge: "知识库管理",
  traces: "链路追踪",
  "change-logs": "审计日志",
  mappings: "关键词映射",
  settings: "系统设置",
  users: "用户管理"
};

export function AdminLayout() {
  const location = useLocation();
  const navigate = useNavigate();
  const { user, logout } = useAuthStore();
  const [collapsed, setCollapsed] = useState(false);
  const [mobileOpen, setMobileOpen] = useState(false);

  useEffect(() => { setMobileOpen(false); }, [location.pathname, location.search]);
  const drawerRef = useRef<HTMLElement>(null);
  const closeMobile = useCallback(() => setMobileOpen(false), []);
  useDrawerFocus(mobileOpen, drawerRef, closeMobile);
  const [accountMode, setAccountMode] = useState<"profile" | "password" | "preferences" | null>(null);
  const [kbQuery, setKbQuery] = useState("");
  const [kbOptions, setKbOptions] = useState<KnowledgeBase[]>([]);
  const [docOptions, setDocOptions] = useState<KnowledgeDocumentSearchItem[]>([]);
  const [searchLoading, setSearchLoading] = useState(false);
  const [searchError,setSearchError]=useState("");
  const [searchFocused, setSearchFocused] = useState(false);
  const blurTimeoutRef = useRef<number | null>(null);
  const searchInputRef = useRef<HTMLInputElement | null>(null);
  const isDashboardRoute = location.pathname.startsWith("/admin/dashboard");

  const handleLogout = async () => {
    await logout();
    if (!useAuthStore.getState().isAuthenticated) navigate("/login");
  };

  useEffect(() => {
    if (!searchFocused) return;
    const keyword = kbQuery.trim();
    if (!keyword) {
      setKbOptions([]);
      setDocOptions([]);
      setSearchLoading(false);
      return;
    }

    let active = true;
    const handle = window.setTimeout(() => {
      setSearchLoading(true);setSearchError("");
      Promise.all([
        getKnowledgeBases(1, 6, keyword),
        searchKnowledgeDocuments(keyword, 6)
      ])
        .then(([kbData, docData]) => {
          if (!active) return;
          setKbOptions(kbData || []);
          setDocOptions(docData || []);
        })
        .catch(() => {
          if(active)setSearchError("搜索暂时不可用，请稍后重试");
          if (active) {
            setKbOptions([]);
            setDocOptions([]);
          }
        })
        .finally(() => {
          if (active) {
            setSearchLoading(false);
          }
        });
    }, 200);

    return () => {
      active = false;
      window.clearTimeout(handle);
    };
  }, [kbQuery, searchFocused]);

  const breadcrumbs = useMemo(() => {
    const segments = location.pathname.split("/").filter(Boolean);
    const items: { label: string; to?: string }[] = [
      { label: "首页", to: "/admin/dashboard" }
    ];

    if (segments[0] !== "admin") return items;
    const section = segments[1];
    if (section) {
      items.push({
        label: breadcrumbMap[section] || section,
        to: `/admin/${section}`
      });
    }

    if (section === "knowledge" && segments.length > 2) {
      items.push({ label: "文档管理", to: `/admin/knowledge/${segments[2]}` });
    }

    if (section === "knowledge" && segments[3] === "data-sources") {
      items.push({ label: "数据源" });
    }

    if (section === "knowledge" && segments.includes("docs")) {
      items.push({ label: "分块管理" });
    }

    if (section === "traces" && segments.length > 2) {
      items.push({ label: "链路详情" });
    }

    return items;
  }, [location.pathname]);

  const avatarUrl = user?.avatar?.trim();
  const showAvatar = Boolean(avatarUrl);
  const roleLabel = user?.role === "admin" ? "管理员" : "成员";
  const handleSearchSelect = (kb: KnowledgeBase) => {
    searchInputRef.current?.blur();
    navigate(`/admin/knowledge/${kb.id}`);
    setSearchFocused(false);
    setKbQuery("");
    setKbOptions([]);
    setDocOptions([]);
  };

  const handleDocumentSelect = (doc: KnowledgeDocumentSearchItem) => {
    searchInputRef.current?.blur();
    navigate(`/admin/knowledge/${doc.kbId}/docs/${doc.id}`);
    setSearchFocused(false);
    setKbQuery("");
    setKbOptions([]);
    setDocOptions([]);
  };

  const handleSearchFocus = () => {
    if (blurTimeoutRef.current) {
      window.clearTimeout(blurTimeoutRef.current);
      blurTimeoutRef.current = null;
    }
    setSearchFocused(true);
  };

  const handleSearchBlur = () => {
    if (blurTimeoutRef.current) {
      window.clearTimeout(blurTimeoutRef.current);
    }
    blurTimeoutRef.current = window.setTimeout(() => {
      setSearchFocused(false);
    }, 150);
  };

  const handleSearchKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "Enter") {
      const keyword = kbQuery.trim();
      if (kbOptions.length > 0) {
        handleSearchSelect(kbOptions[0]);
        return;
      }
      if (docOptions.length > 0) {
        handleDocumentSelect(docOptions[0]);
        return;
      }
      if (keyword) {
        searchInputRef.current?.blur();
        navigate(`/admin/knowledge?name=${encodeURIComponent(keyword)}`);
        setSearchFocused(false);
        return;
      }
    }
    if (event.key === "Escape") {
      searchInputRef.current?.blur();
      setSearchFocused(false);
    }
  };

  const hasQuery = kbQuery.trim().length > 0;
  const showSuggest = searchFocused && hasQuery;

  return (
    <div className="admin-layout flex h-dvh overflow-hidden">
      {mobileOpen ? <button type="button" className="fixed inset-0 z-30 bg-[#262824]/30 lg:hidden" onClick={() => setMobileOpen(false)} aria-label="关闭导航菜单" /> : null}
      <aside ref={drawerRef} aria-label="管理导航" className={cn("admin-sidebar", collapsed && !mobileOpen && "admin-sidebar--collapsed", mobileOpen && "admin-sidebar--mobile-open")}>
        <div className="admin-sidebar__brand">
          <div className={cn("flex items-center gap-3", collapsed && !mobileOpen && "justify-center")}>
            <div className="admin-sidebar__logo"><BrandMark /></div>
            {(!collapsed || mobileOpen) && (
              <div className="min-w-0">
                <h1 className="admin-sidebar__title">DocuMind</h1>
                <p className="admin-sidebar__subtitle">知识管理工作台</p>
              </div>
            )}
          </div>
        </div>

        <nav className="sidebar-scroll min-h-0 flex-1 space-y-5 overflow-y-auto px-3 pb-4">
          {menuGroups.map((group) => (
            <div key={group.title} className="space-y-2">
              {(!collapsed || mobileOpen) && (
                <p className="admin-sidebar__group-title">{group.title}</p>
              )}
              <div className="space-y-1">
                {group.items.map(({ path, label, icon: Icon }) => {
                  const active = location.pathname === path || location.pathname.startsWith(`${path}/`);
                  return (
                    <Link key={path} to={path} title={collapsed && !mobileOpen ? label : undefined}
                      className={cn("admin-sidebar__item", active && "admin-sidebar__item--active", collapsed && !mobileOpen && "justify-center")}>
                      <span className={cn("admin-sidebar__item-indicator", active && "is-active")} />
                      <Icon className="admin-sidebar__item-icon" />
                      <span className={collapsed && !mobileOpen ? "sr-only" : undefined}>{label}</span>
                    </Link>
                  );
                })}
              </div>
            </div>
          ))}
        </nav>

        <div className="admin-sidebar__footer hidden space-y-2 lg:block">
          <button
            type="button"
            className="admin-sidebar__collapse"
            onClick={() => setCollapsed((prev) => !prev)}
          >
            {collapsed ? <ChevronsRight className="h-4 w-4" /> : <ChevronsLeft className="h-4 w-4" />}
            {!collapsed && <span>收起侧边栏</span>}
          </button>
        </div>
      </aside>

      <div
        className={cn(
          "admin-main flex min-h-0 flex-1 flex-col overflow-auto",
          isDashboardRoute && "dashboard-scroll-shell"
        )}
      >
        <header className="admin-topbar">
          <div className="admin-topbar-inner">
            <div className="flex items-center gap-3">
              <Button
                variant="ghost"
                size="icon"
                className="lg:hidden"
                onClick={() => setMobileOpen((prev) => !prev)}
                aria-expanded={mobileOpen}
                aria-label="切换侧边栏"
              >
                <Menu className="h-5 w-5" />
              </Button>
              <div className="admin-topbar-search">
                <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
                <Input
                  ref={searchInputRef}
                  value={kbQuery}
                  onChange={(event) => {
                    setKbQuery(event.target.value);
                  }}
                  onFocus={handleSearchFocus}
                  onBlur={handleSearchBlur}
                  onKeyDown={handleSearchKeyDown}
                  name="kb-search"
                  autoComplete="off"
                  autoCorrect="off"
                  autoCapitalize="off"
                  spellCheck={false}
                  placeholder="搜索知识库或文档"
                  className="pl-10 pr-16"
                />
                <span className="admin-topbar-kbd">Ctrl K</span>
                {showSuggest ? (
                  <div
                    className="admin-topbar-suggest"
                    onMouseDown={(event) => event.preventDefault()}
                  >
                    {searchError?<div role="alert" className="admin-topbar-suggest-item text-destructive">{searchError}</div>:null}
                    {searchLoading && kbOptions.length === 0 && docOptions.length === 0 ? (
                      <div className="admin-topbar-suggest-item text-muted-foreground">搜索中...</div>
                    ) : null}
                    {kbOptions.length > 0 ? (
                      <div className="admin-topbar-suggest-section">
                        <div className="admin-topbar-suggest-group">知识库</div>
                        {kbOptions.map((kb) => (
                          <button
                            key={kb.id}
                            type="button"
                            onMouseDown={(event) => {
                              event.preventDefault();
                              handleSearchSelect(kb);
                            }}
                            className="admin-topbar-suggest-item"
                          >
                            <span className="font-medium text-foreground">{kb.name}</span>
                            <span className="text-xs text-muted-foreground">
                              {kb.collectionName || "未设置 Collection"}
                            </span>
                          </button>
                        ))}
                      </div>
                    ) : null}
                    {docOptions.length > 0 ? (
                      <div className="admin-topbar-suggest-section">
                        <div className="admin-topbar-suggest-group">文档</div>
                        {docOptions.map((doc) => (
                          <button
                            key={doc.id}
                            type="button"
                            onMouseDown={(event) => {
                              event.preventDefault();
                              handleDocumentSelect(doc);
                            }}
                            className="admin-topbar-suggest-item"
                          >
                            <span className="font-medium text-foreground">{doc.docName}</span>
                            <span className="text-xs text-muted-foreground">
                              {doc.kbName || `知识库 ${doc.kbId}`}
                            </span>
                          </button>
                        ))}
                      </div>
                    ) : null}
                    {!searchLoading && !searchError && kbOptions.length === 0 && docOptions.length === 0 ? (
                      <div className="admin-topbar-suggest-item text-muted-foreground">暂无匹配结果</div>
                    ) : null}
                  </div>
                ) : null}
              </div>
            </div>
            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                className="hidden items-center gap-2 sm:inline-flex"
                onClick={() => window.open("/chat", "_blank")}
              >
                <MessageSquare className="h-4 w-4" />
                返回聊天
              </Button>
              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  <button
                    type="button"
                    className="flex items-center gap-2 rounded-lg p-1.5 text-[13px] text-muted-foreground hover:bg-muted"
                    aria-label="用户菜单"
                  >
                    <Avatar
                      name={user?.username || "管理员"}
                      src={showAvatar ? avatarUrl : undefined}
                      className="h-8 w-8 border-border bg-brand-50 text-xs font-semibold text-brand-600"
                    />
                    <span className="hidden sm:inline">{user?.username || "管理员"}</span>
                    <ChevronDown className="h-4 w-4 text-muted-foreground" />
                  </button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="end" sideOffset={8} className="w-44">
                  <div className="px-3 py-2 text-xs text-muted-foreground">
                    {user?.username || "管理员"} · {roleLabel}
                  </div>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem onClick={() => setAccountMode("preferences")}>外观与偏好</DropdownMenuItem>
                  <DropdownMenuItem onClick={() => setAccountMode("profile")}>个人资料</DropdownMenuItem>
                  <DropdownMenuItem onClick={() => setAccountMode("password")}>
                    <KeyRound className="mr-2 h-4 w-4" />
                    修改密码
                  </DropdownMenuItem>
                  <DropdownMenuItem onClick={handleLogout} className="text-rose-600 focus:text-rose-600">
                    <LogOut className="mr-2 h-4 w-4" />
                    退出登录
                  </DropdownMenuItem>
                </DropdownMenuContent>
              </DropdownMenu>
            </div>
          </div>
        </header>

        <div className="admin-content">
          <nav className="admin-breadcrumbs" aria-label="面包屑">
            {breadcrumbs.map((item, index) => {
              const isLast = index === breadcrumbs.length - 1;
              return (
                <span key={`${item.label}-${index}`} className="flex items-center gap-2">
                  {item.to && !isLast ? (
                    <Link to={item.to}>{item.label}</Link>
                  ) : (
                    <span className={isLast ? "text-foreground" : undefined}>{item.label}</span>
                  )}
                  {!isLast && <span>/</span>}
                </span>
              );
            })}
          </nav>
          <Outlet />
        </div>
      </div>

      <AccountSettingsDialog mode={accountMode} onClose={() => setAccountMode(null)} />
    </div>
  );
}
