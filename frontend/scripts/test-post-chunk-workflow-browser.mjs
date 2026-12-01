// Run Vite on 15173 and an isolated headless Chrome with --remote-debugging-port=19222.
import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
const dev=process.env.DOCUMIND_BROWSER_URL || 'http://127.0.0.1:15173';
const cdp=process.env.DOCUMIND_BROWSER_CDP || 'http://127.0.0.1:19222';
const target=await (await fetch(`${cdp}/json/new?about:blank`,{method:'PUT'})).json();
const socket=new WebSocket(target.webSocketDebuggerUrl);
await new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=reject;});
let serial=0;const waiting=new Map();const requests=[];const failures=[];
function send(method,params={}){return new Promise((resolve,reject)=>{const id=++serial;waiting.set(id,{resolve,reject});socket.send(JSON.stringify({id,method,params}));});}
socket.onmessage=({data})=>{const message=JSON.parse(data);if(message.id){const pending=waiting.get(message.id);waiting.delete(message.id);message.error?pending.reject(message.error):pending.resolve(message.result);}else if(message.method==='Fetch.requestPaused')void intercept(message.params).catch(error=>failures.push(error));};
async function evaluate(expression){const result=await send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(result.exceptionDetails)throw new Error(JSON.stringify(result.exceptionDetails));return result.result.value;}
async function until(expression){const deadline=Date.now()+15000;while(Date.now()<deadline){if(await evaluate(expression))return;await new Promise(resolve=>setTimeout(resolve,80));}console.error(requests.map(request=>request.url),failures);throw new Error(`Timed out: ${expression}\n${await evaluate('document.body.innerText')}`);}

