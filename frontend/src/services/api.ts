import axios, { type InternalAxiosRequestConfig } from "axios";
import { storage } from "@/utils/storage";
import { ApiError, publishAuthEvent } from "@/services/authEvents";

const API_BASE_URL = import.meta.env.VITE_API_BASE_URL || "/api/documind";
export const api = axios.create({ baseURL: API_BASE_URL, timeout: 60000 });
export function setAuthToken(token: string | null) {
  if (token) api.defaults.headers.common.Authorization = token;
  else delete api.defaults.headers.common.Authorization;
}
api.interceptors.request.use(config => {
  const token = storage.getToken();
  if (token && !config.headers.Authorization) config.headers.Authorization = token;
  return config;
});
function notifyAuth(status: number, code: string | undefined, config?: InternalAxiosRequestConfig) {
  const token = config?.headers?.Authorization ? String(config.headers.Authorization) : null;
  if (status===401 || code==="A000401") publishAuthEvent({ kind:"expired", token });
  else if ((status===403 || code==="A000403") && config?.url!=="/user/me") publishAuthEvent({ kind:"forbidden", token });
}
api.interceptors.response.use(response => {
  const payload=response.data;
  if (payload && typeof payload==="object" && "code" in payload) {
    if (payload.code!=="0") {
      const status=payload.code==="A000401" ? 401 : payload.code==="A000403" ? 403 : response.status;
      notifyAuth(status,payload.code,response.config);
      return Promise.reject(new ApiError(payload.message || "请求失败",status,payload.code));
    }
    return payload.data;
  }
  return payload;
}, error => {
  const status=error?.response?.status || 0;
  const payload=error?.response?.data;
  const code=typeof payload?.code==="string" ? payload.code : error?.code;
  const message=payload?.message || (status===401 ? "登录已失效，请重新登录" : status===403 ? "权限不足" : error?.code==="ERR_NETWORK" ? "网络错误，请检查网络连接" : error?.message || "请求失败");
  notifyAuth(status,code,error?.config);
  return Promise.reject(new ApiError(message,status,code));
});
