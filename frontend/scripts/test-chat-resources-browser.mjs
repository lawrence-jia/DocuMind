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
const ref='resource://AAAAAAAAAAAAAAAAAAAAAA';const dead='resource://BBBBBBBBBBBBBBBBBBBBBB';
const png='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a19sAAAAASUVORK5CYII=';
const view=(id,name,kind='document')=>({id,name,kind,url:ref,status:'ready',size:200,mimeType:kind==='image'?'image/png':'text/markdown',fileType:kind==='image'?'png':'md',expiresAt:new Date(Date.now()+86400000).toISOString()});
const document=view('old-doc','历史附件.md');let uploaded=0;let chatBody;let failUpload=false;let failPage=false;
const markdown=`# 附件正文\n\n合同金额 12345\n\n![合同插图](${ref})\n\n![失效图片](${dead})\n\n![远程图](https://external.example.test/image.png)\n\n[危险链接](javascript:alert(1))<script>window.resourceXss=true</script><img src=x onerror="window.resourceXss=true"><iframe src="https://evil.example.test"></iframe>`;
async function intercept({requestId,request}) {
 requests.push(request);const url=new URL(request.url);const path=url.pathname.replace('/api/documind','');
 let body={code:'0',data:null},status=200,type='application/json',binary=false;
 if(url.hostname==='external.example.test'){type='image/png';body=png;binary=true;}
 else if(path==='/user/me')body.data={userId:'u',username:'member',role:'user',preferences:{}};
 else if(path==='/conversations')body.data=[{conversationId:'chat',title:'资源测试'}];
 else if(path==='/rag/knowledge-bases')body.data=[];
 else if(path==='/conversations/chat/messages')body.data=[{id:'q1',role:'user',content:'查看附件',images:[view('old-image','聊天图片.png','image')],attachments:[document],status:'SUCCESS'},{id:'a1',role:'assistant',content:'解析结果 [来源1]\n\n![正文图片]('+ref+')',status:'SUCCESS',sources:[{index:1,kbId:'kb',docId:'doc',chunkId:'chunk',docName:'扫描原件.pdf',fileType:'pdf',snippet:'合同金额 12345',distance:0.1,sourceLocators:[{type:'pdf',page:2,bbox:[0.1,0.2,0.4,0.3],source_hash:'a'.repeat(64),quote:'合同金额 12345'}]}]}];
 else if(path==='/chat/attachments' && request.method==='POST') {if(failUpload){status=400;body={code:'INVALID_FILE',message:'附件格式不支持'};}else {uploaded++;body.data=view('upload-'+uploaded,uploaded===1?'合同.md':'粘贴.png',uploaded===1?'document':'image');}}
 else if(path.match(/^\/chat\/attachments\/.+\/extraction$/))body.data={markdown};
 else if(path.startsWith('/sources/docs/doc/pages/')){if(failPage){status=409;body={code:'SOURCE_CHANGED',message:'原件版本已变化'};}else {type='image/png';body=png;binary=true;}}
 else if(path.startsWith('/resources/')){if(path.includes('BBBB')){status=404;body={code:'RESOURCE_UNAVAILABLE',message:'资源已过期'};}else {type='image/png';body=png;binary=true;}}
 else if(path==='/rag/v3/chat'){chatBody=JSON.parse(request.postData);type='text/event-stream';body='event: meta\ndata: '+JSON.stringify({taskId:'task',conversationId:'chat',messageId:'answer'})+'\n\nevent: message\ndata: '+JSON.stringify({type:'response',delta:'已分析附件'})+'\n\nevent: finish\ndata: {}\n\n';}
 else if(request.method!=='DELETE'){status=404;body={code:'TEST_UNEXPECTED',message:path};}
 const text=binary?body:typeof body==='string'?Buffer.from(body).toString('base64'):Buffer.from(JSON.stringify(body)).toString('base64');
 await send('Fetch.fulfillRequest',{requestId,responseCode:status,responseHeaders:[{name:'Content-Type',value:type}],body:text});
}
try {
 await send('Page.enable');await send('Runtime.enable');await send('Fetch.enable',{patterns:[{urlPattern:'*/api/documind/*'},{urlPattern:'https://external.example.test/*'}]});
 await send('Page.addScriptToEvaluateOnNewDocument',{source:"localStorage.setItem('documind_token','resource-browser-token');localStorage.setItem('documind_user',JSON.stringify({userId:'u',username:'member',role:'user'}));"});
 await send('Emulation.setDeviceMetricsOverride',{width:1440,height:1100,deviceScaleFactor:1,mobile:false});
 await send('Page.navigate',{url:dev+'/chat/chat'});
 await until('document.querySelector("[aria-label=聊天输入框]") && document.body.innerText.includes("历史附件.md")');
 await until('Array.from(document.images).some(image=>image.alt==="聊天图片.png" && image.complete && image.naturalWidth>0)');
 await evaluate(`Array.from(document.querySelectorAll('button')).find(button=>button.innerText.includes('参考来源')).click()`);
 await until(`Array.from(document.querySelectorAll('button')).some(button=>button.innerText.includes('扫描原件.pdf'))`);
 await evaluate(`Array.from(document.querySelectorAll('button')).find(button=>button.innerText.includes('扫描原件.pdf')).click()`);
 await until(`document.body.innerText.includes('查看原件第 2 页')`);
 await evaluate(`Array.from(document.querySelectorAll('button')).find(button=>button.innerText.includes('查看原件第 2 页')).click()`);
 await until(`document.querySelector('[aria-label=来源高亮区域]') && document.querySelector('[role=dialog] img')?.naturalWidth>0`);
 assert.equal(await evaluate(`document.querySelector('[aria-label=来源高亮区域]').style.left`),'10%');
 const sourceScreenshot=await send('Page.captureScreenshot',{format:'png'});writeFileSync('/tmp/documind-source-highlight.png',Buffer.from(sourceScreenshot.data,'base64'));
 await evaluate(`document.querySelector('[role=dialog] button.absolute').click()`);
 await until(`!document.querySelector('[role=dialog]')`);
 failPage=true;
 await evaluate(`Array.from(document.querySelectorAll('button')).find(button=>button.innerText.includes('查看原件第 2 页')).click()`);
 await until(`document.querySelector('[role=dialog]')?.innerText.includes('文档可能已更新')`);
 await evaluate(`document.querySelector('[role=dialog] button.absolute').click()`);
 await until(`!document.querySelector('[role=dialog]')`);
 for(const request of requests.filter(request=>request.url.includes('/sources/docs/doc/pages/'))) {assert.equal(request.headers.Authorization,'resource-browser-token');assert.equal(new URL(request.url).searchParams.get('hash'),'a'.repeat(64));}
 await evaluate(`document.querySelector('[aria-label="预览 历史附件.md"]').click()`);
 await until('document.querySelector("[role=dialog]")?.innerText.includes("合同金额 12345")');
 await until('document.body.innerText.includes("图片不存在、已过期或无权访问")');
 assert.equal(await evaluate('Boolean(window.resourceXss)'),false);
 assert.equal(await evaluate('document.querySelectorAll("[role=dialog] iframe,[role=dialog] script,[role=dialog] [onerror],[role=dialog] a[href^=javascript]").length'),0);
 await until('Array.from(document.images).some(image=>image.alt==="合同插图" && image.complete && image.naturalWidth>0)');
 await until('Array.from(document.images).some(image=>image.alt==="远程图" && image.complete && image.naturalWidth>0)');
 await evaluate('document.querySelector("[role=dialog] button.absolute").click()');
 await until('!document.querySelector("[role=dialog]")');
 // Send attachments as the first message of a new chat.
 await evaluate("Array.from(document.querySelectorAll('button')).find(button=>button.textContent.trim()==='新建对话').click()");
 await until("location.pathname === '/chat' && Boolean(document.querySelector('.message-composer'))");
 await evaluate(`(()=>{const data=new DataTransfer();data.items.add(new File(['合同金额 12345'],'合同.md',{type:'text/markdown'}));document.querySelector('.message-composer').dispatchEvent(new DragEvent('drop',{bubbles:true,dataTransfer:data}));})()`);
 await until('document.querySelector("[aria-label=待发送附件]")?.innerText.includes("已就绪")');
 await evaluate(`(()=>{const data=new DataTransfer();data.items.add(new File([Uint8Array.from(atob('${png}'),x=>x.charCodeAt(0))],'粘贴.png',{type:'image/png'}));document.querySelector('[aria-label=聊天输入框]').dispatchEvent(new ClipboardEvent('paste',{bubbles:true,clipboardData:data}));})()`);
 await until('document.querySelectorAll("[aria-label=待发送附件] > div").length===2 && !document.querySelector("[aria-label=待发送附件]").innerText.includes("上传与解析")');
 await evaluate('document.querySelector("[aria-label=发送消息]").click()');
 await until('document.body.innerText.includes("已分析附件")');
 assert.deepEqual(chatBody.attachmentIds,['upload-1','upload-2']);assert.equal(chatBody.question,'请分析附件内容');
 assert.deepEqual(chatBody.kbIds,[]);assert.equal(chatBody.directChat,undefined);assert.equal(chatBody.conversationId,undefined);
 assert.equal(JSON.stringify(chatBody).includes('resource://'),false);assert.equal(JSON.stringify(chatBody).includes('base64'),false);
 // A failed upload stays visible and cannot be sent accidentally.
 failUpload=true;
 await evaluate(`(()=>{const data=new DataTransfer();data.items.add(new File(['bad'],'bad.exe'));document.querySelector('.message-composer').dispatchEvent(new DragEvent('drop',{bubbles:true,dataTransfer:data}));})()`);
 await until('document.querySelector("[aria-label=待发送附件]")?.innerText.includes("附件格式不支持")');
 assert.equal(await evaluate('document.querySelector("[aria-label=发送消息]").disabled'),true);
 await evaluate(`document.querySelector('[aria-label="移除 bad.exe"]').click()`);
 await until('!document.querySelector("[aria-label=待发送附件]")');
 assert.ok(requests.some(request=>request.url.includes('/resources/')));
 for(const request of requests.filter(request=>request.url.includes('/resources/')))assert.equal(request.headers.Authorization,'resource-browser-token');
 for(const request of requests.filter(request=>request.url.includes('external.example.test')))assert.equal(request.headers.Authorization,undefined);
 assert.equal(failures.length,0,failures.map(String).join('\n'));
 const screenshot=await send('Page.captureScreenshot',{format:'png'});writeFileSync('/tmp/documind-chat-resources-browser.png',Buffer.from(screenshot.data,'base64'));
 console.log('PASS: source-page highlighting and stale-hash guard; resource images/auth isolation, expired images, sanitized Markdown, attachment preview, drop/paste upload, metadata-only send, failed-upload guard.');
} finally {socket.close();await fetch(`${cdp}/json/close/${target.id}`).catch(()=>{});}
