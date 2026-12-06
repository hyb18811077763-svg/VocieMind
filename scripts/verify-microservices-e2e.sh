#!/usr/bin/env bash
set -euo pipefail

echo "=== 1. Gateway Edge Security & Route Checks (http://127.0.0.1:8080) ==="
curl -sf http://127.0.0.1:8080/api/analytics/health | grep -q '"status":"UP"'
curl -sf http://127.0.0.1:8080/api/reports/health | grep -q '"status":"UP"'
curl -sf http://127.0.0.1:8080/api/ai/health | grep -q '"status":"UP"'
# ① 验证新服务入口，防止网关仍把站内信请求转发给旧 Report。
curl -sf http://127.0.0.1:8080/api/notifications/health | grep -q '"service":"voicemind-notification"'
curl -sf http://127.0.0.1:8086/api/spark-executor/health | grep -q '"service":"voicemind-spark-executor"'

curl -sf http://127.0.0.1:8080/api/demo/dataset | head -c 200; echo ""

INTERNAL_CODE="$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/internal/v1/analytics/query)"
echo "Gateway /internal/** block status: $INTERNAL_CODE"
test "$INTERNAL_CODE" = "403"

echo "=== 2. Frontend SPA Served Through Gateway ==="
SPA_CODE="$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/)"
echo "Gateway / index.html HTTP status: $SPA_CODE"
test "$SPA_CODE" = "200"

echo "=== 3. Zero-Trust ScopeRefToken -> Analytics Query -> DataSnapshot -> Narrower 403 -> Lease ==="
python3 - <<'PY'
import json, urllib.request, urllib.error

def post_json(url, body, headers=None):
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method="POST")
    req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read().decode())

def get_json(url, headers=None):
    req = urllib.request.Request(url, method="GET")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read().decode())

# Issue wide (P0001+P0002) and narrow (P0002) ScopeRefTokens from backend:8081 (written to Redis by scope_writer)
wide = post_json("http://127.0.0.1:8081/internal/v1/auth/scope-token", {
    "subject": "demo", "datasetKey": "ds:电商:demo", "skus": ["P0001", "P0002"],
    "allSkus": False, "platforms": [], "audience": "voicemind-analytics", "ttlSeconds": 300
})["data"]
narrow = post_json("http://127.0.0.1:8081/internal/v1/auth/scope-token", {
    "subject": "narrow-user", "datasetKey": "ds:电商:demo", "skus": ["P0002"],
    "allSkus": False, "platforms": [], "audience": "voicemind-analytics", "ttlSeconds": 300
})["data"]

# Live ES query via Analytics (8082) verified with scope_reader Redis ACL
q = post_json("http://127.0.0.1:8082/internal/v1/analytics/query", {
    "requestId": "e2e-q-1", "datasetKey": "ds:电商:demo", "skus": ["P0001", "P0002"], "platforms": [],
    "fromInclusive": "2026-11-01", "toExclusive": "2026-11-30", "granularity": "day",
    "metricIds": ["T", "C", "N", "PSI", "N/C"], "tagIds": [],
    "includeTrend": True, "includeTags": True, "includePrevious": False, "callerClass": "INTERACTIVE"
}, {"X-Scope-Token": wide["scopeToken"]})
print(f"Analytics live ES query: status={q['dataStatus']} total={q['total']} N/C={q['metrics']['N/C']['value']} PSI={q['metrics']['PSI']['value']}")
assert q["total"] > 0

# Freeze DataSnapshot covering [P0001, P0002]
snap = post_json("http://127.0.0.1:8082/internal/v1/analytics/snapshots", {
    "requestId": "e2e-snap-1", "datasetKey": "ds:电商:demo", "skus": ["P0001", "P0002"], "platforms": [],
    "fromInclusive": "2026-11-01", "toExclusive": "2026-11-30", "metrics": q["metrics"], "ttlHours": 24,
    "metricContractVersion": q["metricContractVersion"], "policyVersion": q["policyVersion"],
    "dataVersion": q["dataVersion"], "resultVersion": q["resultVersion"]
}, {"X-Scope-Token": wide["scopeToken"]})
snap_id = snap["snapshotId"]

# Narrow caller trying to read wider snapshot MUST get 403
try:
    get_json(f"http://127.0.0.1:8082/internal/v1/analytics/snapshots/{snap_id}", {"X-Scope-Token": narrow["scopeToken"]})
    raise AssertionError("Expected 403 for narrower caller!")
except urllib.error.HTTPError as e:
    assert e.code == 403, f"Expected 403 got {e.code}"
    print(f"Narrow caller reading wider DataSnapshot blocked cleanly with HTTP {e.code}")

# Lease acquire & release
lease = post_json(f"http://127.0.0.1:8082/internal/v1/analytics/snapshots/{snap_id}/leases",
                  {"reportVersionId": "e2e-ver-1", "ttlDays": 30}, {"X-Scope-Token": wide["scopeToken"]})
