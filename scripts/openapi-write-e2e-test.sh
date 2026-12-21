#!/bin/bash
# 易宸 ERP 开放平台写接口端到端测试：完工入库/领料出库、幂等、scope、库存不足回滚、签名
# 凭据运行时从 Login.vue 提取，脚本不含明文密码
ROOT=http://127.0.0.1:18080
BASE=$ROOT/api/v1
LOGIN_VUE=/Users/rock/IdeaProjects/yichen-erp/yichen-erp-ui/src/views/Login.vue

ADMIN_USER=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/username:\s*'([^']+)'/);console.log(m?m[1]:'')")
ADMIN_PASS=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/password:\s*'([^']+)'/);console.log(m?m[1]:'')")
[ -z "$ADMIN_PASS" ] && { echo "FAIL: cannot extract credentials"; exit 1; }

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "PASS: $1"; }
bad()  { FAIL=$((FAIL+1)); echo "FAIL: $1  <-- $2"; }
check() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1" "expected=$2 actual=$3"; fi; }
jqget() { echo "$1" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);const p='$2'.split('.');let v=o;for(const k of p){if(v==null){v=null;break}v=v[k]}console.log(v===null||v===undefined?'':v)}catch(e){console.log('')}})"; }
nonce() { echo "n$RANDOM$RANDOM$(node -e 'console.log(Date.now())')"; }
f2() { node -e "console.log(Number('$1'||0).toFixed(2))"; }

# 签名：method path query secret ts nonce body
sign() {
  M="$1" P="$2" Q="$3" S="$4" T="$5" N="$6" B="$7" node - <<'NODE'
const crypto = require('crypto')
const { M, P, Q, S, T, N, B } = process.env
const enc = v => encodeURIComponent(v).replace(/%20/g, '+')
const pairs = [...new URLSearchParams(Q).entries()]
  .map(([k, v]) => [enc(k), enc(v)])
  .sort((a, b) => a[0] === b[0] ? (a[1] < b[1] ? -1 : a[1] > b[1] ? 1 : 0) : (a[0] < b[0] ? -1 : 1))
const canonical = pairs.map(([k, v]) => `${k}=${v}`).join('&')
const bodyHash = crypto.createHash('sha256').update(B).digest('hex')
const toSign = [M, P, canonical, T, N, bodyHash].join('\n')
console.log(crypto.createHmac('sha256', S).update(toSign).digest('hex'))
NODE
}

# POST 写请求： path key secret body [nonce]
open_post() {
  local P="$1" K="$2" S="$3" B="$4" N="${5:-$(nonce)}" T=$(node -e 'console.log(Date.now())')
  local SIG=$(sign POST "$P" "" "$S" "$T" "$N" "$B")
  curl -s "$ROOT$P" -X POST -H "Content-Type: application/json" \
    -H "X-App-Key: $K" -H "X-Timestamp: $T" -H "X-Nonce: $N" -H "X-Signature: $SIG" \
    --data-raw "$B"
}

CT="Content-Type: application/json"
LOGIN_RESP=$(curl -s -X POST "$BASE/auth/login" -H "$CT" -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(jqget "$LOGIN_RESP" "data.token")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"

# ---------- 1. 准备基础资料 ----------
SUFFIX=$(node -e 'console.log(Date.now())')
MAT=$(curl -s -X POST "$BASE/base/materials" -H "$AUTH" -H "$CT" \
  -d "{\"code\":\"MES-MAT-$SUFFIX\",\"name\":\"MES写测试物料\",\"unit\":\"个\",\"purchasePrice\":10}" \
  | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.id||'')}catch{console.log('')}})")
WH=$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1" -H "$AUTH" \
  | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.records[0].id||'')}catch{console.log('')}})")
[ -n "$MAT" ] && [ -n "$WH" ] && ok "准备物料与仓库" || { bad "准备基础资料" "MAT=$MAT WH=$WH"; exit 1; }

# 查询初始库存
qty_of() { curl -s "$BASE/inventory/stocks?pageNum=1&pageSize=1&materialId=$MAT&warehouseId=$WH" -H "$AUTH" \
  | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const r=JSON.parse(d).data.records;console.log(r[0]?r[0].quantity:0)}catch{console.log(0)}})"; }
