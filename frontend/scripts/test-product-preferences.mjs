import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import vm from "node:vm";
import test from "node:test";
import ts from "typescript";
const require=createRequire(import.meta.url);
function compile(relative,imports,globals={}) {
  const source=readFileSync(new URL(relative,import.meta.url),'utf8');
  const code=ts.transpileModule(source,{compilerOptions:{module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2020}}).outputText;
  const module={exports:{}};const context=vm.createContext({console,Blob,...globals});
  vm.runInContext(`(function(require,module,exports){${code}\n})`,context)(name=>name in imports?imports[name]:require(name),module,module.exports);
  return module.exports;
}
function theme(mode='system',dark=false) {
  let stored=mode;let listener;let darkClass=false;
  const media={matches:dark,addEventListener:(_name,handler)=>{listener=handler;}};
  const document={documentElement:{style:{},classList:{toggle:(_key,value)=>{darkClass=value;}}}};
  const {useThemeStore}=compile('../src/stores/themeStore.ts',{'@/utils/storage':{storage:{getTheme:()=>stored,setTheme:value=>{stored=value;}}}},{window:{matchMedia:()=>media},document});
  return {store:useThemeStore,stored:()=>stored,isDark:()=>darkClass,change:dark=>{media.matches=dark;listener();}};
}
test('explicit dark preference applies and persists',()=>{
  const e=theme('dark');e.store.getState().initialize();assert.equal(e.store.getState().theme,'dark');assert.equal(e.isDark(),true);
  e.store.getState().setTheme('light');assert.equal(e.stored(),'light');assert.equal(e.isDark(),false);
});
test('system preference follows changes while explicit choice wins',()=>{
  const e=theme('system',false);e.store.getState().initialize();e.change(true);assert.equal(e.isDark(),true);
  e.store.getState().setTheme('light');e.change(true);assert.equal(e.isDark(),false);assert.equal(e.store.getState().mode,'light');
});
test('legacy local light/dark settings remain usable',()=>{
  const e=theme('light',true);e.store.getState().initialize();assert.equal(e.store.getState().theme,'light');
});
test('CSV helper does not download JSON errors as a spreadsheet',async()=>{
  const api={get:async()=>new Blob([JSON.stringify({code:'A000001',message:'导出超过 10000 条'})],{type:'application/json'})};
  const {exportAuditLogs}=compile('../src/services/bizChangeLogService.ts',{'@/services/api':{api}});
  await assert.rejects(exportAuditLogs({bizType:'USER'}),/10000/);
});
test('CSV download keeps applied filters including false',async()=>{
  let params;const expected=new Blob(['id,name\r\n1,member\r\n'],{type:'text/csv'});
  const api={get:async(path,config)=>{assert.equal(path,'/biz-change-logs/export');params=config.params;return expected;}};
  const {exportAuditLogs}=compile('../src/services/bizChangeLogService.ts',{'@/services/api':{api}});
  assert.equal(await exportAuditLogs({success:false,operatorName:'member'}),expected);assert.equal(params.success,false);assert.equal(params.operatorName,'member');
});
