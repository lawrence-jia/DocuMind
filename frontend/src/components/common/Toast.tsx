import { Toaster } from "sonner";
import { useThemeStore } from "@/stores/themeStore";

export function Toast() {
  const theme=useThemeStore(state=>state.theme);
  return <Toaster theme={theme} richColors position="top-right" closeButton duration={2500} />;
}
