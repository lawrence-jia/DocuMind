#!/usr/bin/env python3
"""Run the packaged app twice, with disposable PostgreSQL, Redis, S3 and a local streaming model."""
import argparse
import concurrent.futures as futures
import contextlib
import http.server
import json
import math
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
API = '/api/documind'
JAR = ROOT / 'backend/documind-L4-app/target/documind-L4-app-0.0.1-SNAPSHOT.jar'
QUESTION = 'latency'


def seed(suffix="", latency=200):
    return f"""
INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by,vector_enabled,keyword_enabled,init_status)
VALUES ('kb{suffix}','Cluster test{suffix}','bge-m3-1024','test_collection{suffix}','tester',true,true,'ready');
INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,enabled,chunk_version,published_parse_version)
VALUES ('doc{suffix}','kb{suffix}','Manual{suffix}','1','txt','tester',1,1,1);
INSERT INTO t_knowledge_chunk(id,kb_id,doc_id,chunk_index,content,created_by,start_offset,end_offset,parse_version)
VALUES ('source{suffix}','kb{suffix}','doc{suffix}',0,'latency objective is {latency} ms','tester',0,27,1);
INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding)
SELECT id,'test_collection{suffix}',content,'{{"doc_id":"doc{suffix}"}}',('[1'||repeat(',0',1023)||']')::vector FROM t_knowledge_chunk WHERE id='source{suffix}';
"""


def docker(*args, sql=None, env=None):
    return subprocess.check_output(['docker', *args], input=sql, text=True, env=env).strip()


def available_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


class Endpoint(http.server.ThreadingHTTPServer):
    request_queue_size = 64


