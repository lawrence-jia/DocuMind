import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { webcrypto } from "node:crypto";
import test from "node:test";
import ts from "typescript";
import { create } from "zustand";

const compile = async (path) => ts.transpileModule(await readFile(new URL(path, import.meta.url), "utf8"), {
  compilerOptions: { module: ts.ModuleKind.ES2022, target: ts.ScriptTarget.ES2022 }
}).outputText;
const load = (source) => import(`data:text/javascript;base64,${Buffer.from(source).toString("base64")}`);
const streamModule = await load(await compile("../src/hooks/useStreamResponse.ts"));
const { groupSources, sourceExcerpt } = await load(await compile("../src/components/chat/sourceUtils.ts"));
const { citationRemark } = await load(await compile("../src/components/chat/citationRemark.ts"));
const errors = [];
const mock = {
  create, toast: { error: (message) => errors.push(message), success() {} },
  listMessages: async () => [], listSessions: async () => [],
  deleteSessionRequest: async () => {}, renameSessionRequest: async () => {},
  listKnowledgeBases: async () => [{ id: 42, name: "知识" }], stopTask: async () => {},
  ...streamModule, storage: { getToken: () => "token" }
};
globalThis.__chatMock = mock;
globalThis.crypto ??= webcrypto;
let storeSource = await compile("../src/stores/chatStore.ts");
storeSource = storeSource.replace(/^import .*?;\s*$/gm, "")
  .replace('import.meta.env.VITE_API_BASE_URL', '"/api/documind"');
