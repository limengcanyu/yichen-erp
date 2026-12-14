#!/bin/bash
# 易宸 ERP 开放平台端到端测试：应用管理、HMAC 签名、防重放、scope、密钥重置、停用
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
urlenc() { node -e "console.log(encodeURIComponent(process.argv[1]).replace(/%20/g,'+'))" "$1"; }
sign() { # method path query secret ts nonce
  M="$1" P="$2" Q="$3" S="$4" T="$5" N="$6" node - <<'NODE'
const crypto = require('crypto')
const { M, P, Q, S, T, N } = process.env
const enc = v => encodeURIComponent(v).replace(/%20/g, '+')
const pairs = [...new URLSearchParams(Q).entries()]
  .map(([k, v]) => [enc(k), enc(v)])
  .sort((a, b) => a[0] === b[0] ? (a[1] < b[1] ? -1 : a[1] > b[1] ? 1 : 0) : (a[0] < b[0] ? -1 : 1))
const canonical = pairs.map(([k, v]) => `${k}=${v}`).join('&')
const bodyHash = crypto.createHash('sha256').update('').digest('hex')
const toSign = [M, P, canonical, T, N, bodyHash].join('\n')
console.log(crypto.createHmac('sha256', S).update(toSign).digest('hex'))
NODE
}
open_get() { # path query key secret nonce [ts]
  local P="$1" Q="$2" K="$3" S="$4" N="$5" T="${6:-$(node -e 'console.log(Date.now())')}"
  local SIG=$(sign GET "$P" "$Q" "$S" "$T" "$N")
  local URL="$ROOT$P"; [ -n "$Q" ] && URL="$URL?$Q"
  curl -s "$URL" -H "X-App-Key: $K" -H "X-Timestamp: $T" -H "X-Nonce: $N" -H "X-Signature: $SIG"
}
nonce() { echo "n$RANDOM$RANDOM$(date +%s)"; }