class Model(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    calls = 0
    plans = 0
    planning = threading.Event()
    lock = threading.Lock()

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers['Content-Length']))
        if self.path in ('/keel', '/v1/systemone'):
            from keel_agent_check import jev_reply, model_reply
            if self.path == '/v1/systemone':
                result = jev_reply(json.loads(body))
            else:
                request = json.loads(body)
                assert request["max_tokens"] == 16384
                message = model_reply(request)
                if message is None:  # The active model call was cancelled by the stop test.
                    self.close_connection = True
                    return
                result = {'choices': [{'message': message}]}
            payload = json.dumps(result).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        if self.path in ('/v1/embeddings', '/v1/rerank'):
            request = json.loads(body)
            if not self.headers.get('Authorization', '').startswith('Bearer '):
                return self.send_error(401)
            if self.path == '/v1/embeddings':
                if 'dimensions' in request or request.get('model') != 'BAAI/bge-m3':
                    return self.send_error(400, 'Embedding configuration mismatch')
                data = [{'index': i, 'embedding': [1.] + [0.] * 1023} for i, _ in enumerate(request['input'])]
                payload = json.dumps({'data': data}).encode()
            else:
                results = [{'index': i, 'relevance_score': 1., 'document': {'text': text}}
                           for i, text in enumerate(request['documents'][:request['top_n']])]
                payload = json.dumps({'results': results}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        request = json.loads(body)
        if request.get('response_format', {}).get('type') == 'json_object':
            result = json.dumps({'decision': b'agent-check' not in body and b'agent-cancel' not in body})
            payload = json.dumps({'choices': [{'message': {'content': result}}]}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        final = request.get('reasoning_effort') == 'none' and request.get('stream')
        if final:
            assert self.path == '/v1/chat/completions' and not request.get('tools')
            assert request['max_tokens'] == 16384
            assert [m['role'] for m in request['messages']] == ['system', 'user']
            assert '200 ms' in request['messages'][-1]['content']
        action = None
        with Model.lock:
            if b'keep_evidence_ids' in body:
                Model.plans += 1
                # The planner sends a fresh snapshot on each step, never an accumulated transcript.
                state = json.loads(request['messages'][-1]['content'])
                if 'budget' not in state['tried']:
                    action = {'action': 'search', 'queries': ['budget']}
                elif not state['already_read']:
                    action = {'action': 'read', 'handles': ['chunk://1']}
                else:
                    action = {'action': 'finish', 'selected_handles': ['chunk://1']}
            else:
                Model.calls += 1
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Connection', 'close')
        self.close_connection = True
        self.end_headers()
        count = 600 if b'stall' in body else 40 if b'slow' in body else 6
        try:
            if final:
                delta = {'index': 0, 'delta': {'content': '200 ms [来源1]'}}
                self.wfile.write(('data: ' + json.dumps({'choices': [delta]}) + '\n\n').encode())
                count = 0
            elif action and b'agent-cancel' in body:
                Model.planning.set()
                count = 600
            elif action:
                delta = {'index': 0, 'delta': {'content': json.dumps(action)}}
                self.wfile.write(('data: ' + json.dumps({'choices': [delta]}) + '\n\n').encode())
                count = 0
            for _ in range(count):
                time.sleep(.05)
                self.wfile.write(b'data: {"choices":[{"index":0,"delta":{"content":"X"}}]}\n\n')
                self.wfile.flush()
            self.wfile.write(b'data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n')
        except (BrokenPipeError, ConnectionResetError):
            pass


def request(port, path, token='', body=None, timeout=35):
    payload = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(f'http://127.0.0.1:{port}{API}{path}', payload,
                                 {'Content-Type': 'application/json', 'Authorization': token})
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as error:
        return error


def api(port, path, token='', body=None):
    with request(port, path, token, body) as response:
        result = json.load(response)
    if 'data' not in result and result.get('message') not in ('success', None):
        raise AssertionError((path, result.get('message')))
    return result.get('data')


def frames(response):
    if 'text/event-stream' not in response.headers.get('Content-Type', ''):
        raise AssertionError((response.status, response.read(280).decode(errors='replace')))
    event = ''
    for raw in response:
        line = raw.decode().strip()
        if line.startswith('event:'):
            event = line[6:].strip()
        elif line.startswith('data:'):
            yield event, json.loads(line[5:])


def chat(port, token, text, rid, kb=False, conversation=None):
    body = dict(question=text, requestId=rid, directChat=not kb, kbIds=['kb'] if kb else [], attachmentIds=[])
    if conversation:
        body['conversationId'] = conversation
    return request(port, '/rag/v3/chat', token, body)


def resume(port, token, task):
    return request(port, '/rag/v3/resume?taskId=' + task, token)


def until(events, target):
    for name, data in events:
        if name == target:
            return data
        if name == 'error':
            raise AssertionError(data)
    raise AssertionError(f'connection closed before {target}')


def launch(stack, work, name, settings):
    port = available_port()
    log = stack.enter_context(open(work / (name + '.log'), 'w'))
    command = ['java', '-Xmx480m', '-XX:ActiveProcessorCount=4', '-Duser.timezone=UTC', '-jar', str(JAR),
               '--spring.config.location=file:../deploy/application.yml', f'--server.port={port}',
               f'--logging.file.name=../deploy/run/{name}.log', *settings]
    environment = {k: os.environ[k] for k in ('HOME', 'JAVA_HOME', 'PATH', 'LANG', 'TMPDIR') if k in os.environ}
    app = subprocess.Popen(command, cwd=work / 'backend', env=environment, stdout=log, stderr=subprocess.STDOUT)

    def stop():
        if app.poll() is None:
            app.terminate()
            try:
                app.wait(timeout=8)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()

    stack.callback(stop)
    for _ in range(120):
        if app.poll() is not None:
            break
        try:
            with request(port, '/health/live', timeout=1) as r:
                if r.status == 200:
                    print(f'{name} ready on {port}', flush=True)
                    return port, app
        except OSError:
            pass
        time.sleep(.5)
    raise RuntimeError(f'{name} failed to start')


def exercise(a, b, token, sql, kill_owner, levels):
    replay = api(b, '/rag/retrieval-feedback/kb/replay', token, {'question': QUESTION})
    for channel in ['kb/vector', 'kb/keyword']:
        assert [c['chunkId'] for c in replay['stages'][channel]] == ['source'], replay
    assert [c['chunkId'] for c in replay['sent']] == ['source'], replay
    with chat(a, token, QUESTION, 'online', kb=True) as response:
        events = frames(response)
        assert until(events, 'sources')['sources'] == replay['sent']
        until(events, 'finish')
    print('PASS online and replay citations agree', flush=True)

    # Read the stored trace on the peer, without executing a second planner on behalf of the live task.
    question = 'agent-check'
    planned = api(b, '/rag/retrieval-feedback/kb/replay', token, {'question': question})
    assert [r['action'] for r in planned['rounds']] == ['QUICK', 'EXPAND', 'PLAN_SEARCH', 'READ', 'FINISH'], planned
    before, plans = Model.calls, Model.plans
    with chat(a, token, question, 'agent', kb=True) as response:
        events = frames(response)
        task = until(events, 'meta')['taskId']
        assert until(events, 'sources')['sources'] == planned['sent']
        assert until(events, 'finish')['status'] == 'SUCCESS'
    for _ in range(60):
        runs = api(b, '/rag/traces/runs?taskId=' + task, token)['records']
        if runs and runs[0]['status'] == 'SUCCESS':
            nodes = api(b, '/rag/traces/runs/' + runs[0]['traceId'] + '/nodes', token)
            details = {n['nodeType']: json.loads(n['extraData'] or '{}') for n in nodes}
            if 'rounds' in details.get('RETRIEVAL', {}):
                break
        time.sleep(.1)
    else:
        raise AssertionError('missing completed retrieval trace on peer')
    for key in ('rounds', 'stages', 'stopReason', 'followUp'):
        assert details['RETRIEVAL'][key] == planned[key], key
    assert details['PROMPT']['sent'] == planned['sent']
    assert Model.calls == before + 1 and Model.plans == plans + 3
    print('PASS planner search/read/finish, replay matches stored trace and prompt on peer', flush=True)

    before, plans = Model.calls, Model.plans
    barrier = threading.Barrier(8)

    def concurrent_plan(i):
        barrier.wait(10)
        with chat((a, b)[i % 2], token, f'agent-check {i}', f'agent-{i}', kb=True) as response:
            events = frames(response)
            assert until(events, 'sources')['sources'] == planned['sent']
            done = until(events, 'finish')
            assert done['status'] == 'SUCCESS'
            return done['taskId']

    with futures.ThreadPoolExecutor(8) as pool:
        assert len(set(pool.map(concurrent_plan, range(8)))) == 8
    assert Model.calls == before + 8 and Model.plans == plans + 24
    print('PASS 8 concurrent agent runs across both nodes, 24 planning calls and 8 answers', flush=True)

    before, plans = Model.calls, Model.plans
    with chat(a, token, 'agent-cancel', 'agent-stop', kb=True) as response:
        events = frames(response)
        task = until(events, 'meta')['taskId']
        assert Model.planning.wait(8), 'planner never started'
        with chat(b, token, 'agent-cancel', 'agent-stop', kb=True) as duplicate:
            assert duplicate.status == 409 and json.load(duplicate)['data']['taskId'] == task
        api(b, '/rag/v3/stop?taskId=' + task, token, {})
        until(events, 'cancel')
    assert sql("SELECT status FROM t_chat_task WHERE request_id='agent-stop'") == 'CANCELLED'
    assert Model.calls == before and Model.plans == plans + 1
    print('PASS remote cancellation during planning, no duplicate planner or answer', flush=True)

    before = Model.calls
    gate = threading.Barrier(10)

    def race(i):
        gate.wait(10)
        with chat((a, b)[i % 2], token, 'race', 'race') as current:
            if current.status == 409:
                data = json.load(current)
                assert data['code'] == 'RAG_REQUEST_EXISTS'
                return data['data']['taskId']
            return until(frames(current), 'finish')['taskId']

    with futures.ThreadPoolExecutor(10) as pool:
        assert len(set(pool.map(race, range(10)))) == 1
    assert Model.calls == before + 1
    assert sql("SELECT count(*) FROM t_chat_task WHERE request_id='race'") == '1'
    print('PASS concurrent admission, 10 requests, 1 task, 1 model execution', flush=True)

    before = Model.calls
    with chat(a, token, 'slow', 'once') as first:
        events = frames(first)
        task = until(events, 'meta')['taskId']
        until(events, 'message')
        with chat(b, token, 'slow', 'once') as duplicate:
            assert duplicate.status == 409 and json.load(duplicate)['data']['taskId'] == task
        with resume(b, token, task) as second:
            live = frames(second)
            until(live, 'snapshot')
            until(events, 'replaced')
            with resume(a, token, task) as third:
                last = frames(third)
                until(last, 'snapshot')
                until(live, 'replaced')
                result = list(last)
                assert result[-1][0] == 'finish' and result[-1][1]['status'] == 'SUCCESS', result
                assert [p['content'] for e, p in result if e == 'snapshot'][-1] == 'X' * 40
    assert Model.calls == before + 1
    with resume(b, token, task) as done:
        terminal = frames(done)
        assert until(terminal, 'snapshot')['content'] == 'X' * 40
        until(terminal, 'finish')
    print('PASS shared login, duplicate, takeover A→B→A, replay, one model execution', flush=True)

    with chat(a, token, 'stall', 'stop') as current:
        events = frames(current)
        task = until(events, 'meta')['taskId']
        until(events, 'message')
        with resume(b, token, task) as other:
            live = frames(other)
            while not until(live, 'snapshot')['content']:
                pass
            started = time.monotonic()
            api(b, '/rag/v3/stop?taskId=' + task, token, {})
            until(live, 'cancel')
            print(f'PASS remote stop {(time.monotonic()-started)*1000:.0f}ms', flush=True)
    assert sql("SELECT status FROM t_chat_task WHERE request_id='stop'") == 'CANCELLED'

    def load(n, total):
        barrier = threading.Barrier(n)

        def once(i):
            if i < n:
                barrier.wait(10)
            start = time.monotonic()
            with chat((a, b)[i % 2], token, QUESTION, f'load-{n}-{total}-{i}', kb=True) as r:
                if 'text/event-stream' not in r.headers.get('Content-Type', ''):
                    error = json.load(r)
                    assert r.status == 429 and error.get('code') == 'RAG_BUSY', (r.status, error)
                    assert r.headers.get('Retry-After') == '1'
                    return None
                events = frames(r)
                until(events, 'message')
                first = time.monotonic() - start
                citations = until(events, 'sources')['sources']
                assert citations == replay['sent'], (citations, replay['sent'])
                assert until(events, 'finish')['status'] == 'SUCCESS'
                return first, time.monotonic() - start

        with futures.ThreadPoolExecutor(n) as pool:
            start = time.monotonic()
            success = [x for x in pool.map(once, range(total)) if x]
            duration = time.monotonic() - start
        assert len(success) >= (total if n <= 40 else 40), len(success)
        assert int(sql(f"SELECT count(*) FROM t_chat_task WHERE request_id LIKE 'load-{n}-{total}-%'")) == len(success)
        assert sql("SELECT count(*) FROM t_chat_task WHERE status='RUNNING'") == '0'

        def p95(index):
            return round(1000 * sorted(pair[index] for pair in success)[math.ceil(.95 * len(success)) - 1])

        print(f'n={n} total={total} success={len(success)} busy={total-len(success)} TTFT_p95_ms={p95(0)} '
              f'end_p95_ms={p95(1)} completed_per_s={len(success)/duration:.2f}', flush=True)

    for n in dict.fromkeys(levels):
        load(n, n)
    load(16, 160)
    assert sql("SELECT count(*) FROM t_chat_task WHERE id::bigint < 7000000000000000000") == '0'
    assert sql("SELECT count(*) FROM t_rag_trace_run WHERE id::bigint >= 7000000000000000000") != '0'
    with chat(a, token, 'stall', 'crash') as response:
        events = frames(response)
        meta = until(events, 'meta')
        task = meta['taskId']
        until(events, 'message')
        with resume(b, token, task) as other:
            live = frames(other)
            partial = until(live, 'snapshot')['content']
            while not partial:
                partial = until(live, 'snapshot')['content']
            start = time.monotonic()
            kill_owner()
            result = list(live)
            assert result[-1][0] == 'error', result
            assert sql("SELECT status || '/' || error_code FROM t_chat_task WHERE request_id='crash'") == 'FAILED/OWNER_LOST'
            assert sql("SELECT count(*) FROM t_chat_task WHERE status='RUNNING'") == '0'
            assert sql("SELECT count(*) FROM t_rag_trace_run WHERE status='RUNNING' AND task_id="
                       "(SELECT id FROM t_chat_task WHERE request_id='crash')") == '0'
            assert int(sql("SELECT length(m.content) FROM t_message m JOIN t_chat_task t "
                           "ON m.id=t.assistant_message_id WHERE t.request_id='crash'")) >= len(partial)
            print(f'PASS owner crash recovered in {time.monotonic()-start:.1f}s', flush=True)
    with chat(b, token, 'next', 'after-crash', conversation=meta['conversationId']) as response:
        result = until(frames(response), 'finish')
        assert result['taskId'] != task and result['conversationId'] == meta['conversationId']
        assert result['status'] == 'SUCCESS'
    print('PASS next turn on surviving node in same conversation', flush=True)


def main():
    if not __debug__:
        raise RuntimeError('Verification requires Python assertions')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--levels', default='1,5,10,20,50,100')
    parser.add_argument('--keel-jar', type=Path, help='Exercise the optional Keel module with an isolated server')
    args = parser.parse_args()
    levels = [int(n) for n in args.levels.split(',')]
    if not JAR.is_file() or not all(1 <= n <= 200 for n in levels):
        parser.error('Package the app first and specify levels between 1 and 200')
    with tempfile.TemporaryDirectory() as tmp, contextlib.ExitStack() as stack:
        work = Path(tmp)
        (work / 'backend').mkdir()
        deploy = work / 'deploy'
        deploy.mkdir()
        password = secrets.token_hex(16)
        env = dict(os.environ, POSTGRES_PASSWORD=password)

        def container(image, port, options=(), cmd=()):
            cid = docker('run', '--rm', '-d', '-p', f'127.0.0.1::{port}', *options, image, *cmd, env=env)
            stack.callback(docker, 'stop', '-t', '1', cid)
            return cid, docker('port', cid, f'{port}/tcp').rsplit(':', 1)[1]

        pg, db_port = container('pgvector/pgvector:pg16', 5432, ['-e', 'POSTGRES_PASSWORD'])
        _, redis = container('redis:7.0-alpine', 6379, cmd=['redis-server', '--requirepass', password])
        _, store = container('rustfs/rustfs:1.0.0-alpha.72', 9000,
                             ['-e', 'RUSTFS_ACCESS_KEY=cluster-test', '-e', 'RUSTFS_SECRET_KEY=' + password], ['/data'])
        model = Endpoint(('127.0.0.1', 0), Model)
        threading.Thread(target=model.serve_forever, daemon=True).start()
        stack.callback(model.server_close)
        stack.callback(model.shutdown)
        values = ['DB_PASSWORD', 'REDIS_PASSWORD', 'RUSTFS_SECRET_KEY', 'APP_ADMIN_PASSWORD',
                  'SILICONFLOW_API_KEY', 'DOCREADER_API_KEY', 'CHAT_API_KEY']
        (deploy / '.env').write_text('RUSTFS_ACCESS_KEY=cluster-test\n' + ''.join(f'{k}={password}\n' for k in values))
        # Never import local model credentials or send test fixtures to a configured provider.
        config = (ROOT / 'deploy/application.yml').read_text()
        config = '\n'.join(line for line in config.splitlines() if '.config/documind/jev.properties' not in line) + '\n'
        config = config.replace('5433/documind_bench1000', db_port + '/postgres').replace('port: 6380', 'port: ' + redis)
        config = config.replace('127.0.0.1:9010', '127.0.0.1:' + store).replace('bench1000', 'chat-verification')
        config = config.replace('https://api.siliconflow.cn/v1', f'http://127.0.0.1:{model.server_port}/v1')
        config = config.replace('127.0.0.1:3425', f'127.0.0.1:{model.server_port}')
        if any(original in config for original in ('https://', 'bench1000', '127.0.0.1:5433', 'port: 6380', '127.0.0.1:9010')):
            raise RuntimeError('Unable to isolate the test deployment')
        (deploy / 'application.yml').write_text(config)
        settings = ['--rag.jev.enabled=true', '--rag.jev.protocol=openai-chat',
                    '--rag.chat.retrieval-diagnostics-enabled=true', '--rag.chat.statistical-pass-enabled=false', '--rag.chat.max-concurrent-tasks=4', '--rag.chat.max-queued-tasks=16',
                    '--rag.chat.summary-enabled=false', '--rag.cluster.enabled=true']

        def sql(query):
            return docker('exec', '-i', pg, 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', sql=query)

        try:
            if args.keel_jar:
                import sys
                from keel_agent_check import verify
                verify(sys.modules[__name__], stack, work, args.keel_jar.resolve(), pg, db_port, password,
                       settings, sql, model.server_port)
                return
            a, owner = launch(stack, work, 'owner', settings)
            sql(seed())
            b, _ = launch(stack, work, 'peer', settings)
            token = api(a, '/auth/login', body={'username': 'admin', 'password': password})['token']
            exercise(a, b, token, sql, owner.kill, levels)
            for log in work.glob('*.log'):
                if 'duplicate key value violates unique constraint "t_rag_trace_' in log.read_text():
                    raise AssertionError('Trace ID collision detected')
        except Exception:
            for log in work.glob('*.log'):
                lines = log.read_text().replace(password, '***').splitlines()
                print(log.name, '\n'.join(line[:300] for line in lines if 'ERROR' in line or 'Caused by:' in line)[-1600:])
            raise


if __name__ == '__main__':
    main()
