import { create } from "zustand";
import { storage } from "@/utils/storage";
import type { ThemeMode } from "@/types/preferences";
export type { ThemeMode } from "@/types/preferences";
type ResolvedTheme = "light" | "dark";
interface ThemeState {
  mode: ThemeMode;
  theme: ResolvedTheme;
  setTheme: (mode: ThemeMode) => void;
  toggleTheme: () => void;
  initialize: () => void;
}
const systemDark = () => typeof window !== "undefined" && window.matchMedia("(prefers-color-scheme: dark)").matches;
function apply(mode: ThemeMode): ResolvedTheme {
  const theme=mode==="system" ? systemDark()?"dark":"light" : mode;
  if(typeof document!=="undefined") {document.documentElement.classList.toggle("dark",theme==="dark");document.documentElement.style.colorScheme=theme;}
  return theme;
}
let listening=false;
export const useThemeStore=create<ThemeState>((set,get)=>({
  mode:"system",theme:"light",
  setTheme:mode=>{storage.setTheme(mode);set({mode,theme:apply(mode)});},
  toggleTheme:()=>get().setTheme(get().theme==="light"?"dark":"light"),
  initialize:()=>{
    const stored=storage.getTheme();const mode:ThemeMode=stored==="light"||stored==="dark"?stored:"system";
    set({mode,theme:apply(mode)});
    if(!listening && typeof window!=="undefined") {
      listening=true;
      window.matchMedia("(prefers-color-scheme: dark)").addEventListener("change",()=>{if(get().mode==="system") set({theme:apply("system")});});
    }
  }
}));
