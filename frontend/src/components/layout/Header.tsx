import * as React from "react";
import { Menu } from "lucide-react";

import { Button } from "@/components/ui/button";
import { useChatStore } from "@/stores/chatStore";

interface HeaderProps {
  onToggleSidebar: () => void;
}

export function Header({ onToggleSidebar }: HeaderProps) {
  const { currentSessionId, sessions } = useChatStore();
  const currentSession = React.useMemo(
    () => sessions.find((session) => session.id === currentSessionId),
    [sessions, currentSessionId]
  );

  return (
    <header className="chat-header sticky top-0 z-20 shrink-0">
      <div className="flex h-16 items-center gap-3 px-4 sm:px-7">
        <div className="flex items-center gap-2">
          <Button
            variant="ghost"
            size="icon"
            onClick={onToggleSidebar}
            aria-label="切换侧边栏"
            className="text-muted-foreground hover:bg-secondary lg:hidden"
          >
            <Menu className="h-5 w-5" />
          </Button>
          <p className="chat-header__title text-[13px] font-medium text-muted-foreground">
            {currentSession?.title || "知识对话"}
          </p>
        </div>
      </div>
    </header>
  );
}
