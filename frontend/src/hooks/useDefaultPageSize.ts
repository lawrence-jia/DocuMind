import { useAuthStore } from "@/stores/authStore";
export function useDefaultPageSize() {return useAuthStore(state=>state.user?.preferences?.pageSize ?? 10);}
