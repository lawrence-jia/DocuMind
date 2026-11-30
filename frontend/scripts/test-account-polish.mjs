import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";
import vm from "node:vm";
import test from "node:test";
import ts from "typescript";

const root=new URL("../src/",import.meta.url).pathname;
const realRequire=createRequire(import.meta.url);
const deferred=()=>{ let resolve,reject; const promise=new Promise((a,b)=>{resolve=a;reject=b;}); return {promise,resolve,reject}; };
function setup() {
  const fakeStorage=()=>{ const data=new Map(); return {getItem:k=>data.get(k)??null,setItem:(k,v)=>data.set(k,String(v)),removeItem:k=>data.delete(k),clear:()=>data.clear()}; };
  const listeners=new Map();
  const window={localStorage:fakeStorage(),sessionStorage:fakeStorage(),addEventListener:(key,fn)=>listeners.set(key,fn)};
  const account={userId:"42",username:"member",role:"user",avatar:""};
  const requests={ login:async()=>({...account,token:"token-a"}),getCurrentUser:async()=>account,logout:async()=>undefined };
  const chat={getState:()=>({disposeChat:()=>{}}),setState:()=>{}};
  const cache=new Map();
  const context=vm.createContext({window,console,TextEncoder,URL,setTimeout,clearTimeout});
  const load=name=>{
    const path=resolve(root,name.replace(/^@\//,""));
    if(cache.has(path)) return cache.get(path).exports;
    const module={exports:{}}; cache.set(path,module);
    let source=readFileSync(path,"utf8").replaceAll("import.meta.env.VITE_API_BASE_URL",'""');
    const code=ts.transpileModule(source,{compilerOptions:{module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2020,esModuleInterop:true}}).outputText;
    const require=specifier=>{
      if(specifier==="sonner") return {toast:{success:()=>{},error:()=>{},warning:()=>{}}};
      if(specifier==="@/services/authService") return {login:(...args)=>requests.login(...args),logout:(...args)=>requests.logout(...args),getCurrentUser:()=>requests.getCurrentUser()};
      if(specifier==="@/services/api") return {setAuthToken:()=>{}};
      if(specifier==="@/stores/chatStore") return {useChatStore:chat};
      if(specifier.startsWith("@/")) return load(specifier+".ts");
      return realRequire(specifier);
    };
    vm.runInContext(`(function(require,module,exports){${code}\n})`,context,{filename:path})(require,module,module.exports);
    return module.exports;
  };
  return {window,listeners,requests,account,load,storage:load("utils/storage.ts").storage};
}

test("remembered login uses local storage and preserves theme",()=>{
  const e=setup(); e.window.localStorage.setItem("documind_theme","dark");
  e.storage.setToken("a",true); e.storage.setUser({...e.account,token:"a"});
  assert.equal(e.window.localStorage.getItem("documind_token"),"a");
  assert.equal(e.window.sessionStorage.getItem("documind_token"),null);
  assert.equal(e.storage.getTheme(),"dark");
});
test("session login replaces old persistent credentials",()=>{
  const e=setup(); e.storage.setToken("old",true); e.storage.setToken("new",false); e.storage.setUser({...e.account,token:"new"});
  assert.equal(e.window.localStorage.getItem("documind_token"),null);
  assert.equal(e.window.localStorage.getItem("documind_user"),null);
  assert.equal(e.window.sessionStorage.getItem("documind_token"),"new");
  e.storage.clearAuth(); assert.equal(e.storage.getToken(),null); assert.equal(e.storage.getUser(),null);
});
test("legacy local-storage tokens restore without trusting cached admin role",async()=>{
  const e=setup(); e.window.localStorage.setItem("documind_token","legacy"); e.window.localStorage.setItem("documind_user",JSON.stringify({...e.account,role:"admin"}));
  const store=e.load("stores/authStore.ts").useAuthStore;
  assert.equal(store.getState().isAuthenticated,false); assert.equal(store.getState().user,null);
  await store.getState().checkAuth();
  assert.equal(store.getState().isAuthenticated,true); assert.equal(store.getState().user.role,"user");
});
test("network failure keeps credentials for an explicit retry",async()=>{
  const e=setup(); e.storage.setToken("a",true); e.requests.getCurrentUser=async()=>{throw new Error("offline");};
  const store=e.load("stores/authStore.ts").useAuthStore; await store.getState().checkAuth();
  assert.equal(store.getState().isAuthenticated,false); assert.equal(store.getState().authError,"offline"); assert.equal(e.storage.getToken(),"a");
  e.requests.getCurrentUser=async()=>e.account; await store.getState().checkAuth(); assert.equal(store.getState().isAuthenticated,true);
});
test("late bootstrap completion cannot restore an expired session",async()=>{
  const e=setup(); e.storage.setToken("a",true); const d=deferred(); e.requests.getCurrentUser=()=>d.promise;
  const store=e.load("stores/authStore.ts").useAuthStore; const pending=store.getState().checkAuth(); store.getState().clearSession();
  d.resolve(e.account); await pending; assert.equal(store.getState().isAuthenticated,false); assert.equal(e.storage.getToken(),null);
});
test("late login completion cannot undo logout",async()=>{
  const e=setup(); const d=deferred(); e.requests.login=()=>d.promise;
  const store=e.load("stores/authStore.ts").useAuthStore; const pending=store.getState().login("member","password",false);
  store.getState().clearSession(); d.resolve({...e.account,token:"a"}); await assert.rejects(pending);
  assert.equal(store.getState().isAuthenticated,false); assert.equal(e.storage.getToken(),null);
});
test("old-token expiry does not log out a new account",async()=>{
  const e=setup(); const store=e.load("stores/authStore.ts").useAuthStore; await store.getState().login("member","password",false);
  const {publishAuthEvent}=e.load("services/authEvents.ts"); publishAuthEvent({kind:"expired",token:"older"});
  assert.equal(store.getState().isAuthenticated,true); publishAuthEvent({kind:"expired",token:"token-a"}); assert.equal(store.getState().isAuthenticated,false);
});
test("forbidden response refreshes role without clearing valid login",async()=>{
  const e=setup(); e.requests.login=async()=>({...e.account,role:"admin",token:"a"});
  const store=e.load("stores/authStore.ts").useAuthStore; await store.getState().login("member","password");
  e.load("services/authEvents.ts").publishAuthEvent({kind:"forbidden",token:"a"});
  await new Promise(resolve=>setImmediate(resolve)); assert.equal(store.getState().user.role,"user"); assert.equal(store.getState().isAuthenticated,true);
});
test("cross-tab logout clears persistent in-memory state",async()=>{
  const e=setup(); const auth=e.load("stores/authStore.ts"); await auth.useAuthStore.getState().login("member","password",true); auth.initializeAuthSynchronization();
  e.window.localStorage.removeItem("documind_token"); e.listeners.get("storage")({key:"documind_token",storageArea:e.window.localStorage});
  assert.equal(auth.useAuthStore.getState().isAuthenticated,false); assert.equal(e.storage.getToken(),null);
});
test("session-only login ignores another tab's persistent logout",async()=>{
  const e=setup(); const auth=e.load("stores/authStore.ts"); await auth.useAuthStore.getState().login("member","password",false); auth.initializeAuthSynchronization();
  e.listeners.get("storage")({key:"documind_token",storageArea:e.window.localStorage}); assert.equal(auth.useAuthStore.getState().isAuthenticated,true);
});
test("authentication is keyed by status/code, not Chinese error text",async()=>{
  const e=setup(); const events=[]; e.load("services/authEvents.ts").onAuthEvent(event=>events.push(event));
  const {api}=e.load("services/api.ts"); const response=api.interceptors.response.handlers[0].fulfilled;
  const config={headers:{Authorization:"a"},url:"/user/me"};
  await assert.rejects(response({status:200,config,data:{code:"A000001",message:"未登录只是普通文本"}})); assert.equal(events.length,0);
  await assert.rejects(response({status:200,config,data:{code:"A000401",message:"expired"}})); assert.equal(events[0].kind,"expired");
});
test("account validation shares password byte bounds and leaves spaces intact",()=>{
  const e=setup(); const {passwordError,usernameError,avatarError}=e.load("utils/accountValidation.ts");
  assert.equal(passwordError(" password "),null); assert.ok(passwordError("中".repeat(25))); assert.equal(passwordError("中".repeat(24)),null);
  assert.ok(usernameError("x".repeat(65))); assert.ok(avatarError("https://user:secret@example.test/a.png")); assert.equal(avatarError(""),null);
});
test("safe redirect accepts only local destinations",()=>{
  const e=setup(); const {safeLoginDestination:safe}=e.load("utils/authRedirect.ts");
  assert.equal(safe("/admin/users?q=a"),"/admin/users?q=a");
  for(const bad of ["https://evil.test","//evil.test","/\\evil.test","/login",null,"javascript:alert(1)"]) assert.equal(safe(bad),"/chat");
});
test("audit filters include new and legacy operation codes",()=>{
  const {OPERATION_OPTIONS}=setup().load("services/auditOperations.ts");
  for(const code of ["CREATE","ENABLE","DISABLE","RUN","TOGGLE","PASSWORD","PROCESS"]) assert.ok(OPERATION_OPTIONS.some(item=>item.value===code));
});
