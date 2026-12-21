import asyncio
import base64
import hashlib
import hmac
import json
import time
import uuid

import httpx
import pytest

from app import app, orchestrator
from app.config import get_settings
from fake_provider import FakeProvider


def response(data, status=200, **headers):
    return {'status': status, 'headers': {'content-type': 'application/json', **headers}, 'body': [json.dumps(data).encode()]}


def completion(text=None, reason=None):
    delta = {'content': text} if text is not None else {'reasoning_content': 'private thought'}
    data = {'id': 'chat-1', 'model': 'chosen', 'object': 'chat.completion.chunk', 'created': 1,
            'choices': [{'index': 0, 'delta': delta, 'finish_reason': reason}]}
    return {'body': [('data: ' + json.dumps(data) + '\n\ndata: [DONE]\n\n').encode()]}


async def post(op, base='', *, channel='custom', key='dummy', model='chosen', path=None, actor=7, trace='trace', headers=None, **extra):
    data = {'operation': op, 'actorUserId': actor, 'traceId': trace, 'purpose': 'chat', **extra}
    if op.startswith('complete'):
        data.setdefault('messages', [{'role': 'user', 'content': 'hello'}])
    body = json.dumps(data, separators=(',', ':')).encode()
    h = lambda value: hashlib.sha256(value).hexdigest()
    ts, nonce = str(int(time.time()*1000)), uuid.uuid4().hex
    auth = {'X-Internal-Service': get_settings().expected_caller, 'X-Internal-Timestamp': ts,
            'X-Internal-Nonce': nonce, 'X-Actor-User-Id': str(actor), 'X-Trace-Id': trace, 'Content-Type': 'application/json'}
    signed = f'{ts}.{nonce}.{h(body)}'
    if channel is not None:
        encoded = base64.b64encode(key.encode()).decode()
        auth.update({'X-Model-Provider': channel, 'X-Model-Base-URL': base, 'X-Model-Name': model, 'X-Model-Api-Key': encoded})
        signed += '.' + h('|'.join([channel, base, model, encoded]).encode())
    auth['X-Internal-Signature'] = hmac.new(get_settings().internal_signing_secret.encode(), signed.encode(), 'sha256').hexdigest()
    auth.update(headers or {})
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://test') as client:
        return await client.post('/v1/models/' + (path or op.replace('_', '/')), content=body, headers=auth)


# The runtime projection is private; HTTP/picker shape stays unchanged.
async def test_picker_does_not_add_runtime_fields_or_replace_existing_limits():
    row = {'id': 'chosen', 'max_input_tokens': 20000, 'max_tokens': 8000,
           'context_window': 64000, 'max_output_tokens': 12000}
    async with FakeProvider([response({'data': [row]})]) as server:
        result = (await post('catalog', server.base_url)).json()
    assert set(result['models'][0]) == {'id', 'chat', 'embedding', 'maxInputTokens', 'maxOutputTokens'}
    assert result['models'][0]['maxOutputTokens'] == 8000


async def test_runtime_projects_explicit_window_not_input_plus_output():
    from app.llm import model_service
    row = {'id': 'chosen', 'max_input_tokens': 20000, 'max_tokens': 8000,
           'context_window': 128000, 'context_length': 64000,
           'top_provider': {'max_completion_tokens': 7000}}
    async with FakeProvider([response({'data': [row]})]) as server:
        result = await model_service.catalog({'name': 'custom', 'baseUrl': server.base_url,
            'apiKey': 'dummy', 'model': 'chosen'}, projection='runtime')
    item = result['models'][0]
    assert item['contextWindowTokens'] == 64000  # conservative explicit conflict
    assert item['contextWindowTokens'] != item['maxInputTokens'] + item['maxOutputTokens']
    assert item['maxOutputTokens'] == 7000


async def test_runtime_missing_window_is_none_not_caller_configuration_or_sum():
    from app.llm import model_service
    async with FakeProvider([response({'data': [{'id': 'chosen', 'max_input_tokens': 20000, 'max_tokens': 8000}]})]) as server:
        result = await model_service.catalog({'name': 'custom', 'baseUrl': server.base_url,
            'apiKey': 'dummy', 'model': 'chosen', 'contextWindowTokens': 999999}, projection='runtime')
    assert result['models'][0]['contextWindowTokens'] is None


@pytest.mark.parametrize('invalid', [True, False, 0, -1, 1.5, float('inf'), float('nan'), '128000', None])
def test_runtime_capacity_rejects_non_positive_integer_metadata(invalid):
    from app.llm.model_service import _runtime_capacities
    result = _runtime_capacities({'context_window': invalid, 'max_tokens': invalid}, gemini=False)
    assert result == {'contextWindowTokens': None, 'maxOutputTokens': None}


