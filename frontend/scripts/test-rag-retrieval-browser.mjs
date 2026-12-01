// Start Vite on 15173 and a disposable Chrome CDP session on 19222.
// Set DOCUMIND_TEST_BACKEND_PORT to the Vite proxy target if localhost:9090 is in use.
import assert from "node:assert/strict";
import { createServer } from "node:http";

const vite = process.env.DOCUMIND_BROWSER_URL || "http://127.0.0.1:15173";
const cdp = process.env.DOCUMIND_BROWSER_CDP || "http://127.0.0.1:19222";
const backendPort = Number(process.env.DOCUMIND_TEST_BACKEND_PORT || 9090);
let chatBody, stream, target, socket;
const event = (name, data) => stream.write(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`);
const server = createServer(async (req, res) => {
  const path = new URL(req.url, vite).pathname.replace("/api/documind", "");
  if (path === "/rag/v3/chat") {
    let body = "";
    for await (const part of req) body += part;
    chatBody = JSON.parse(body);
    stream = res;
    res.writeHead(200, { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" });
    event("meta", {
      taskId: chatBody.directChat ? "direct-task" : "task",
      messageId: chatBody.directChat ? "direct-reply" : "reply",
      conversationId: "chat"
    });
    event("progress", { stage: chatBody.directChat ? "answer" : "understand" });
    return;
  }
  let data = [];
  if (path === "/user/me") data = { userId: "member", username: "member", role: "user", preferences: {} };
  if (path === "/rag/knowledge-bases") data = [{ id: "alpha", name: "甲知识库" }, { id: "beta", name: "乙知识库" }];
  res.writeHead(200, { "Content-Type": "application/json" });
  res.end(JSON.stringify({ code: "0", data }));
});
const listening = new Promise((resolve, reject) => {
  server.once("error", reject);
  server.listen(backendPort, resolve);
});
try {
  await listening;
  target = await (await fetch(`${cdp}/json/new?about:blank`, { method: "PUT" })).json();
  socket = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
  let serial = 0;
  const pending = new Map();
  socket.onmessage = ({ data }) => {
    const entry = JSON.parse(data);
    const handler = pending.get(entry.id);
    if (!handler) return;
    pending.delete(entry.id);
    if (entry.error) handler.reject(entry.error);
    else handler.resolve(entry.result);
  };
  const send = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++serial;
    pending.set(id, { resolve, reject });
    socket.send(JSON.stringify({ id, method, params }));
  });
  const evaluate = async (expression) => {
    const result = await send("Runtime.evaluate", { expression, returnByValue: true });
    assert.equal(result.exceptionDetails, undefined, JSON.stringify(result.exceptionDetails));
    return result.result.value;
  };
  const until = async (expression) => {
    const deadline = Date.now() + 12000;
    while (Date.now() < deadline) {
      if (await evaluate(`Boolean(${expression})`)) return;
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    assert.fail(`Timed out: ${expression}\n${await evaluate("document.body.innerText")}`);
  };
  await send("Page.enable");
  await send("Page.addScriptToEvaluateOnNewDocument", {
    source: "localStorage.setItem('documind_token','rag-test');localStorage.setItem('documind_user',JSON.stringify({userId:'member',username:'member',role:'user'}));"
  });
  await send("Page.navigate", { url: `${vite}/chat` });
  const trigger = "document.querySelector('[aria-label=选择检索知识库]')";
  const sendButton = "document.querySelector('button[aria-label=发送消息]')";
  await until(`${trigger} && !${trigger}.disabled && ${sendButton}`);
  await evaluate("document.querySelector('textarea').focus()");
  await send("Input.insertText", { text: "比较两个知识库的内容" });
  assert.equal(await evaluate(`${sendButton}.disabled`), true);
  await send("Input.dispatchKeyEvent", { type: "keyDown", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  await send("Input.dispatchKeyEvent", { type: "keyUp", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  assert.equal(await evaluate("document.querySelector('textarea').value"), "比较两个知识库的内容");
  await evaluate(`${trigger}.focus()`);
  await send("Input.dispatchKeyEvent", { type: "keyDown", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  await send("Input.dispatchKeyEvent", { type: "keyUp", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  await until("document.querySelectorAll('[role=menuitemcheckbox]').length === 2");
  await evaluate("document.querySelectorAll('[role=menuitemcheckbox]')[0].click()");
  await evaluate("document.querySelectorAll('[role=menuitemcheckbox]')[1].click()");
  await until(`${trigger}.innerText.includes('甲知识库、乙知识库')`);
  await send("Input.dispatchKeyEvent", { type: "keyDown", key: "Escape", code: "Escape", windowsVirtualKeyCode: 27 });
  await send("Input.dispatchKeyEvent", { type: "keyUp", key: "Escape", code: "Escape", windowsVirtualKeyCode: 27 });
  await until("!document.querySelector('button[aria-label=发送消息]').disabled");
  await evaluate("document.querySelector('button[aria-label=发送消息]').click()");
  await until("document.body.innerText.includes('正在理解问题')");
  assert.deepEqual(chatBody.kbIds, ["alpha", "beta"]);
  assert.equal(chatBody.conversationId, undefined);
  await until(`location.pathname === '/chat/chat' && ${trigger}.innerText.includes('甲知识库、乙知识库')`);
  event("progress", { stage: "retrieve" });
  await until("document.body.innerText.includes('正在检索知识库')");
  event("progress", { stage: "answer" });
  await until("document.body.innerText.includes('正在组织回答')");
  event("message", { type: "response", delta: "已对比两库资料。[来源1] [来源2]" });
  event("sources", { sources: [
    { index: 1, kbId: "alpha", docId: "doc-a", chunkId: "chunk-a", docName: "甲.pdf", snippet: "甲证据" },
    { index: 2, kbId: "beta", docId: "doc-b", chunkId: "chunk-b", docName: "乙.pdf", snippet: "乙证据" }
  ] });
  event("finish", {});
  stream.end();
  await until("document.body.innerText.includes('已对比两库资料') && document.body.innerText.includes('参考来源')");
  assert.equal(await evaluate("document.body.innerText.includes('正在组织回答')"), false);
  await until(`!${trigger}.disabled`);
  await evaluate(`${trigger}.focus()`);
  await send("Input.dispatchKeyEvent", { type: "keyDown", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  await send("Input.dispatchKeyEvent", { type: "keyUp", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  await until("Array.from(document.querySelectorAll('[role=menuitem]')).some(item => item.textContent === '直接对话')");
  await evaluate("Array.from(document.querySelectorAll('[role=menuitem]')).find(item => item.textContent === '直接对话').click()");
  await until(`${trigger}.innerText.includes('直接对话')`);
  await evaluate("document.querySelector('textarea').focus()");
  await send("Input.insertText", { text: "直接回答这个问题" });
  await until("!document.querySelector('button[aria-label=发送消息]').disabled");
  await evaluate("document.querySelector('button[aria-label=发送消息]').click()");
  await until("document.body.innerText.includes('正在组织回答')");
  assert.equal(chatBody.directChat, true);
  assert.deepEqual(chatBody.kbIds, []);
  event("message", { type: "response", delta: "这是直接对话回答。" });
  event("finish", {});
  stream.end();
  await until("document.body.innerText.includes('这是直接对话回答。')");
  await evaluate("Array.from(document.querySelectorAll('button')).find(button => button.textContent.trim() === '新建对话').click()");
  await until(`location.pathname === '/chat' && ${trigger}.innerText.includes('选择知识库')`);
  console.log("PASS: empty scope blocked, explicit scope retained after first send, direct chat, cross-library citations, and new-chat reset.");
} finally {
  stream?.end();
  socket?.close();
  if (target) await fetch(`${cdp}/json/close/${target.id}`).catch(() => {});
  server.closeAllConnections();
  server.close();
}