const page=records=>({records,total:records.length,current:1,size:20,pages:1});
const enrichment={modelId:'chat',summary:true,questions:true,autoTag:true};
const kb={id:'kb',name:'Workflow library',embeddingModel:'embed',vectorEnabled:true,keywordEnabled:true,initStatus:'ready',enrichmentConfig:JSON.stringify({...enrichment,graph:true,wiki:true})};
const doc={id:'doc',kbId:'kb',docName:'Workflow.pdf',fileType:'pdf',status:'finalizing',pendingSubtasksCount:1,enabled:1,chunkCount:2,chunkStrategy:'auto',chunkConfig:'{}',parserEngine:'builtin',parserConfig:'{}'};
const urlDoc={...doc,id:'url-doc',docName:'Remote guide',sourceType:'url',status:'completed'};
let saved, created, cancelled=false;
let quota={quotaBytes:0,usedBytes:1024,reservedBytes:512};
async function intercept({requestId,request}) {
 requests.push(request);const path=new URL(request.url).pathname.replace('/api/documind','');let data;
 if(path==='/user/me')data={userId:'u',username:'admin',role:'admin',preferences:{}};
 else if(path==='/knowledge-base' && request.method==='POST'){created=JSON.parse(request.postData);data='new-text-kb';}
 else if(path==='/knowledge-base')data=page([kb]);
 else if(path==='/knowledge-base/kb' && request.method==='PUT'){saved=JSON.parse(request.postData);Object.assign(kb,saved);data=null;}
 else if(path==='/knowledge-base/kb')data=kb;
 else if(path==='/rag/settings')data={ai:{chat:{candidates:[{id:'chat',model:'Configured chat model',enabled:true}]},embedding:{candidates:[]}},rag:{default:{dimension:768},retrieval:{topK:10},queryRewrite:{enabled:true},memory:{},execution:{}},upload:{maxFileSize:50}};
 else if(path==='/knowledge-base/storage-quota'){
  if(request.method==='PUT'){
   assert.deepEqual(JSON.parse(request.postData),{quotaBytes:4096});
   quota={...quota,quotaBytes:4096};
  }
  data=quota;
 }
 else if(path==='/admin/system')data={build:{version:'test'},database:{},redis:{},messageQueue:{origins:[]},storage:{}};
 else if(path==='/admin/system/health')data={status:'UP',checks:[]};
 else if(path==='/admin/dashboard/overview')data={window:'24h',compareWindow:'24h',updatedAt:Date.now(),kpis:{}};
 else if(path==='/admin/dashboard/performance')data={window:'24h'};
 else if(path==='/admin/dashboard/trends')data={series:[]};
 else if(path==='/admin/dashboard/feedback'){
  const current=Number(new URL(request.url).searchParams.get('current'));
  const record={id:`vote-${current}`,messageId:`message-${current}`,vote:current===1?1:-1,votedAt:'2026-12-01T09:00:00+08:00'};
  data={likes:15,dislikes:10,approvalRate:60,page:{...page([record]),current,pages:2,total:25}};
 }
 else if(path==='/knowledge-base/kb/docs')data=page([doc,urlDoc]);
 else if(path==='/knowledge-base/docs/url-doc/schedule-executions'){
  const current=Number(new URL(request.url).searchParams.get('current'));
  const run=current===1?{id:'new',status:'failed',message:'Source returned 503'}:{id:'old',status:'skipped',message:'Source content unchanged'};
  data={...page([{...run,startTime:'2026-12-01T09:00:00+08:00',endTime:'2026-12-01T09:00:10+08:00'}]),current,pages:2,total:21};
 }
 else if(path.endsWith('/processing'))data={status:cancelled?'cancelled':'finalizing',stage:'postprocess',version:2,pending:cancelled?0:1,images:[{status:'success',count:2}],imageErrors:[],imageWarnings:1,summary:'Summary includes scanned OCR.',tags:[{id:'tag',name:'Engineering'}],stages:[{stage:'embedding',status:'done',parse_version:2},{stage:'postprocess',status:cancelled?'cancelled':'running',parse_version:2}],tasks:[{kind:'summary',status:cancelled?'cancelled':'running',count:1}]};
 else if(path==='/knowledge-base/docs/doc/processing/tasks'){
  const params=new URL(request.url).searchParams;
  assert.equal(params.get('version'),'2');
  const current=Number(params.get('current'));
  const task=current===1?{id:'img-task',kind:'image',status:'failed',attempts:3,errorMessage:'OCR unavailable'}:{id:'summary-task',kind:'summary',status:'running',attempts:1};
  data={...page([task]),current,pages:2,total:21};
 }
 else if(path.endsWith('/cancel-processing')){assert.equal(new URL(request.url).searchParams.get('version'),'2');cancelled=true;data=null;}
 else if(path.endsWith('/parse'))data={id:'parse',document:{markdown:'# Manual\n\nSource paragraph',engine:'builtin',metadata:{},sourceBlocks:[],assets:[]}};
 else if(path==='/knowledge-base/chunk-strategies')data=[];
 else if(path==='/knowledge-base/docs/parsing-capabilities')data={engines:[],mimeTypes:[]};
 else if(path==='/system/settings')data={upload:{maxFileSize:50},general:{},security:{},notification:{}};
 else data=page([]);
 await send('Fetch.fulfillRequest',{requestId,responseCode:200,responseHeaders:[{name:'Content-Type',value:'application/json'}],body:Buffer.from(JSON.stringify({code:'0',data})).toString('base64')});
}
async function click(text,scope='document'){await evaluate(`Array.from(${scope}.querySelectorAll('button')).find(b=>b.innerText.trim()===${JSON.stringify(text)}).click()`);}
try {
 await send('Page.enable');await send('Runtime.enable');await send('Fetch.enable',{patterns:[{urlPattern:'*/api/documind/*'}]});
 await send('Page.addScriptToEvaluateOnNewDocument',{source:"localStorage.setItem('documind_token','workflow-token');localStorage.setItem('documind_user',JSON.stringify({userId:'u',username:'admin',role:'admin'}));"});
 await send('Emulation.setDeviceMetricsOverride',{width:1440,height:1100,deviceScaleFactor:1,mobile:false});
 await send('Page.navigate',{url:dev+'/admin/knowledge'});await until('document.body.innerText.includes("Workflow library")');await click('文档处理');
 await until(`document.querySelector('[aria-label="增强任务模型"]')?.value === 'chat'`);
 assert.deepEqual(await evaluate(`Array.from(document.querySelectorAll('[role=dialog] label'))
    .filter(label=>label.querySelector('input[type=checkbox]')?.checked).map(label=>label.innerText.trim())`),
   ['向量检索','全文检索','摘要与文档画像','问题生成','自动标签']);
 await click('保存配置');await until('!document.querySelector("[role=dialog]")');
 assert.equal(saved.vectorEnabled,true);assert.equal(saved.keywordEnabled,true);
 assert.deepEqual(JSON.parse(saved.enrichmentConfig),enrichment);
 await click('新建知识库');await until('document.body.innerText.includes("启用向量检索")');
 await evaluate(`Array.from(document.querySelectorAll('label')).find(l=>l.innerText.includes('启用向量检索')).querySelector('input').click()`);
 await evaluate(`(()=>{const setter=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;for(const [placeholder,value] of [['例如：产品文档库','Text only library'],['例如：productdocs','text_only_library']]){const input=document.querySelector('input[placeholder="'+placeholder+'"]');setter.call(input,value);input.dispatchEvent(new Event('input',{bubbles:true}));input.dispatchEvent(new Event('change',{bubbles:true}));}})()`);
 await click('创建');await until('!document.querySelector("[role=dialog]")');assert.equal(created.vectorEnabled,false);assert.equal(created.embeddingModel,'');
 await send('Page.navigate',{url:dev+'/admin/knowledge/kb'});await until('document.body.innerText.includes("Workflow.pdf")');assert.ok(await evaluate('document.body.innerText.includes("增强处理中")'));
 await evaluate(`document.querySelector('button[title="查看入库进度"]').click()`);
 await until('document.body.innerText.includes("剩余 1 个增强任务")');assert.ok(await evaluate('document.body.innerText.includes("Summary includes scanned OCR.")'));
 assert.ok(await evaluate('document.body.innerText.includes("图片任务 · 已完成 2")'));
 assert.equal(requests.some(r=>new URL(r.url).pathname.endsWith('/parse')), false);
 assert.equal(requests.some(r=>new URL(r.url).pathname.endsWith('/processing/tasks')), false);
 await click('查看子任务');
 await until(`document.querySelector('#document-processing-tasks')?.innerText.includes('OCR unavailable')`);
 assert.ok(await evaluate(`document.querySelector('#document-processing-tasks').innerText.includes('重试 2 次')`));
 await click('下一页',`document.querySelector('#document-processing-tasks')`);
 await until(`document.querySelector('#document-processing-tasks')?.innerText.includes('summary-task')`);
 await click('收起子任务');
 await click('取消处理');await until('document.querySelector("[role=dialog]").innerText.includes("重新入库")');assert.equal(cancelled,true);
 const shot=await send('Page.captureScreenshot',{format:'png'});writeFileSync('/tmp/documind-postchunk-browser.png',Buffer.from(shot.data,'base64'));
 await send('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});
 await until('!document.querySelector("[role=dialog]")');
 await evaluate(`(()=>{const more=Array.from(document.querySelectorAll('tr')).find(row=>row.innerText.includes('Remote guide')).querySelector('button[title="更多"]');more.focus();more.dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}));})()`);
 await until(`Array.from(document.querySelectorAll('[role=menuitem]')).some(el=>el.innerText.includes('URL 刷新记录'))`);
 await evaluate(`Array.from(document.querySelectorAll('[role=menuitem]')).find(el=>el.innerText.includes('URL 刷新记录')).click()`);
 await until(`document.querySelector('[role=dialog]')?.innerText.includes('Source returned 503')`);
 await click('下一页',`document.querySelector('[role=dialog]')`);
 await until(`document.querySelector('[role=dialog]')?.innerText.includes('Source content unchanged')`);
 await send('Page.navigate',{url:dev+'/admin/settings'});
 await until(`document.body.innerText.includes('已占用') && document.body.innerText.includes('512 B')`);
 await evaluate(`(()=>{const input=document.querySelector('input[type="number"]');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'4096');input.dispatchEvent(new Event('input',{bubbles:true}));input.dispatchEvent(new Event('change',{bubbles:true}));})()`);
 await click('保存配额');
 await until(`document.body.innerText.includes('4 KB')`);
 assert.equal(quota.quotaBytes,4096);
 await send('Page.navigate',{url:dev+'/admin/dashboard'});
 await until(`document.querySelector('[aria-labelledby="answer-feedback-title"]')?.innerText.includes('60.0%')`);
 await click('查看反馈');
 await until(`document.querySelector('[role=dialog]')?.innerText.includes('message-1')`);
 await click('下一页',`document.querySelector('[role=dialog]')`);
 await until(`document.querySelector('[role=dialog]')?.innerText.includes('message-2')`);
 assert.deepEqual(failures,[]);
 console.log('PASS: document processing, child-task pagination, URL refresh history, index quota, and dashboard feedback pagination.');
} finally {socket.close();await fetch(`${cdp}/json/close/${target.id}`);}