Q0=$(qty_of); Q0=$(f2 "$Q0")

# ---------- 2. 创建带写 scope 的应用 ----------
APP=$(curl -s -X POST "$BASE/openapi/apps" -H "$AUTH" -H "$CT" \
  -d '{"name":"E2E MES 写应用","scopes":["inventory:read","inventory:write"],"remark":"写接口测试"}')
APP_ID=$(jqget "$APP" "data.id"); KEY=$(jqget "$APP" "data.appKey"); SEC=$(jqget "$APP" "data.appSecret")
[ -n "$KEY" ] && [ -n "$SEC" ] && ok "创建含 inventory:write 的应用" || { bad "创建应用" "$APP"; exit 1; }
check "应用含 2 个 scope" "2" "$(jqget "$APP" "data.scopes.length")"

# 只读应用（无写 scope）
RO_APP=$(curl -s -X POST "$BASE/openapi/apps" -H "$AUTH" -H "$CT" \
  -d '{"name":"E2E MES 只读应用","scopes":["inventory:read"],"remark":"无写权限"}')
RO_KEY=$(jqget "$RO_APP" "data.appKey"); RO_SEC=$(jqget "$RO_APP" "data.appSecret")

# ---------- 3. 完工入库 ----------
IBODY="{\"idempotencyKey\":\"IN-$SUFFIX-01\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":10,\"price\":12.5,\"externalNo\":\"WO-$SUFFIX\",\"remark\":\"工单完工入库\"}"
IR=$(open_post "/api/v1/open/v1/inventory/inbound" "$KEY" "$SEC" "$IBODY")
check "完工入库成功" "0" "$(jqget "$IR" "code")"
IBIZ=$(jqget "$IR" "data.bizNo")
check "入库单号 MI 前缀" "1" "$(echo "$IBIZ" | grep -cE '^MI[0-9]{8}-[0-9]{3}$')"
check "入库首次非幂等" "false" "$(jqget "$IR" "data.idempotent")"
check "入库数量 10" "10" "$(jqget "$IR" "data.quantity")"
Q1=$(f2 "$(qty_of)")
check "入库后库存 +10" "$(f2 $(( ${Q0%.*} + 10 )))" "$Q1"

# 幂等重放：相同 idempotencyKey 相同内容
IR2=$(open_post "/api/v1/open/v1/inventory/inbound" "$KEY" "$SEC" "$IBODY")
check "幂等重放成功" "0" "$(jqget "$IR2" "code")"
check "幂等重放标记 idempotent=true" "true" "$(jqget "$IR2" "data.idempotent")"
check "幂等重放返回同一单号" "$IBIZ" "$(jqget "$IR2" "data.bizNo")"
Q1B=$(f2 "$(qty_of)")
check "幂等重放库存不变" "$Q1" "$Q1B"

# 幂等键相同但内容不同 -> 40001
IBODY_DIFF="{\"idempotencyKey\":\"IN-$SUFFIX-01\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":99,\"price\":12.5}"
CONFLICT=$(open_post "/api/v1/open/v1/inventory/inbound" "$KEY" "$SEC" "$IBODY_DIFF")
check "同键不同内容返回 40001" "40001" "$(jqget "$CONFLICT" "code")"

# ---------- 4. 领料出库 ----------
OBODY="{\"idempotencyKey\":\"OUT-$SUFFIX-01\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":4,\"externalNo\":\"ISSUE-$SUFFIX\"}"
OR=$(open_post "/api/v1/open/v1/inventory/outbound" "$KEY" "$SEC" "$OBODY")
check "领料出库成功" "0" "$(jqget "$OR" "code")"
OBIZ=$(jqget "$OR" "data.bizNo")
check "出库单号 MO 前缀" "1" "$(echo "$OBIZ" | grep -cE '^MO[0-9]{8}-[0-9]{3}$')"
Q2=$(f2 "$(qty_of)")
check "出库后库存 -4" "$(f2 $(( ${Q1%.*} - 4 )))" "$Q2"

