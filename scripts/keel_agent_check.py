"""Optional end-to-end verification, run via verify-chat-cluster.py --keel-jar."""
import base64
import json
import os
import secrets
import subprocess
import threading
import time
import urllib.request

planning = threading.Event()
release = threading.Event()
answer_ready = threading.Event()
withdrawn = threading.Event()


def model_reply(body):
    """Control model decisions while running real gRPC, retrieval, callbacks and persistence."""
    messages = body['messages']
    data = json.JSONDecoder().raw_decode(messages[1]['content'])[0]
    question = data['question']
    if question == 'mixed':
        assert [m['content'] for m in data['history']] == ['latency', 'XXXXXX']
    if question == 'handoff':
        assert [m['content'] for m in data['history']] == ['latency', '200 ms [来源1]']
    if question == 'stop':
        planning.set()
        assert release.wait(18)
        return None
    calls = [msg['name'] for msg in messages if msg['role'] == 'tool']
    if question == 'uncited':
        return {'content': 'No evidence [来源99]'}
    if body.get('tools'):
        assert {t['function']['name'] for t in body['tools']} == {'search', 'read', 'assess'}
        sequence = [('search', {'query': 'latency'}), ('read', {'source': 1, 'focus': 'ms'}), ('assess', {})]
        if question == 'handoff':
            sequence.append(('search', {'query': 'more'}))
        if len(calls) < len(sequence):
            name, args = sequence[len(calls)]
            return {'content': '', 'tool_calls': [{'id': 'op' + str(len(calls)), 'type': 'function',
                    'function': {'name': name, 'arguments': json.dumps(args)}}]}
    evidence = messages[1]['content'].split('<contexts>')[-1]
    assert ('200 ms' in evidence) == (question != 'second-kb')
    assert ('120 ms' in evidence) == (question in ('second-kb', 'both'))
    if question == 'withdraw':
        answer_ready.set()
        assert withdrawn.wait(10)
    if question == 'both':
        return {'content': 'Latency differs by 80 ms [来源1][来源2]'}
    return {'content': ('120' if question == 'second-kb' else '200') + ' ms [来源1]'}


