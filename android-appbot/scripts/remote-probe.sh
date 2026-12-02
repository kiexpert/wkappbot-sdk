#!/usr/bin/env bash
set -euo pipefail
base=${1:?HTTPS tunnel URL required}
base=${base%/}
python3 - "$base" <<'PY'
import sys, json, time, urllib.request, urllib.error, concurrent.futures
base=sys.argv[1]
fail=0
def req(path, method='GET', payload=None, auth=None):
    headers={'Accept':'application/json, text/event-stream'}
    if payload is not None: headers['Content-Type']='application/json'
    if auth is not None: headers['Authorization']=auth
    r=urllib.request.Request(base+path,data=payload,headers=headers,method=method)
    start=time.monotonic()
    try:
        with urllib.request.urlopen(r,timeout=6) as res:
            return res.status,res.read(262144),round((time.monotonic()-start)*1000)
    except urllib.error.HTTPError as e:
        return e.code,e.read(4096),round((time.monotonic()-start)*1000)
def check(name, fn):
    global fail
    try:
        assert fn()
        print('PASS',name,flush=True)
    except Exception as e:
        fail+=1
        print('FAIL',name,type(e).__name__,flush=True)
def health(path='/health'):
    code,body,ms=req(path)
    d=json.loads(body)
    print('health latency_ms=',ms,flush=True)
    return code==200 and all(d.get(k) is True for k in ('mcpPortListening','accessibilityServiceBound','foregroundServiceAlive'))
def rpc(method,params=None):
    return json.dumps(dict(jsonrpc='2.0',id=1,method=method,params=params or {})).encode()
check('health',health)
check('health query compatibility',lambda:health('/health?probe=1'))
check('unknown route',lambda:req('/__appbot_probe_missing__')[0]==404)
for method in ('initialize','tools/list','tools/call'):
    for label,auth in [('missing',None),('invalid','Bearer invalid-test-token'),('wrong-scheme','Basic invalid')]:
        check(method+' '+label,lambda:req('/mcp','POST',rpc(method),auth)[0]==401)
check('SSE missing auth',lambda:req('/mcp/events')[0]==401)
check('SSE invalid auth',lambda:req('/mcp/events',auth='Bearer invalid-test-token')[0]==401)
check('malformed JSON without auth',lambda:req('/mcp','POST',b'{')[0]==401)
check('UTF8 body without auth',lambda:req('/mcp','POST',json.dumps({'probe':'한글'},ensure_ascii=False).encode())[0]==401)
def parallel():
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        return all(pool.map(lambda _:health(),range(8)))
check('8 health requests / 4 concurrent',parallel)
def metadata(path, key):
    status, body, _ = req(path)
    return status == 200 and bool(json.loads(body).get(key))
check('OAuth protected resource metadata',lambda:metadata('/.well-known/oauth-protected-resource','authorization_servers'))
check('OAuth authorization server metadata',lambda:metadata('/.well-known/oauth-authorization-server','token_endpoint'))
check('OAuth PKCE S256',lambda:'S256' in json.loads(req('/.well-known/oauth-authorization-server')[1]).get('code_challenge_methods_supported',[]))
print('failures=',fail,flush=True)
sys.exit(bool(fail))
PY