async def test_invalid_private_projection_fails_before_any_catalog_fetch(monkeypatch):
    from app.llm import model_service
    async def forbidden(*args, **kwargs):
        pytest.fail('invalid projection must not fetch')
    monkeypatch.setattr(model_service, '_json', forbidden)
    with pytest.raises(ValueError):
        await model_service.catalog({}, projection='anything')


@pytest.mark.parametrize('channel,data,expected', [
    ('custom', {'data':[{'id':'vendor/alpha'}]}, '/v1/models'),
    ('anthropic', {'data':[{'id':'claude-a'}],'has_more':False}, '/v1/models'),
    ('gemini', {'models':[{'name':'models/a','supportedGenerationMethods':['generateContent']}]}, '/v1/models'),
])
async def test_catalog_without_saved_model_does_not_probe(channel,data,expected):
    async with FakeProvider([response(data)]) as server:
        r = await post('catalog',server.base_url,channel=channel,model='')
        assert r.status_code == 200, r.text
        result = r.json()
        assert result['status'] == 'ready' and len(result['models']) == 1
        assert result['models'][0]['chat'] == (True if channel=='gemini' else None)
        assert server.requests[0]['method'] == 'GET' and server.requests[0]['target'].split('?')[0] == expected
        assert len(server.requests) == 1


async def test_pagination_deduplicates_ids_and_keeps_unknown_capabilities():
    async with FakeProvider([response({'data':[{'id':'alpha'}], 'has_more':True, 'last_id':'alpha'}),
                             response({'data':[{'id':'alpha'},{'id':'beta'}], 'has_more':False})]) as server:
        result = (await post('catalog',server.base_url,channel='anthropic')).json()
        assert [m['id'] for m in result['models']] == ['alpha','beta'] and not result['truncated']
        assert 'after_id=alpha' in server.requests[1]['target']


@pytest.mark.parametrize('data,status,expected', [({'data':[]},200,'empty'), ({},404,'unsupported'),
                                                 ({'error':{'code':'quota'}},429,'error'), ({},200,'error')])
async def test_empty_catalog_distinct_from_error(data,status,expected):
    async with FakeProvider([response(data,status)]) as server:
        result = (await post('catalog',server.base_url)).json()
        assert result['status'] == expected and not result['models']


async def test_test_and_completion_share_the_provider_request_without_graph_side_effects(monkeypatch):
    monkeypatch.setattr(orchestrator,'run_agent',lambda *a,**kw: pytest.fail('pure model API entered graph'))
    async with FakeProvider([completion('hello','stop') for _ in range(3)]) as server:
        opts = {'messages':[{'role':'user','content':'hello'}], 'maxOutputTokens':121, 'temperature':.3}
        test = (await post('test',server.base_url,**opts)).json()
        plain = (await post('complete',server.base_url,**opts)).json()
        stream = await post('complete_stream',server.base_url,**opts)
        assert test['ok'] and plain['text']=='hello' and plain['error'] is None and not plain['partial']
        assert stream.text.count('event: done')==1 and 'event: delta' in stream.text
        bodies = [r['json'] for r in server.requests]
        assert len(bodies)==3 and bodies[0]==bodies[1]==bodies[2]
        assert bodies[0]['model']=='chosen' and 'tools' not in bodies[0] and bodies[0]['max_tokens']==121


@pytest.mark.parametrize('output', [None, 'auto', 131072])
async def test_output_contract_accepts_auto_omission_and_large_explicit_values(output):
    async with FakeProvider([completion('complete', 'stop')]) as server:
        result = await post('complete', server.base_url, channel='openai', **({} if output is None else {'maxOutputTokens': output}))
    assert result.status_code == 200 and result.json()['error'] is None
    body = server.requests[0]['json']
    assert 'max_tokens' not in body
    if isinstance(output, int):
        assert body['max_completion_tokens'] == output
    else:
        assert 'max_completion_tokens' not in body


def test_completion_and_agent_options_validate_output_once_and_accept_large_context():
    from app.model_routes import Completion
    from app.schemas import Options
    from pydantic import ValidationError
    base = {'operation': 'complete', 'actorUserId': 7, 'traceId': 'fixture', 'purpose': 'chat'}
    request = Completion(**base, messages=[{'role': 'user', 'content': 'word ' * 1_000_000}], maxOutputTokens='auto')
    assert len(request.messages[0].content) == 5_000_000
    assert request.maxOutputTokens is None
    assert Options(maxOutputTokens='auto').maxOutputTokens is None
    assert Options(maxOutputTokens=131072).maxOutputTokens == 131072
    for output in [0, -1, True, 1.5, 'unlimited']:
        with pytest.raises(ValidationError):
            Completion(**base, maxOutputTokens=output)
        with pytest.raises(ValidationError):
            Options(maxOutputTokens=output)


