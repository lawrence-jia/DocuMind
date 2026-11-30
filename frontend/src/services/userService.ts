import { api } from "@/services/api";
import type { CurrentUser } from "@/types";
import type { UserPreferences } from "@/types/preferences";

export interface UserItem {
  id: string;
  username: string;
  role: string;
  avatar?: string | null;
  createTime?: string | null;
  updateTime?: string | null;
}

export interface PageResult<T> {
  records: T[];
  total: number;
  size: number;
  current: number;
  pages: number;
}

export interface UserCreatePayload {
  username: string;
  password: string;
  role?: string;
  avatar?: string | null;
}

export interface UserUpdatePayload {
  username?: string;
  password?: string;
  role?: string;
  avatar?: string | null;
}

export interface ChangePasswordPayload {
  currentPassword: string;
  newPassword: string;
}

export async function getUsersPage(
  current = 1,
  size = 10,
  keyword?: string
): Promise<PageResult<UserItem>> {
  return api.get<PageResult<UserItem>, PageResult<UserItem>>("/users", {
    params: { current, size, keyword: keyword || undefined }
  });
}

export async function createUser(payload: UserCreatePayload): Promise<string> {
  return api.post<string, string>("/users", payload);
}

export async function updateUser(id: string, payload: UserUpdatePayload): Promise<void> {
  await api.put(`/users/${id}`, payload);
}

export async function deleteUser(id: string): Promise<void> {
  await api.delete(`/users/${id}`);
}

export async function updateProfile(payload: { username: string; avatar: string }): Promise<void> {
  await api.put("/user/me", payload);
}

export async function uploadAvatar(file: File): Promise<CurrentUser> {
  const body=new FormData();body.append("file",file);
  return api.post<CurrentUser,CurrentUser>("/user/avatar",body);
}
export async function resetAvatar(): Promise<CurrentUser> {return api.delete<CurrentUser,CurrentUser>("/user/avatar");}
export async function updatePreferences(value: UserPreferences): Promise<CurrentUser> {return api.put<CurrentUser,CurrentUser>("/user/preferences",value);}

export async function changePassword(payload: ChangePasswordPayload): Promise<void> {
  await api.put("/user/password", payload);
}