def verify(h, stack, work, jar, pg, db_port, password, settings, sql, model_port):
    assert jar.is_file(), jar
    http, grpc, hook = h.available_port(), h.available_port(), h.available_port()
    admin, callback = secrets.token_hex(32), secrets.token_hex(32)
    for _ in range(60):
        if subprocess.call(['docker', 'exec', pg, 'pg_isready', '-q', '-h', '127.0.0.1', '-U', 'postgres']) == 0:
            break
        time.sleep(.25)
    h.docker('exec', pg, 'createdb', '-U', 'postgres', 'keel')
    env = {k: os.environ[k] for k in ('HOME', 'JAVA_HOME', 'PATH', 'LANG', 'TMPDIR') if k in os.environ}
    env.update(KEEL_PORT=str(http), KEEL_GRPC_PORT=str(grpc), KEEL_ADMIN_TOKEN=admin,
               KEEL_MASTER_KEY=base64.b64encode(os.urandom(32)).decode(),
               KEEL_DB_URL=f'jdbc:postgresql://127.0.0.1:{db_port}/keel', KEEL_DB_USER='postgres',
               KEEL_DB_PASSWORD=password, KEEL_MODEL='test', KEEL_MODEL_URL=f'http://127.0.0.1:{model_port}/keel')
    log = stack.enter_context(open(work / 'keel.log', 'w'))
    server = subprocess.Popen(['java', '-Xmx384m', '-XX:ActiveProcessorCount=2', '-jar', str(jar)],
                              cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT)

    def stop():
        server.terminate()
        try:
            server.wait(timeout=8)
        except subprocess.TimeoutExpired:
            server.kill()
            server.wait()

    stack.callback(stop)

    def keel(path, method='GET', data=None):
        body = json.dumps(data).encode() if data else None
        req = urllib.request.Request(f'http://127.0.0.1:{http}/api/keel' + path, body,
                                     {'Authorization': 'Bearer ' + admin, 'Content-Type': 'application/json'},
                                     method=method)
        with urllib.request.urlopen(req, timeout=5) as r:
            return json.load(r).get('data')

    for _ in range(80):
        try:
            if keel('/health')['status'] == 'UP':
                break
        except OSError:
            time.sleep(.25)
    else:
        raise RuntimeError('Keel start failed')
    route = dict(departmentId='documind', hookAddress=f'127.0.0.1:{hook}')
    agent = keel('/agents', 'POST', route)['agentId']
    token = keel('/admin/departments/documind/token', 'PUT')['token']
    keel('/admin/hook-services', 'PUT', dict(route, token=callback))
    with (work / 'deploy/.env').open('a') as out:
        print(f'keel.service-token={token}\nkeel.hooks.agent-id={agent}\nkeel.hooks.token={callback}', file=out)
    base = [*settings, f'--keel.port={grpc}']
    a, _ = h.launch(stack, work, 'owner', [*base, '--keel.hooks.port=0'])
    sql(h.seed())
    b, _ = h.launch(stack, work, 'peer', [*base, f'--keel.hooks.port={hook}'])
    user = h.api(a, '/auth/login', body={'username': 'admin', 'password': password})['token']
    assert h.api(a, '/rag/v3/modes', user) == ['QUICK', 'AGENT']

    def rows(query):
        return h.docker('exec', '-i', pg, 'psql', '-XAtq', '-U', 'postgres', '-d', 'keel', sql=query)

    def chat(text, rid, conversation=None, ids=('kb',), mode='AGENT'):
        body = dict(question=text, kbIds=ids, requestId=rid, mode=mode)
        if conversation:
            body['conversationId'] = conversation
        return h.request(a, '/rag/v3/chat', user, body, timeout=65)

    with h.chat(a, user, 'latency', 'fast', kb=True) as response:
        fast = list(h.frames(response))
        assert fast[-1][0] == 'finish', fast
    assert rows('select count(*) from t_keel_run') == '0'
    with chat('latency', 'fast', mode='QUICK') as r:
        assert r.status == 409 and json.load(r)['data']['taskId'] == dict(fast)['meta']['taskId']
    with chat('latency', 'fast') as r:
        assert '已用于其他问答请求' in json.load(r)['message']
    print('PASS QUICK bypasses Keel, old request fingerprint and mode conflict', flush=True)
    with chat('latency', 'smart') as r:
        reply = list(h.frames(r))
    assert reply[-1][0] == 'finish', reply
    meta = dict(reply)['meta']
    assert '200 ms [来源1]' == ''.join(d['delta'] for event, d in reply if event == 'message')
    assert [c['chunkId'] for c in dict(reply)['sources']['sources']] == ['source']
    assert rows('select request_id from t_keel_run') == meta['taskId']
    with chat('latency', 'smart') as r:
        assert r.status == 409 and json.load(r)['data']['taskId'] == meta['taskId']
    assert h.Model.plans == 0
    with h.resume(b, user, meta['taskId']) as r:
        assert dict(h.frames(r))['sources'] == dict(reply)['sources']
    for _ in range(60):
        runs = h.api(b, '/rag/traces/runs?taskId=' + meta['taskId'], user)['records']
        if runs and runs[0]['status'] == 'SUCCESS':
            nodes = h.api(b, '/rag/traces/runs/' + runs[0]['traceId'] + '/nodes', user)
            trace = next(json.loads(n['extraData']) for n in nodes if n['nodeType'] == 'AGENT')
            assert trace['tools'] == ['search', 'read', 'assess'] and trace['sent'] == dict(reply)['sources']['sources']
            assert trace['runs'] == [rows('select id from t_keel_run')]
            break
        time.sleep(.1)
    else:
        raise AssertionError('Missing completed agent trace')
    print('PASS real Keel → remote search/read/assess, shared trace, citations and SSE replay', flush=True)
    with chat('handoff', 'second', meta['conversationId']) as r:
        result = list(h.frames(r))
    assert result[-1][0] == 'finish' and dict(result)['message']['delta'] == '200 ms [来源1]', result
    assert rows('select count(*) from t_keel_session') == '1'
    assert rows('select count(*) from t_keel_run') == '3'
    print('PASS bounded answer-only handoff, same Keel session', flush=True)
    with chat('mixed', 'from-quick', dict(fast)['meta']['conversationId']) as r:
        mixed = dict(h.frames(r))
        assert 'finish' in mixed and mixed['meta']['conversationId'] == dict(fast)['meta']['conversationId']
    print('PASS QUICK to AGENT carries over one canonical conversation history', flush=True)
    with chat('uncited', 'bad-ref') as r:
        result = dict(h.frames(r))
        assert 'finish' in result and '99' not in result['message']['delta'] and not result['sources']['sources'], result
    print('PASS unknown references are never published', flush=True)
    with chat('stop', 'stop') as r:
        frames = h.frames(r)
        task = h.until(frames, 'meta')['taskId']
        assert planning.wait(10)
        try:
            h.api(b, '/rag/v3/stop?taskId=' + task, user, {})
            h.until(frames, 'cancel')
            for _ in range(30):
                if rows(f"select status from t_keel_run where request_id='{task}'") == 'CANCELLED':
                    break
                time.sleep(.1)
            else:
                raise AssertionError('Keel run not cancelled')
        finally:
            release.set()
    print('PASS stop on peer cancels active Keel run', flush=True)

    sql(h.seed('2', 120))

    def scoped(case):
        text, ids = case
        with chat(text, 'scope-' + text, ids=ids) as r:
            result = dict(h.frames(r))
        assert 'finish' in result and {c['kbId'] for c in result['sources']['sources']} == set(ids), result
        return result['meta']['taskId']

    cases = [('first-kb', ['kb']), ('second-kb', ['kb2']), ('both', ['kb', 'kb2'])]
    with h.futures.ThreadPoolExecutor(3) as pool:
        assert len(set(pool.map(scoped, cases))) == 3
    print('PASS concurrent single- and multi-KB requests keep separate evidence and citations', flush=True)

    with chat('withdraw', 'withdraw') as r:
        events = h.frames(r)
        h.until(events, 'meta')
        assert answer_ready.wait(12)
        sql("UPDATE t_knowledge_document SET enabled=0 WHERE id='doc'")
        withdrawn.set()
        checked = dict(events)
        assert 'finish' in checked and '200 ms' not in checked['message']['delta']
        assert not checked['sources']['sources']
        sql("UPDATE t_knowledge_document SET enabled=1 WHERE id='doc'")
    print('PASS source withdrawn during inference is filtered before publication', flush=True)

    keel('/admin/hook-services', 'PUT', dict(route, token=secrets.token_hex(32)))
    with chat('latency', 'bad-credential') as r:
        events = dict(h.frames(r))
        assert 'error' in events and 'message' not in events and 'finish' not in events, events
    print('PASS invalid callback credentials cannot publish an ungrounded answer', flush=True)

    stop()
    with chat('latency', 'offline') as r:
        events = dict(h.frames(r))
        assert 'error' in events and 'message' not in events and 'finish' not in events, events
    with h.chat(b, user, 'latency', 'fast-again', kb=True) as r:
        assert 'finish' in dict(h.frames(r))
    print('PASS unavailable Keel fails explicitly, QUICK still works', flush=True)