storeSource = `const { create, toast, listMessages, listSessions, deleteSessionRequest, renameSessionRequest, listKnowledgeBases, stopTask, createStreamResponse, StreamRequestError, storage } = globalThis.__chatMock;\n${storeSource}`;
function sse() {
  let controller;
  const body = new ReadableStream({ start(c) { controller = c; } });
  return {
    response: new Response(body, { headers: { "Content-Type": "text/event-stream" } }),
    send(event, payload) { controller.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify(payload)}\n\n`)); },
    close() { controller.close(); }
  };
}

// The store uses these delegates so each test can control asynchronous responses.
// Re-load it with stable wrappers rather than rebinding module imports.
const delegates = { ...mock };
for (const name of ["listMessages", "listSessions", "listKnowledgeBases", "stopTask"]) {
  delegates[name] = (...args) => mock[name](...args);
}
globalThis.__chatMock = delegates;
const store = await load(storeSource);
const { mapHistoryMessage } = store;
const get = () => store.useChatStore.getState();
const tick = () => new Promise((resolve) => setTimeout(resolve, 0));
async function reset() {
  get().disposeChat();
  errors.length = 0;
  mock.listMessages = async () => [];
  mock.listSessions = async () => [];
  mock.listKnowledgeBases = async () => [{ id: 42, name: "知识" }];
  mock.stopTask = async () => {};
  await get().fetchKnowledgeBases();
  get().toggleKnowledgeBase("42");
}

test("source documents retain citation numbers and legacy fallbacks", () => {
  const sources = [
    { index: 1, kbId: "k", docId: "d", chunkId: "a", snippet: "文档内容😀", docName: "指南.pdf", fileType: "pdf" },
    { index: 3, kbId: "k", docId: "d", chunkId: "b", snippet: "第二段" },
    { index: 5, kbId: "k", docId: "old", chunkId: "c", snippet: "旧引用" }
  ];
  const documents = groupSources(sources);
  assert.equal(documents.length, 2);
  assert.equal(documents[0].name, "指南.pdf");
  assert.deepEqual(documents[0].sources.map((source) => source.index), [1, 3]);
  assert.equal(documents[1].name, "文档 old");
  assert.equal(sourceExcerpt(sources[0], 3), "文档内…");
  assert.deepEqual(groupSources([]), []);
});

test("only known citation text outside links and code becomes interactive", () => {
  const tree = { type: "root", children: [
    { type: "paragraph", children: [
      { type: "text", value: "参考[来源1]和[来源999]、[来源3]" },
      { type: "inlineCode", value: "[来源1]" },
      { type: "link", url: "https://example.com", children: [{ type: "text", value: "[来源1]" }] }
    ] },
    { type: "code", value: "[来源1]" }
  ] };
  citationRemark(new Set([1, 3]), "#ref-")()(tree);
  const nodes = tree.children[0].children;
  assert.deepEqual(nodes.filter((node) => node.type === "link").map((node) => node.url), ["#ref-1", "#ref-3", "https://example.com"]);
  assert.ok(nodes.some((node) => node.value?.includes("[来源999]")));
  assert.equal(nodes.find((node) => node.type === "inlineCode").value, "[来源1]");
  assert.equal(tree.children[1].value, "[来源1]");
});

test("sending requires an explicitly selected available knowledge base", async () => {
  await reset();
  get().clearKnowledgeBases();
  let calls = 0;
  globalThis.fetch = async () => { calls++; throw new Error("unexpected"); };
  await get().sendMessage("问题");
  assert.equal(calls, 0);
  assert.deepEqual(get().messages, []);
  assert.match(errors.at(-1), /选择知识库/);
});

test("POST sends one request with JSON body and does not retry", async () => {
  let calls = 0;
  globalThis.fetch = async (url, init) => {
    calls++;
    assert.equal(url, "/api/documind/rag/v3/chat");
    assert.equal(init.method, "POST");
    assert.equal(init.headers.Authorization, "token");
    const body = JSON.parse(init.body);
    assert.equal(body.question, "问题 & ?");
    assert.deepEqual(body.kbIds, ["42"]);
    assert.match(body.requestId, /^[\da-f-]{36}$/);
    throw new Error("network");
  };
  await reset();
  await get().sendMessage("问题 & ?");
  assert.equal(calls, 1);
  assert.equal(get().isStreaming, false);
  assert.equal(get().messages.at(-1).status, "error");
});

test("HTTP 200 JSON errors preserve business error message", async () => {
  await reset();
  globalThis.fetch = async () => Response.json({ code: "BAD_REQUEST", message: "业务失败" });
  await get().sendMessage("问题");
  assert.equal(get().isStreaming, false);
  assert.equal(get().messages.at(-1).errorMessage, "业务失败");
});

test("EOF without a terminal event is an error", async () => {
  await reset();
  globalThis.fetch = async () => new Response('event: message\ndata: {"type":"response","delta":"片段"}\n\n', { headers: { "Content-Type": "text/event-stream" } });
  await get().sendMessage("问题");
  assert.equal(get().messages.at(-1).content, "片段");
  assert.equal(get().messages.at(-1).status, "error");
  assert.match(get().messages.at(-1).errorMessage, /未收到生成终态/);
  assert.equal(get().isStreaming, false);
});

test("meta changes message ID without breaking delta, sources, or finish", async () => {
  await reset();
  const input = sse();
  globalThis.fetch = async () => input.response;
  const pending = get().sendMessage("问题");
  input.send("meta", { conversationId: "c1", taskId: "t1", messageId: "m1" });
  input.send("message", { type: "response", delta: "回答" });
  input.send("sources", { sources: [{ index: 1, kbId: 42, docId: "d", chunkId: "p", snippet: "<b>文本</b>", distance: 0.1 }] });
  input.send("finish", { conversationId: "c1", taskId: "t1", messageId: "m1", status: "SUCCESS" });
  await pending;
  assert.equal(get().messages.at(-1).id, "m1");
  assert.equal(get().messages.at(-1).content, "回答");
  assert.equal(get().messages.at(-1).sources[0].snippet, "<b>文本</b>");
  assert.equal(get().messages.at(-1).status, "done");
  assert.equal(get().isStreaming, false);
  assert.equal(get().sessionNavigation, "c1");
  get().clearSessionNavigation();
  assert.equal(get().sessionNavigation, null);
});

test("aborted old stream cannot mutate the new conversation", async () => {
  await reset();
  const input = sse();
  globalThis.fetch = async () => input.response;
  const pending = get().sendMessage("旧问题");
  await tick();
  await get().createSession();
  // A mock stream may still emit after abort; callbacks must reject it.
  input.send("meta", { conversationId: "old", taskId: "t", messageId: "m" });
  input.send("message", { type: "response", delta: "旧内容" });
  input.send("finish", { status: "SUCCESS" });
  await pending;
  assert.equal(get().currentSessionId, null);
  assert.deepEqual(get().messages, []);
});

test("stale history response cannot replace a newer selection", async () => {
  await reset();
  let resolveOld;
  mock.listMessages = (id) => id === "old" ? new Promise((resolve) => { resolveOld = resolve; }) : Promise.resolve([{ id: 2, role: "assistant", content: "新", status: "SUCCESS" }]);
  const old = get().selectSession("old");
  await get().selectSession("new");
  resolveOld([{ id: 1, role: "assistant", content: "旧", status: "FAILED" }]);
  await old;
  assert.equal(get().currentSessionId, "new");
  assert.equal(get().messages[0].content, "新");
});

test("history maps statuses and restores sources", () => {
  const base = { id: 1, role: "assistant", content: "x", vote: null, sources: [{ index: 1, snippet: "引用" }] };
  for (const [status, expected] of [["RUNNING", "streaming"], ["SUCCESS", "done"], ["FAILED", "error"], ["CANCELLED", "cancelled"], [null, "done"]]) {
    const message = mapHistoryMessage({ ...base, status, errorMessage: "原因", taskId: "t" });
    assert.equal(message.status, expected);
    assert.equal(message.sources[0].snippet, "引用");
    assert.equal(message.errorMessage, "原因");
  }
});

test("409 duplicate reads existing history rather than retrying", async () => {
  await reset();
  let calls = 0;
  mock.listMessages = async () => [{ id: 7, role: "assistant", content: "已有回答", status: "SUCCESS" }];
  globalThis.fetch = async () => { calls++; return Response.json({ code: "RAG_REQUEST_EXISTS", message: "请求已存在", data: { conversationId: "existing" } }, { status: 409 }); };
  await get().sendMessage("问题");
  await tick();
  assert.equal(calls, 1);
  assert.equal(get().currentSessionId, "existing");
  assert.equal(get().messages[0].content, "已有回答");
});

test("stop timeout aborts and refreshes persisted history", async () => {
  await reset();
  const input = sse();
  globalThis.fetch = async () => input.response;
  mock.listMessages = async () => [{ id: "m", role: "assistant", content: "已保存", status: "CANCELLED" }];
  const pending = get().sendMessage("问题");
  input.send("meta", { conversationId: "c", taskId: "t", messageId: "m" });
  await tick();
  const realSetTimeout = globalThis.setTimeout;
  const realClearTimeout = globalThis.clearTimeout;
  let fireTimeout;
  try {
    globalThis.setTimeout = (callback, ms) => ms === 8000 ? (fireTimeout = callback, 123) : realSetTimeout(callback, ms);
    globalThis.clearTimeout = (id) => { if (id !== 123) realClearTimeout(id); };
    get().cancelGeneration();
    await tick();
    assert.equal(get().cancelRequested, true);
    fireTimeout();
    await tick();
    assert.equal(get().isStreaming, false);
    assert.equal(get().messages[0].content, "已保存");
    assert.equal(get().messages[0].status, "cancelled");
    input.send("finish", { status: "SUCCESS" });
    await pending;
    assert.equal(get().messages[0].status, "cancelled");
  } finally {
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
  }
});

test("stop failure permits retry and cancel is terminal", async () => {
  await reset();
  const input = sse();
  globalThis.fetch = async () => input.response;
  let count = 0;
  mock.stopTask = async () => { if (++count === 1) throw new Error("停止失败"); };
  const pending = get().sendMessage("问题");
  input.send("meta", { conversationId: "c", taskId: "t", messageId: "m" });
  await tick();
  get().cancelGeneration();
  await tick();
  assert.equal(get().cancelRequested, false);
  assert.equal(get().isStreaming, true);
  get().cancelGeneration();
  await tick();
  assert.equal(count, 2);
  input.send("cancel", { conversationId: "c", taskId: "t", messageId: "m", status: "CANCELLED" });
  await pending;
  assert.equal(get().messages.at(-1).status, "cancelled");
  assert.equal(get().isStreaming, false);
});

test("transport EOF after acceptance reconciles a committed success from history", async () => {
  await reset();
  let requests = 0;
  mock.listMessages = async () => [{ id: "committed", role: "assistant", content: "完整的已保存回答", status: "SUCCESS", sources: [] }];
  globalThis.fetch = async () => {
    requests++;
    if (requests === 2) return Response.json({ message: "已结束" }, { status: 404 });
    return new Response('event: meta\ndata: {"conversationId":"saved","taskId":"t","messageId":"committed"}\n\nevent: message\ndata: {"type":"response","delta":"部分"}\n\n', { headers: { "Content-Type": "text/event-stream" } });
  };
  await get().sendMessage("问题");
  await tick();
  assert.equal(requests, 2);
  assert.equal(get().messages.at(-1).content, "完整的已保存回答");
  assert.equal(get().messages.at(-1).status, "done");
});

test("running historical work cannot start another generation", async () => {
  await reset();
  mock.listMessages = async () => [{ id: "background", role: "assistant", content: "", status: "RUNNING" }];
  let requests = 0;
  globalThis.fetch = async () => { requests++; throw new Error("unexpected generation"); };
  await get().selectSession("background-session");
  get().toggleKnowledgeBase("42");
  await get().sendMessage("不应开始的新任务");
  assert.equal(requests, 0);
  assert.match(errors.at(-1), /后台任务/);
  get().disposeChat();
});

test("running history is refreshed to its durable terminal state without reconnecting SSE", async () => {
  await reset();
  let loads = 0;
  mock.listMessages = async () => [{ id: "pending-message", role: "assistant", content: "部分文本", status: ++loads === 1 ? "RUNNING" : "FAILED" }];
  const realSetTimeout = globalThis.setTimeout;
  const realClearTimeout = globalThis.clearTimeout;
  let poll;
  try {
    globalThis.setTimeout = (callback, ms) => ms === 2000 ? (poll = callback, 456) : realSetTimeout(callback, ms);
    globalThis.clearTimeout = (id) => { if (id !== 456) realClearTimeout(id); };
    await get().selectSession("pending-session");
    assert.equal(get().messages[0].status, "streaming");
    assert.equal(get().isStreaming, false);
    poll();
    await tick();
    assert.equal(get().messages[0].status, "error");
    assert.equal(loads, 2);
    await get().createSession();
    poll();
    await tick();
    assert.equal(loads, 2);
    assert.deepEqual(get().messages, []);
  } finally {
    get().disposeChat();
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
  }
});

test("reconnect uses GET and accepts a persisted snapshot after higher live sequence numbers", async () => {
  await reset();
  const calls = [];
  const meta = { conversationId: "conv", taskId: "task", messageId: "m" };
  globalThis.fetch = async (url, init) => {
    calls.push([url, init.method, init.headers.Authorization]);
    const stream = sse();
    stream.send("meta", meta);
    if (calls.length === 1) {
      stream.send("message", { type: "response", delta: "部分", sequence: 8 });
    } else {
      stream.send("snapshot", { taskId: "task", content: "完整答案", sequence: 1 });
      stream.send("sources", { sources: [{ index: 1, snippet: "证据" }] });
      stream.send("finish", { ...meta, status: "SUCCESS" });
    }
    stream.close();
    return stream.response;
  };
  await get().sendMessage("问题");
  assert.deepEqual(calls, [
    ["/api/documind/rag/v3/chat", "POST", "token"],
    ["/api/documind/rag/v3/resume?taskId=task", "GET", "token"]
  ]);
  const message = get().messages.at(-1);
  assert.equal(message.content, "完整答案");
  assert.equal(message.sources[0].snippet, "证据");
  assert.equal(message.status, "done");
});

test("history resumes a running task, ignores duplicate deltas and yields to a newer subscription", async () => {
  await reset();
  const input = sse();
  const calls = [];
  mock.listMessages = async () => [{ id: "m", taskId: "t", role: "assistant", content: "旧", status: "RUNNING" }];
  globalThis.fetch = async (url, init) => {
    calls.push([url, init.method]);
    return input.response;
  };
  await get().selectSession("conv");
  input.send("meta", { conversationId: "conv", taskId: "t", messageId: "m" });
  input.send("snapshot", { taskId: "t", content: "新", sequence: 3 });
  input.send("message", { type: "response", delta: "新", sequence: 3 });
  input.send("message", { type: "response", delta: "答案", sequence: 5 });
  input.send("replaced", { taskId: "t" });
  await tick();
  assert.deepEqual(calls, [["/api/documind/rag/v3/resume?taskId=t", "GET"]]);
  assert.equal(get().messages[0].content, "新答案");
  assert.equal(get().isStreaming, false);
  assert.equal(get().messages[0].status, "streaming");
  assert.deepEqual(errors, []);
});
