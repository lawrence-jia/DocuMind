export type ThemeMode = "light" | "dark" | "system";
export interface UserPreferences { theme: ThemeMode; pageSize: 10 | 20 | 50 }
export const DEFAULT_PREFERENCES: UserPreferences = { theme: "system", pageSize: 10 };