async def test_catalog_keeps_reported_limits_and_does_not_invent_missing_values():
    async with FakeProvider([response({'models': [{'name': 'models/a', 'inputTokenLimit': 1000000, 'outputTokenLimit': 65536}]})]) as server:
        result = (await post('catalog', server.base_url, channel='gemini')).json()
    assert result['models'][0]['maxInputTokens'] == 1000000
    assert result['models'][0]['maxOutputTokens'] == 65536


async def test_429_and_retry_after_are_not_lost_or_retried():
    async with FakeProvider([response({'error':{'code':'RateLimitExceeded.EndpointTPMExceeded','message':'quota exceeded'}},429, **{'retry-after':'9'})]) as server:
        result = (await post('complete',server.base_url)).json()
        assert result['error']['code']=='RATE_LIMIT' and result['error']['httpStatus']==429
        assert result['error']['retryAfterSeconds']==9 and result['error']['upstreamCode']=='RateLimitExceeded.EndpointTPMExceeded'
        assert len(server.requests)==1


@pytest.mark.parametrize('text,finish,error',[(None,'stop','EMPTY_RESPONSE'),('', 'stop','EMPTY_RESPONSE'),('半句',None,'INCOMPLETE')])
async def test_only_visible_completed_text_passes(text,finish,error):
    async with FakeProvider([completion(text,finish)]) as server:
        result = (await post('test',server.base_url)).json()
        assert not result['ok'] and result['error']['code']==error


@pytest.mark.parametrize('path,headers,status',[('test',{},400),('catalog',{'X-Trace-Id':'changed'},400),('catalog',{'X-Actor-User-Id':'8'},403),('catalog',{'X-Model-Name':'changed'},403)])
async def test_operation_identity_and_signed_provider_must_match(path,headers,status):
    async with FakeProvider([]) as server:
        r=await post('catalog',server.base_url,path=path,headers=headers)
        assert r.status_code==status and not server.requests


async def test_environment_key_is_never_borrowed(monkeypatch):
    monkeypatch.setattr(get_settings(),'openai_api_key','environment-only')
    async with FakeProvider([]) as server:
        for channel in (None,'custom'):
            result=(await post('test',server.base_url,channel=channel,key='')).json()
            assert not result['ok'] and result['error']['code']=='CONFIG'
        assert not server.requests


async def test_separate_users_keep_distinct_keys_and_models():
    async with FakeProvider([completion('one','stop')]) as a, FakeProvider([completion('two','stop')]) as b:
        await asyncio.gather(post('complete',a.base_url,actor=7,key='key-one',model='one'),post('complete',b.base_url,actor=8,key='key-two',model='two'))
        assert [(s.requests[0]['headers']['authorization'],s.requests[0]['json']['model']) for s in [a,b]]==[('Bearer key-one','one'),('Bearer key-two','two')]


async def test_embedding_probe_checks_vector_without_storage():
    async with FakeProvider([response({'data':[{'embedding':[.1,.2,.3]}]})]) as server:
        result=(await post('test',server.base_url,purpose='embedding')).json()
        assert result['ok'] and result['embeddingDimension']==3
        assert [r['target'] for r in server.requests]==['/v1/embeddings']


@pytest.mark.parametrize('channel',['custom','anthropic','gemini'])
async def test_inference_does_not_follow_an_upstream_redirect(channel):
    async with FakeProvider([]) as other, FakeProvider([response({},307,location=other.base_url)]) as source:
        result=(await post('test',source.base_url,channel=channel)).json()
        assert not result['ok'] and not other.requests


@pytest.mark.parametrize('body,code', [
    ({'error': {'message': "This model's maximum context length is 8192 tokens", 'code': 'context_length_exceeded'}}, 'CONTEXT_LENGTH'),
    ({'error': {'message': 'input must be a string', 'type': 'invalid_request_error'}}, 'BAD_REQUEST'),
])
async def test_rejected_request_is_classified_like_the_inference_path(body, code):
    async with FakeProvider([response(body, 400)]) as server:
        result = (await post('test', server.base_url, purpose='embedding')).json()
        assert not result['ok']
        assert result['error']['code'] == code and result['error']['httpStatus'] == 400