CT="Content-Type: application/json"
LOGIN_RESP=$(curl -s -X POST "$BASE/auth/login" -H "$CT" -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(jqget "$LOGIN_RESP" "data.token")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"

# ---------- 1. 创建应用 ----------
APP=$(curl -s -X POST "$BASE/openapi/apps" -H "$AUTH" -H "$CT" \
  -d '{"name":"E2E MES 应用","scopes":["base:read","inventory:read","purchase:read","sales:read"],"remark":"端到端测试"}')
APP_ID=$(jqget "$APP" "data.id"); APP_KEY=$(jqget "$APP" "data.appKey"); APP_SECRET=$(jqget "$APP" "data.appSecret")
[ -n "$APP_ID" ] && [ -n "$APP_KEY" ] && [ -n "$APP_SECRET" ] && ok "创建应用并返回一次性密钥" \
  || { bad "创建应用" "$APP"; exit 1; }
check "AppKey 前缀 ak_" "1" "$(echo "$APP_KEY" | grep -cE '^ak_[0-9a-f]{24}$')"
check "AppSecret 前缀 sk_" "1" "$(echo "$APP_SECRET" | grep -cE '^sk_[A-Za-z0-9_-]{40,}$')"
check "创建后状态 ENABLED" "ENABLED" "$(jqget "$APP" "data.status")"

APP_LIST=$(curl -s "$BASE/openapi/apps" -H "$AUTH")
check "应用列表可查" "0" "$(jqget "$APP_LIST" "code")"
check "列表不含明文密钥" "0" "$(echo "$APP_LIST" | grep -c "$APP_SECRET")"
check "列表不含密文字段" "0" "$(echo "$APP_LIST" | grep -c 'appSecretCipher')"
check "列表范围含 4 项" "4" "$(jqget "$APP_LIST" "data.0.scopes.length")"

# ---------- 2. 正确签名访问 ----------
PING=$(open_get "/api/v1/open/v1/ping" "" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "签名访问 ping 成功" "0" "$(jqget "$PING" "code")"
check "ping 返回应用标识" "$APP_KEY" "$(jqget "$PING" "data.app")"
check "ping 返回 4 个 scope" "4" "$(jqget "$PING" "data.scopes.length")"

MAT_RES=$(open_get "/api/v1/open/v1/base/materials" "pageSize=2&pageNum=1" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "物料增量接口可读" "0" "$(jqget "$MAT_RES" "code")"
check "物料分页参数生效" "2" "$(jqget "$MAT_RES" "data.pageSize")"
CUS_RES=$(open_get "/api/v1/open/v1/base/customers" "pageNum=1&pageSize=2" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "客户接口可读" "0" "$(jqget "$CUS_RES" "code")"
SUP_RES=$(open_get "/api/v1/open/v1/base/suppliers" "pageNum=1&pageSize=2" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "供应商接口可读" "0" "$(jqget "$SUP_RES" "code")"
WH_RES=$(open_get "/api/v1/open/v1/base/warehouses" "pageNum=1&pageSize=2" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "仓库接口可读" "0" "$(jqget "$WH_RES" "code")"
STOCK_RES=$(open_get "/api/v1/open/v1/inventory/stocks" "pageNum=1&pageSize=2" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "库存接口可读" "0" "$(jqget "$STOCK_RES" "code")"
PO_RES=$(open_get "/api/v1/open/v1/purchase/orders" "pageNum=1&pageSize=2" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "采购订单接口可读" "0" "$(jqget "$PO_RES" "code")"
SO_RES=$(open_get "/api/v1/open/v1/sales/orders" "pageNum=1&pageSize=2" "$APP_KEY" "$APP_SECRET" "$(nonce)")
check "销售订单接口可读" "0" "$(jqget "$SO_RES" "code")"
check "pageSize 上限 200" "10001" "$(jqget "$(open_get "/api/v1/open/v1/base/materials" "pageSize=201" "$APP_KEY" "$APP_SECRET" "$(nonce)")" "code")"

# ---------- 3. 签名失败场景 ----------
check "错误签名返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping" \
  -H "X-App-Key: $APP_KEY" -H "X-Timestamp: $(date +%s000)" -H "X-Nonce: $(nonce)" -H "X-Signature: deadbeef")"
check "缺少签名头返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping")"
OLD_TS=$(node -e 'console.log(Date.now()-600000)'); OLD_N="oldnonce123"
check "过期时间戳返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping" \
  -H "X-App-Key: $APP_KEY" -H "X-Timestamp: $OLD_TS" -H "X-Nonce: $OLD_N" \
  -H "X-Signature: $(sign GET /api/v1/open/v1/ping '' "$APP_SECRET" "$OLD_TS" "$OLD_N")")"
FUTURE_TS=$(node -e 'console.log(Date.now()+600000)'); FUTURE_N="futurenonce1"
check "未来时间戳返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping" \
  -H "X-App-Key: $APP_KEY" -H "X-Timestamp: $FUTURE_TS" -H "X-Nonce: $FUTURE_N" \
  -H "X-Signature: $(sign GET /api/v1/open/v1/ping '' "$APP_SECRET" "$FUTURE_TS" "$FUTURE_N")")"

REPLAY_NONCE=$(nonce)
FIRST=$(open_get "/api/v1/open/v1/ping" "" "$APP_KEY" "$APP_SECRET" "$REPLAY_NONCE")
check "首次 nonce 请求成功" "0" "$(jqget "$FIRST" "code")"
REPLAY=$(open_get "/api/v1/open/v1/ping" "" "$APP_KEY" "$APP_SECRET" "$REPLAY_NONCE")
check "nonce 重放被拒绝(10002)" "10002" "$(jqget "$REPLAY" "code")"
check "非法 nonce 返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping" \
  -H "X-App-Key: $APP_KEY" -H "X-Timestamp: $(date +%s000)" -H "X-Nonce: bad" -H "X-Signature: deadbeef")"

# ---------- 4. scope 边界 ----------
BASE_APP=$(curl -s -X POST "$BASE/openapi/apps" -H "$AUTH" -H "$CT" \
  -d '{"name":"E2E 只读基础资料","scopes":["base:read"]}')
BASE_KEY=$(jqget "$BASE_APP" "data.appKey"); BASE_SECRET=$(jqget "$BASE_APP" "data.appSecret"); BASE_ID=$(jqget "$BASE_APP" "data.id")
check "受限应用 ping 成功" "0" "$(jqget "$(open_get "/api/v1/open/v1/ping" "" "$BASE_KEY" "$BASE_SECRET" "$(nonce)")" "code")"
check "受限应用可读物料" "0" "$(jqget "$(open_get "/api/v1/open/v1/base/materials" "pageNum=1" "$BASE_KEY" "$BASE_SECRET" "$(nonce)")" "code")"
check "受限应用禁止库存(10003)" "10003" "$(jqget "$(open_get "/api/v1/open/v1/inventory/stocks" "pageNum=1" "$BASE_KEY" "$BASE_SECRET" "$(nonce)")" "code")"
check "受限应用禁止销售订单(10003)" "10003" "$(jqget "$(open_get "/api/v1/open/v1/sales/orders" "pageNum=1" "$BASE_KEY" "$BASE_SECRET" "$(nonce)")" "code")"

# ---------- 5. 停用 / 启用 ----------
check "停用应用" "0" "$(jqget "$(curl -s -X POST "$BASE/openapi/apps/$APP_ID/disable" -H "$AUTH")" "code")"
DIS_TS=$(date +%s000); DIS_N=$(nonce)
check "停用后签名访问 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping" \
  -H "X-App-Key: $APP_KEY" -H "X-Timestamp: $DIS_TS" -H "X-Nonce: $DIS_N" \
  -H "X-Signature: $(sign GET /api/v1/open/v1/ping '' "$APP_SECRET" "$DIS_TS" "$DIS_N")")"
check "重新启用应用" "0" "$(jqget "$(curl -s -X POST "$BASE/openapi/apps/$APP_ID/enable" -H "$AUTH")" "code")"
check "启用后恢复访问" "0" "$(jqget "$(open_get "/api/v1/open/v1/ping" "" "$APP_KEY" "$APP_SECRET" "$(nonce)")" "code")"

# ---------- 6. 重置密钥 ----------
RESET=$(curl -s -X POST "$BASE/openapi/apps/$APP_ID/reset-secret" -H "$AUTH")
NEW_SECRET=$(jqget "$RESET" "data.appSecret")
[ -n "$NEW_SECRET" ] && [ "$NEW_SECRET" != "$APP_SECRET" ] && ok "重置返回新密钥" || bad "重置密钥" "$RESET"
OLD_SEC_TS=$(date +%s000); OLD_SEC_N=$(nonce)
check "旧密钥访问 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$ROOT/api/v1/open/v1/ping" \
  -H "X-App-Key: $APP_KEY" -H "X-Timestamp: $OLD_SEC_TS" -H "X-Nonce: $OLD_SEC_N" \
  -H "X-Signature: $(sign GET /api/v1/open/v1/ping '' "$APP_SECRET" "$OLD_SEC_TS" "$OLD_SEC_N")")"
check "新密钥访问成功" "0" "$(jqget "$(open_get "/api/v1/open/v1/ping" "" "$APP_KEY" "$NEW_SECRET" "$(nonce)")" "code")"
LIST2=$(curl -s "$BASE/openapi/apps" -H "$AUTH")
check "重置后列表仍无明文密钥" "0" "$(echo "$LIST2" | grep -c "$NEW_SECRET")"

# ---------- 7. 权限边界 ----------
check "无 token 管理应用返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/openapi/apps")"

echo "===== 结果：PASS=$PASS FAIL=$FAIL ====="
[ "$FAIL" -eq 0 ]
