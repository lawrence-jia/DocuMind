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

const tableHeader='| Item | Amount |\n| --- | --- |\n';const tableRow='| apples | 12345 |\n';const tableSource='# Manual\n\n'+tableHeader+tableRow;
const config={chunkSize:512,overlapSize:80,tokenLimit:0,enableParentChild:true,parentChunkSize:4096,childChunkSize:384,separators:["\n\n","\n","。"],languages:[]};
const doc={id:'doc',kbId:'kb',docName:'Adaptive manual.md',fileType:'md',fileSize:512,fileUrl:'source',enabled:1,status:'success',chunkStrategy:'auto',chunkConfig:JSON.stringify(config),processMode:'chunk',sourceType:'file',chunkCount:2,parserEngine:'simple',parserConfig:'{}'};
const page=records=>({records,total:records.length,current:1,size:20,pages:1});let saved;let uploadBody;let previewCalls=0;
async function intercept({requestId,request}) {
 requests.push(request);const path=new URL(request.url).pathname.replace('/api/documind','');let data;
 if(path==='/user/me')data={userId:'u',username:'admin',role:'admin',preferences:{}};
 else if(path==='/knowledge-base/chunk-strategies')data=['auto','heading','heuristic','recursive'].map(value=>({value,label:value==='auto'?'自动：结构自适应':value,defaultConfig:{...config,enableParentChild:false}}));
 else if(path==='/knowledge-base/docs/parsing-capabilities')data={engines:[{name:'simple',description:'轻量文本解析',available:true}],mimeTypes:['text/markdown'],ocr:false,maxChars:100000};
 else if(path==='/system/settings')data={upload:{maxFileSize:50},general:{},security:{},notification:{}};
 else if(path==='/knowledge-base/kb')data={id:'kb',name:'Adaptive library',embeddingModel:'model',initStatus:'ready'};
 else if(path==='/knowledge-base')data=page([{id:'kb',name:'Adaptive library'}]);
 else if(path==='/knowledge-base/kb/docs')data=page([doc]);
 else if(path==='/knowledge-base/docs/doc' && request.method==='PUT'){saved=JSON.parse(request.postData);Object.assign(doc,saved);data=null;}
 else if(path==='/knowledge-base/docs/doc')data=doc;
 else if(path==='/knowledge-base/kb/docs/upload'){uploadBody=request.postData;data=doc;}
 else if(path==='/knowledge-base/docs/doc/parse')data={id:'extraction',document:{markdown:tableSource,engine:'simple',metadata:{},sourceBlocks:[],assets:[]}};
 else if(path==='/knowledge-base/docs/doc/chunk-preview'){previewCalls++;data={childCount:2,parentCount:1,diagnostics:{selectedTier:'heading',tierChain:['heading','legacy'],rejected:[],profile:{headingTotal:3}},children:[{content:tableRow,contextBody:tableHeader+tableRow,start:10+tableHeader.length,end:tableSource.length,contextHeader:'# Manual',parentIndex:0,sourceLocators:[]}],parents:[{content:tableSource,start:0,end:tableSource.length,contextHeader:'# Manual',parentIndex:-1,sourceLocators:[]}]};}
 else if(path.endsWith('/processing'))data={status:'completed',stage:'completed',version:1,pending:0,tags:[],stages:[],tasks:[]};
 else if(path.includes('/image-tasks') || path.includes('/enrichment-jobs'))data=[];
 else data=page([]);
 await send('Fetch.fulfillRequest',{requestId,responseCode:200,responseHeaders:[{name:'Content-Type',value:'application/json'}],body:Buffer.from(JSON.stringify({code:'0',data})).toString('base64')});
}
async function click(text){await evaluate(`Array.from(document.querySelectorAll('button')).find(b=>b.innerText.trim()===${JSON.stringify(text)}).click()`);}
try {
 await send('Page.enable');await send('Runtime.enable');await send('DOM.enable');await send('Fetch.enable',{patterns:[{urlPattern:'*/api/documind/*'}]});
 await send('Page.addScriptToEvaluateOnNewDocument',{source:"localStorage.setItem('documind_token','chunk-browser-token');localStorage.setItem('documind_user',JSON.stringify({userId:'u',username:'admin',role:'admin'}));"});
 await send('Emulation.setDeviceMetricsOverride',{width:1440,height:1100,deviceScaleFactor:1,mobile:false});
 await send('Page.navigate',{url:dev+'/admin/knowledge/kb'});await until('document.body.innerText.includes("Adaptive manual.md")');
 await click('编辑');await until('document.body.innerText.includes("父块字符数")');
 assert.equal(await evaluate(`Array.from(document.querySelectorAll('label')).find(e=>e.innerText.includes('父块字符数')).querySelector('input').value`),'4096');
 await click('保存');await until('!document.querySelector("[role=dialog]")');
 assert.equal(JSON.parse(saved.chunkConfig).enableParentChild,true);assert.deepEqual(JSON.parse(saved.chunkConfig).separators,['\n\n','\n','。']);
 await click('提取结果');await until('document.body.innerText.includes("提取正文")');
 const tab=await evaluate(`(()=>{const r=document.querySelector('[role=tab][id$="trigger-chunks"]').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`);await send('Input.dispatchMouseEvent',{type:'mousePressed',...tab,button:'left',clickCount:1});await send('Input.dispatchMouseEvent',{type:'mouseReleased',...tab,button:'left',clickCount:1});await until('document.body.innerText.includes("生成分块预览")');await click('生成分块预览');
 await until('document.body.innerText.includes("实际策略：heading")');assert.equal(previewCalls,1);await until('document.querySelector("[role=tabpanel] table th")?.innerText === "Item"');assert.equal(await evaluate('document.querySelector("[role=tabpanel] table").innerText.includes("apples")'),true);assert.equal(await evaluate('document.body.innerText.includes("父块 1")'),true);
 const screenshot=await send('Page.captureScreenshot',{format:'png'});writeFileSync('/tmp/documind-adaptive-chunks-preview.png',Buffer.from(screenshot.data,'base64'));
 await send('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape'});await send('Input.dispatchKeyEvent',{type:'keyUp',key:'Escape',code:'Escape'});await until('!document.querySelector("[role=dialog]")');
 await click('上传文档');await until('document.body.innerText.includes("目标块长（字符）")');
 await evaluate(`Array.from(document.querySelectorAll('label')).find(e=>e.innerText.includes('父子分块：')).querySelector('input').click()`);await until('document.body.innerText.includes("子块字符数")');
 writeFileSync('/tmp/documind-chunk-upload.md','# Source\n\nBrowser upload text.');
 const root=await send('DOM.getDocument');const input=await send('DOM.querySelector',{nodeId:root.root.nodeId,selector:'input[type=file]'});await send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:['/tmp/documind-chunk-upload.md']});
 await click('上传');await until('!document.querySelector("[role=dialog]")');
 assert.ok(uploadBody.includes('name="chunkStrategy"\r\n\r\nauto'));assert.ok(uploadBody.includes('"enableParentChild":true'));assert.ok(uploadBody.includes('"separators":["\\n\\n","\\n","。"]'));
 assert.deepEqual(failures,[]);console.log('PASS: typed adaptive config edit round-trip, parent/child UI, diagnostics preview, generated table headers, multipart upload.');
} finally {await send('Page.close');socket.close();}
