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
routed = {'one-step', 'confirmed', 'uncited', 'first-kb', 'second-kb', 'both', 'withdraw'}
selections = []


def jev_reply(body):
    """The peer uses the real native request format. Only the decisions are controlled."""
    assert body['model'] == 'jev-test'
    questions = body['questions']
    if 'addresses_task' in questions:
        answers = {
            'addresses_task': {'type': 'noul', 'noul': .96},
            'evidence_supports': {'type': 'noul', 'noul': .96},
            'missing_evidence': {'type': 'noul', 'noul': .04},
            'bad_citation': {'type': 'noul', 'noul': .02},
            'kb_has_answer': {'type': 'noul', 'noul': .96},
        }
        return {'model': 'jev-test', 'answers': answers}
    answers = {key: {'type': 'noul', 'noul': .98} for key in questions}
    if 'sufficient' in questions:
        assert {'sufficient', 'coverage', 'consistent'}.issubset(set(questions))
        state = body['state']
        assert {'query', 'passages'}.issubset(set(state)) and 0 < len(state['passages']) <= 44
        question = state['query']
        selections.append(question)
        direct = question in routed
        score = .98 if direct else .05
        for key in ('sufficient', 'coverage', 'consistent', 'fit_answer'):
            if key in answers:
                answers[key]['noul'] = score
        if 'select' in questions:
            if direct:
                answers['select'] = {'type': 'choice', 'choice': 'answer_now', 'confidence': .92,
                                     'probabilities': {'answer_now': .92, 'search_more': .04, 'deep_read': .02, 'escalate': .02}}
            else:
                answers['select'] = {'type': 'choice', 'choice': 'search_more', 'confidence': .85,
                                     'probabilities': {'answer_now': .05, 'search_more': .85, 'deep_read': .05, 'escalate': .05}}
        if question == 'partial':
            answers['sufficient']['noul'] = .05
        if question == 'weak':
            answers['sufficient']['noul'] = .51
            if 'select' in answers:
                answers['select'] = {'type': 'choice', 'choice': 'answer_now', 'confidence': .52,
                                     'probabilities': {'answer_now': .52, 'search_more': .44, 'deep_read': .02, 'escalate': .02}}
        if question == 'invalid':
            answers.pop('coverage')
    return {'model': 'jev-test', 'answers': answers}