# 出库幂等重放
OR2=$(open_post "/api/v1/open/v1/inventory/outbound" "$KEY" "$SEC" "$OBODY")
check "出库幂等重放 idempotent=true" "true" "$(jqget "$OR2" "data.idempotent")"
Q2B=$(f2 "$(qty_of)")
check "出库幂等重放库存不变" "$Q2" "$Q2B"

# ---------- 5. 库存不足回滚 ----------
# 取一个确定大于当前可用库存的数量（当前 Q2），保证首次出库必失败
SHORT_QTY=$(node -e "console.log(Math.floor(Number('$Q2'))+3)")
SHORT="{\"idempotencyKey\":\"OUT-$SUFFIX-SHORT\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":$SHORT_QTY}"
SHORT_RES=$(open_post "/api/v1/open/v1/inventory/outbound" "$KEY" "$SEC" "$SHORT")
check "超量出库返回 30001" "30001" "$(jqget "$SHORT_RES" "code")"
Q3=$(f2 "$(qty_of)")
check "库存不足后库存未变动（事务回滚）" "$Q2" "$Q3"
# 失败的幂等键可重试：补足库存后用「同键同内容」重试
TOP_QTY=$(node -e "console.log(Math.floor(Number('$Q2'))+5)")
TOP="{\"idempotencyKey\":\"TOP-$SUFFIX\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":$TOP_QTY,\"price\":10}"
open_post "/api/v1/open/v1/inventory/inbound" "$KEY" "$SEC" "$TOP" >/dev/null
SHORT_OK=$(open_post "/api/v1/open/v1/inventory/outbound" "$KEY" "$SEC" "$SHORT")
check "失败幂等键补足后可重试成功" "0" "$(jqget "$SHORT_OK" "code")"
check "重试成功后 idempotent=false（首次真正执行）" "false" "$(jqget "$SHORT_OK" "data.idempotent")"

# ---------- 6. 参数与权限边界 ----------
BADKEY="{\"idempotencyKey\":\"x\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":1}"
check "幂等键不合法返回 10001" "10001" "$(jqget "$(open_post /api/v1/open/v1/inventory/inbound "$KEY" "$SEC" "$BADKEY")" "code")"
BADQTY="{\"idempotencyKey\":\"Q-$SUFFIX\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":-1}"
check "数量非正返回 10001" "10001" "$(jqget "$(open_post /api/v1/open/v1/inventory/inbound "$KEY" "$SEC" "$BADQTY")" "code")"
NOSCOPE="{\"idempotencyKey\":\"NS-$SUFFIX\",\"materialId\":$MAT,\"warehouseId\":$WH,\"quantity\":1}"
check "只读应用写接口被拒 10003" "10003" "$(jqget "$(open_post /api/v1/open/v1/inventory/inbound "$RO_KEY" "$RO_SEC" "$NOSCOPE")" "code")"

# 错误签名（HTTP 401，业务 code 10002）
TS=$(node -e 'console.log(Date.now())'); N=$(nonce)
BADSIG_HTTP=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ROOT/api/v1/open/v1/inventory/inbound" -H "Content-Type: application/json" \
  -H "X-App-Key: $KEY" -H "X-Timestamp: $TS" -H "X-Nonce: $N" -H "X-Signature: deadbeef" --data-raw "$BADQTY")
check "错误签名 HTTP 401" "401" "$BADSIG_HTTP"

# 无签名头（HTTP 401）
NOSIGN_HTTP=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ROOT/api/v1/open/v1/inventory/inbound" -H "Content-Type: application/json" --data-raw "$BADQTY")
check "无签名头 HTTP 401" "401" "$NOSIGN_HTTP"

# ---------- 7. 流水可追溯 ----------
TX=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=5&materialId=$MAT&transType=MES_IN" -H "$AUTH")
# 流水 biz_no 存的是外部单号（M18 起 biz_no 优先落 externalNo），不是响应里的 ERP 内部单号
check "MES_IN 流水存在" "1" "$(echo "$TX" | grep -c "WO-$SUFFIX")"

echo "--------"
echo "PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