assert lease["status"] == "ACTIVE"
req_del = urllib.request.Request(
    f"http://127.0.0.1:8082/internal/v1/analytics/snapshots/{snap_id}/leases/e2e-ver-1",
    method="DELETE", headers={"X-Scope-Token": wide["scopeToken"]})
with urllib.request.urlopen(req_del, timeout=10) as dr:
    rel = json.loads(dr.read().decode())
    assert rel["status"] == "RELEASED"
print("DataSnapshot lease acquire + release PASSED.")
PY

echo "=== 4. AI Harness T1 -> AnalysisSnapshot -> On-Demand Daily Report -> RabbitMQ Outbox -> Inbox E2E via Gateway ==="
python3 - <<'PY'
import http.cookiejar, json, time, urllib.request, uuid

cj = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))

def call(method, url, body=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    with opener.open(req, timeout=20) as r:
        return r.status, json.loads(r.read().decode())

sess = "e2e-sess-" + uuid.uuid4().hex[:10]
req1 = "e2e-req-" + uuid.uuid4().hex[:10]

st1, r1 = call("POST", "http://127.0.0.1:8080/api/ai/requests", {
    "sessionId": sess, "requestId": req1, "question": "P0001 在选定时间范围内的差评率是多少？",
    "datasetKey": "ds:电商:demo", "sku": "P0001", "from": "2026-11-01", "to": "2026-11-30"
}, {"X-User": "demo"})
assert st1 in (200, 202), f"unexpected status {st1}"

for _ in range(80):
    _, st_view = call("GET", f"http://127.0.0.1:8080/api/ai/requests/{req1}", headers={"X-User": "demo"})
    state = st_view["data"]["state"]
    if state in ("SUCCEEDED", "FAILED", "CANCELLED", "NEEDS_INPUT"):
        print(f"AI T1_DIRECT finished state={state}")
        assert state == "SUCCEEDED", f"AI T1 failed: {st_view}"
        break
    time.sleep(0.25)
else:
    raise AssertionError("AI T1 timed out")

# SSE Last-Event-ID replay check via Gateway -> voicemind-ai
sse_req = urllib.request.Request(
    f"http://127.0.0.1:8080/api/ai/requests/{req1}/events",
    headers={"Last-Event-ID": "1", "X-User": "demo"})
with opener.open(sse_req, timeout=10) as sr:
    assert sr.status == 200
    print("AI SSE Last-Event-ID replay through Gateway OK.")

# On-Demand Report B1~B6 reusing AnalysisSnapshot -> RemoteOnDemandReportPort -> MySQL + Outbox -> RabbitMQ -> Inbox
req2 = "e2e-rpt-" + uuid.uuid4().hex[:10]
call("POST", "http://127.0.0.1:8080/api/ai/requests", {
    "sessionId": sess, "requestId": req2, "question": "基于刚才的分析生成日报并保存",
    "datasetKey": "ds:电商:demo", "sku": "P0001", "from": "2026-11-01", "to": "2026-11-30"
}, {"X-User": "demo"})

for _ in range(80):
    _, st_rpt = call("GET", f"http://127.0.0.1:8080/api/ai/requests/{req2}", headers={"X-User": "demo"})
    state = st_rpt["data"]["state"]
    if state in ("SUCCEEDED", "FAILED", "CANCELLED", "NEEDS_INPUT"):
        print(f"On-Demand Report finished state={state}")
        assert state == "SUCCEEDED", f"On-Demand Report failed: {st_rpt}"
        published = st_rpt["data"]["answer"].get("answer", {}).get("generatedReport")
        assert published and published.get("versionId"), f"No published report: {st_rpt}"
        assert published["reportType"] == "DAILY", f"Unexpected report type: {published}"
        break
    time.sleep(0.25)

else:
    raise AssertionError("On-Demand Report timed out")

# ② 精确匹配本次发布版本，已有的旧站内信不计入验收。
found = None
for _ in range(30):
    _, inbox = call("GET", "http://127.0.0.1:8080/api/notifications/inbox?limit=10", headers={"X-User": "demo"})
    items = inbox["data"]
    found = next((item for item in items if item["reportVersionId"] == published["versionId"]), None)
    if found is not None:
        break
    time.sleep(0.5)

assert found is not None, "Expected Outbox -> RabbitMQ -> Inbox message for user demo!"
print(f"Inbox notification delivered via RabbitMQ: id={found['id']} versionId={found['reportVersionId']} title={found['title']}")
_, unread = call("GET", "http://127.0.0.1:8080/api/notifications/inbox/unread-count", headers={"X-User": "demo"})
print(f"Inbox unread count before markRead: {unread['data']}")
message_id = found["id"]
call("POST", f"http://127.0.0.1:8080/api/notifications/inbox/{message_id}/read", headers={"X-User": "demo"})
_, inbox = call("GET", "http://127.0.0.1:8080/api/notifications/inbox?limit=10", headers={"X-User": "demo"})
assert any(item["id"] == message_id and item["read"] for item in inbox["data"]), "Message did not become read"
print("Inbox mark-read E2E PASSED.")
PY

echo "=== ALL MICROSERVICES E2E CHECKS PASSED ==="