def model_reply(body):
    """Control model decisions while running real gRPC, retrieval, callbacks and persistence."""
    messages = body['messages']
    current = max(i for i, m in enumerate(messages) if m['role'] == 'user')
    prompt, _, evidence = messages[current]['content'].partition('\n<contexts>')
    question, _, reminder = prompt.partition('\n')
    before = messages[1:current]
    if question == 'follow-up':
        if not evidence:
            assert 'search' in reminder and '[来源1]' not in reminder
        assert [(m['role'], m['content']) for m in before] == [('user', 'latency'), ('assistant', '200 ms [来源1]')]
    elif question == 'confirmed':
        assert len(before) == 1 and before[0]['role'] == 'system'
        assert json.loads(before[0]['content'].split('\n', 1)[1]) == {'format': 'bullets'}
    elif question in ('mixed', 'pending', 'different-user', 'revoked'):
        assert not before, before
    if question == 'stop':
        planning.set()
        assert release.wait(18)
        return None
    calls = [msg['name'] for msg in messages if msg['role'] == 'tool']
    tool_outputs = '\n'.join(msg['content'] for msg in messages if msg['role'] == 'tool')
    visible = evidence + '\n' + tool_outputs
    tools = {t['function']['name'] for t in body['tools']}
    expected_tools = {'search', 'search_batch', 'list_documents', 'read', 'read_document',
                      'query_knowledge_graph', 'assess', 'propose_memory'}
    if question in routed:
        assert tools == expected_tools and evidence and (not calls or (question == 'uncited' and calls == ['assess']))
        sequence = []
    else:
        assert tools == expected_tools
        if not calls:
            # Fresh questions have already had a ranked pass. Follow-ups must resolve the subject first.
            if question != 'follow-up':
                assert evidence
            if evidence:
                assert '200 ms' in evidence and ('证据检查' in reminder or 'JEV 初查焦点' in reminder)
        sequence = [('search', {'query': 'response time' if question == 'latency' else 'latency'})]
    if question == 'batch' and not calls:
        return {'content': '', 'tool_calls': [
            {'id': f'op{i}', 'type': 'function', 'function': {'name': 'search', 'arguments': json.dumps({'query': q})}}
            for i, q in enumerate(('latency', 'response time'))]}
    if question == 'latency':
        if len(calls) == 1:
            return {'content': '', 'tool_calls': [
                {'id': 'read', 'type': 'function', 'function': {'name': 'read', 'arguments': '{"source":1,"focus":"ms"}'}},
                {'id': 'assess', 'type': 'function', 'function': {'name': 'assess', 'arguments': '{}'}}]}
    if question == 'remember format bullets and check latency':
        sequence.append(('propose_memory', {'key': 'format', 'value': 'bullets'}))
    if question in ('reader', 'lexical'):
        if not calls:
            assert 'Zircon' not in evidence
        sequence = [('read', {'source': 1, 'focus': 'Zircon'})] if question == 'reader' else [
            ('search', {'query': 'Zircon', 'mode': 'keyword'})]
    if len(calls) < len(sequence):
        name, args = sequence[len(calls)]
        return {'content': '', 'tool_calls': [{'id': 'op' + str(len(calls)), 'type': 'function',
                'function': {'name': name, 'arguments': json.dumps(args)}}]}
    if question == 'uncited':
        return {'content': 'No evidence [来源99]'}
    if question in ('reader', 'lexical'):
        assert 'Zircon' in visible and 'hidden' not in visible
        return {'content': 'Zircon [来源2]'}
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
    native = [s for s in base if not s.startswith('--rag.jev.protocol=')]
    b, _ = h.launch(stack, work, 'peer', [*native, f'--keel.hooks.port={hook}', '--rag.jev.protocol=systemone',
                                        f'--rag.jev.url=http://127.0.0.1:{model_port}/v1/systemone',
                                        '--rag.jev.model=jev-test'])
    user = h.api(a, '/auth/login', body={'username': 'admin', 'password': password})['token']
    assert h.api(a, '/rag/v3/modes', user) == ['QUICK', 'AGENT']

    def rows(query):
        return h.docker('exec', '-i', pg, 'psql', '-XAtq', '-U', 'postgres', '-d', 'keel', sql=query)

    def chat(text, rid, conversation=None, ids=('kb',), mode='AGENT', port=a, token=user):
        body = dict(question=text, kbIds=ids, requestId=rid, mode=mode)
        if conversation:
            body['conversationId'] = conversation
        return h.request(port, '/rag/v3/chat', token, body, timeout=65)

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
    def agent_trace(task):
        for _ in range(60):
            runs = h.api(b, '/rag/traces/runs?taskId=' + task, user)['records']
            if runs and runs[0]['status'] == 'SUCCESS':
                nodes = h.api(b, '/rag/traces/runs/' + runs[0]['traceId'] + '/nodes', user)
                assert not any(n['nodeType'] == 'HISTORY' for n in nodes)
                return next(json.loads(n['extraData']) for n in nodes if n['nodeType'] == 'AGENT')
            time.sleep(.1)
        raise AssertionError('Missing completed agent trace')

    trace = agent_trace(meta['taskId'])
    assert trace['tools'] == ['search', 'read', 'assess'] and trace['sent'] == dict(reply)['sources']['sources']
    assert trace['runs'] == [rows('select id from t_keel_run')]
    print('PASS real Keel → remote search/read/assess, shared trace, citations and SSE replay', flush=True)
    session = rows('select conversation_id from t_keel_run')
    assert sql("select agent_session_id from t_conversation where agent_id='" + agent + "'") == session
    # Editing the UI copy must not change what reaches the next model call.
    sql(f"update t_message set content='display only' where conversation_id='{meta['conversationId']}'")
    with chat('follow-up', 'second', meta['conversationId'], port=b) as r:
        result = dict(h.frames(r))
        assert 'finish' in result and result['message']['delta'] == '200 ms [来源1]', result
    assert rows('select count(*) from t_keel_session') == '1'
    assert rows('select count(*) from t_keel_context_turn') == '2'
    print('PASS Keel supplies short-term history across replicas; one committed turn per question', flush=True)
    with chat('mixed', 'from-quick', dict(fast)['meta']['conversationId']) as r:
        mixed = dict(h.frames(r))
        assert 'finish' in mixed and mixed['meta']['conversationId'] == dict(fast)['meta']['conversationId']
    print('PASS switching modes keeps the UI conversation without copying QUICK into Keel', flush=True)

    with chat('remember format bullets and check latency', 'remember') as r:
        proposed = dict(h.frames(r))
        assert 'finish' in proposed, proposed
    rid = proposed['meta']['taskId']
    scope, sid = rows(f"select scope,conversation_id from t_keel_run where request_id='{rid}'").split('|')
    memory = keel('/admin/memory?scope=' + scope)
    assert not memory['facts'] and memory['pendingProposals'][0]['requestId'] == rid
    with chat('pending', 'pending') as r:
        assert 'finish' in dict(h.frames(r))
    approved = keel('/admin/memory/confirm', 'POST', dict(scope=scope, conversationId=sid, requestId=rid))
    with chat('confirmed', 'confirmed', port=b) as r:
        recalled = dict(h.frames(r))
        assert 'finish' in recalled, recalled
    h.api(a, '/users', user, dict(username='reader', password=password, role='user'))
    reader = h.api(a, '/auth/login', body=dict(username='reader', password=password))['token']
    with chat('different-user', 'isolated', token=reader) as r:
        assert 'finish' in dict(h.frames(r))
    keel(f"/admin/memory?scope={scope}&key=format&expected={approved['revision']}", 'DELETE')
    with chat('revoked', 'revoked', recalled['meta']['conversationId']) as r:
        assert 'finish' in dict(h.frames(r))
    print('PASS Keel proposal, confirmation, cross-session recall, user isolation and dependency invalidation', flush=True)

    for question, route_name in [('one-step', 'ANSWER_CANDIDATE'), ('partial', 'RESEARCH'),
                                 ('weak', 'RESEARCH'), ('invalid', 'INVALID')]:
        with chat(question, question) as r:
            checked = dict(h.frames(r))
            assert checked['message']['delta'] == '200 ms [来源1]' and 'finish' in checked
        assert selections.count(question) == 1
        detail = agent_trace(checked['meta']['taskId'])
        assert detail['jev']['route'] == route_name
        assert detail['tools'] == ([] if question == 'one-step' else ['search'])
    assert h.Model.plans == 0
    print('PASS one Jev routing decision, ranked expansion and tool calls without a nested planner', flush=True)

    with chat('batch', 'multi-search') as r:
        checked = dict(h.frames(r))
        assert checked['message']['delta'] == '200 ms [来源1]' and 'finish' in checked
    assert agent_trace(checked['meta']['taskId'])['tools'] == ['search', 'search']
    print('PASS same-step searches share one authorized tool execution', flush=True)

    with chat('uncited', 'bad-ref') as r:
        result = dict(h.frames(r))
        assert 'finish' in result and '99' not in result['message']['delta'] and not result['sources']['sources'], result
    invalid = result['meta']['conversationId']
    bound = sql(f"select agent_session_id from t_conversation where conversation_id='{invalid}'")
    assert rows(f"select count(*) from t_keel_run where conversation_id='{bound}'") == '1'
    print('PASS invalid references rejected without an extra Keel run', flush=True)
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

    sql("""INSERT INTO t_knowledge_chunk(id,kb_id,doc_id,chunk_index,content,created_by,start_offset,end_offset,parse_version,enabled)
           VALUES ('next','kb','doc',1,'Zircon','tester',27,33,1,1),
                  ('hidden','kb','doc',2,'hidden Zircon','tester',33,46,1,0)""")
    for question, tool in [('reader', 'read'), ('lexical', 'search')]:
        with chat(question, question) as r:
            result = dict(h.frames(r))
        assert 'finish' in result and result['message']['delta'] == 'Zircon [来源2]', result
        assert any(c['chunkId'] == 'next' for c in result['sources']['sources'])
        assert agent_trace(result['meta']['taskId'])['tools'] == [tool]
    print('PASS document focus and keyword search include published text only', flush=True)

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
