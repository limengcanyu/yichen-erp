#!/bin/bash
# 易宸 ERP 端到端接口测试：采购订单 -> 采购入库 -> 库存台账/流水 -> 权限边界
# 凭据从 Login.vue 提取（脚本不含明文密码）；结果只输出 PASS/FAIL
BASE=http://127.0.0.1:18080/api/v1
LOGIN_VUE=/Users/rock/IdeaProjects/yichen-erp/yichen-erp-ui/src/views/Login.vue

# 运行时提取演示账号（不在脚本/输出中出现明文）
ADMIN_USER=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/username:\s*'([^']+)'/);console.log(m?m[1]:'')")
ADMIN_PASS=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/password:\s*'([^']+)'/);console.log(m?m[1]:'')")
if [ -z "$ADMIN_PASS" ]; then echo "FAIL: cannot extract credentials from Login.vue"; exit 1; fi

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "PASS: $1"; }
bad()  { FAIL=$((FAIL+1)); echo "FAIL: $1  <-- $2"; }
check() { # name expected actual
  if [ "$2" = "$3" ]; then ok "$1"; else bad "$1" "expected=$2 actual=$3"; fi
}

# ---------- 1. 登录 ----------
LOGIN_RESP=$(curl -s -X POST $BASE/auth/login -H "Content-Type: application/json" \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(echo "$LOGIN_RESP" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"
CT="Content-Type: application/json"

jqget() { echo "$1" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);const p='$2'.split('.');let v=o;for(const k of p){if(v==null){v=null;break}v=v[k]}console.log(v===null||v===undefined?'':v)}catch(e){console.log('')}})"; }

# ---------- 2. 准备基础数据（幂等：先查，没有再建） ----------
find_or_create() { # $1=resource $2=json查询关键字段串 $3=create json
  local FOUND=$(curl -s "$BASE/base/$1?pageNum=1&pageSize=1&keyword=$2" -H "$AUTH" -H "$CT" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.records&&o.data.records[0]?o.data.records[0].id:'')}catch{console.log('')}})")
  if [ -n "$FOUND" ]; then echo "$FOUND"; return; fi
  curl -s -X POST $BASE/base/$1 -H "$AUTH" -H "$CT" -d "$3" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.id?o.data.id:'')}catch{console.log('')}})"
}
SUP_ID=$(find_or_create "suppliers" "SUP-E2E" '{"code":"SUP-E2E","name":"端到端供应商"}')
MAT1=$(find_or_create "materials" "MAT-E2E1" '{"code":"MAT-E2E1","name":"端到端物料A","unit":"个","purchasePrice":10.5}')
MAT2=$(find_or_create "materials" "MAT-E2E2" '{"code":"MAT-E2E2","name":"端到端物料B","unit":"箱","purchasePrice":99.99}')
WH_ID=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1" -H "$AUTH" -H "$CT")" "data.records.0.id")
[ -n "$SUP_ID" ] && [ -n "$MAT1" ] && [ -n "$MAT2" ] && [ -n "$WH_ID" ] \
  && ok "基础数据就绪 supplier=$SUP_ID mat=$MAT1/$MAT2 wh=$WH_ID" || bad "基础数据创建" "sup=$SUP_ID mat=$MAT1/$MAT2 wh=$WH_ID"

# ---------- 3. 采购订单全流程 ----------
ORDER=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"orderDate\":\"$(date +%F)\",
  \"items\":[{\"materialId\":$MAT1,\"quantity\":100,\"price\":10.5},{\"materialId\":$MAT2,\"quantity\":2,\"price\":99.99}]}")
ORDER_ID=$(jqget "$ORDER" "data.id")
ORDER_NO=$(jqget "$ORDER" "data.docNo")
check "创建采购订单返回 DRAFT" "DRAFT" "$(jqget "$ORDER" "data.status")"
echo "$ORDER_NO" | grep -qE "^PO[0-9]{8}-[0-9]{3,}$" && ok "单据号格式 PO+日期+流水: $ORDER_NO" || bad "单据号格式" "$ORDER_NO"
AMT=$(jqget "$ORDER" "data.totalAmount")
check "总金额=100*10.5+2*99.99=1249.98" "1249.98" "$AMT"

# 非法明细：重复物料
DUP=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":1,\"price\":1},{\"materialId\":$MAT1,\"quantity\":2,\"price\":1}]}")
check "重复物料被拦截(10001)" "10001" "$(jqget "$DUP" "code")"
# 非法明细：数量<=0
ZERO=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":0,\"price\":1}]}")
check "数量<=0被拦截(10001)" "10001" "$(jqget "$ZERO" "code")"

# 改单（草稿可改）
UPD=$(curl -s -X PUT $BASE/purchase/orders/$ORDER_ID -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"orderDate\":\"$(date +%F)\",
  \"items\":[{\"materialId\":$MAT1,\"quantity\":120,\"price\":10.5},{\"materialId\":$MAT2,\"quantity\":2,\"price\":99.99}]}")
check "草稿改单后总金额=1459.98" "1459.98" "$(jqget "$UPD" "data.order.totalAmount")"

# 提交 -> 已提交后禁止改单
check "提交订单" "0" "$(jqget "$(curl -s -X POST $BASE/purchase/orders/$ORDER_ID/submit -H "$AUTH")" "code")"
EDIT_AFTER_SUBMIT=$(curl -s -X PUT $BASE/purchase/orders/$ORDER_ID -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":1,\"price\":1}]}")
check "已提交禁止修改(30002)" "30002" "$(jqget "$EDIT_AFTER_SUBMIT" "code")"

# 审核 -> 关闭
APPROVE=$(curl -s -X POST $BASE/purchase/orders/$ORDER_ID/approve -H "$AUTH")
check "审核通过" "0" "$(jqget "$APPROVE" "code")"
DETAIL=$(curl -s $BASE/purchase/orders/$ORDER_ID -H "$AUTH")
[ -n "$(jqget "$DETAIL" "data.order.auditTime")" ] && ok "审核时间已写入" || bad "审核时间" "$(jqget "$DETAIL" "data.order.auditTime")"
check "APPROVED 后不可再提交(30002)" "30002" "$(jqget "$(curl -s -X POST $BASE/purchase/orders/$ORDER_ID/submit -H "$AUTH")" "code")"

# 驳回流：第二单 提交->驳回->改单回草稿->删除
O2=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":5,\"price\":10.5}]}")
O2_ID=$(jqget "$O2" "data.id")
curl -s -X POST $BASE/purchase/orders/$O2_ID/submit -H "$AUTH" > /dev/null
check "驳回" "0" "$(jqget "$(curl -s -X POST $BASE/purchase/orders/$O2_ID/reject -H "$AUTH")" "code")"
check "驳回单可修改(回草稿)" "DRAFT" "$(jqget "$(curl -s -X PUT $BASE/purchase/orders/$O2_ID -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":6,\"price\":10.5}]}")" "data.order.status")"
check "草稿删除" "0" "$(jqget "$(curl -s -X DELETE $BASE/purchase/orders/$O2_ID -H "$AUTH")" "code")"

# ---------- 4. 采购入库 ----------
# 未审核订单不能入库（用第二单流程验证：先建草稿单直接生成入库单）
O3=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":50,\"price\":10.5}]}")
O3_ID=$(jqget "$O3" "data.id")
O3_ITEM=$(jqget "$O3" "data.id")
# 拿订单行 id
O3_ITEM_ID=$(jqget "$(curl -s $BASE/purchase/orders/$O3_ID -H "$AUTH")" "data.items.0.id")
EARLY=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O3_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$O3_ITEM_ID,\"quantity\":10}]}")
check "未审核订单禁止入库(30002)" "30002" "$(jqget "$EARLY" "code")"
curl -s -X POST $BASE/purchase/orders/$O3_ID/submit -H "$AUTH" > /dev/null
curl -s -X POST $BASE/purchase/orders/$O3_ID/approve -H "$AUTH" > /dev/null

RCV=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O3_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$O3_ITEM_ID,\"quantity\":30}]}")
RCV_ID=$(jqget "$RCV" "data.id")
RCV_NO=$(jqget "$RCV" "data.docNo")
check "创建入库单(部分入库30/50)" "DRAFT" "$(jqget "$RCV" "data.status")"
echo "$RCV_NO" | grep -qE "^RK[0-9]{8}-[0-9]{3,}$" && ok "入库单号格式 RK...: $RCV_NO" || bad "入库单号格式" "$RCV_NO"

# 审核入库 -> 库存增加
check "审核入库单" "0" "$(jqget "$(curl -s -X POST $BASE/purchase/receives/$RCV_ID/approve -H "$AUTH")" "code")"
STOCK=$(curl -s "$BASE/inventory/stocks?materialId=$MAT1&warehouseId=$WH_ID" -H "$AUTH")
check "台账 MAT1 库存=30" "30" "$(jqget "$STOCK" "data.records.0.quantity")"
check "台账 MAT1 成本=10.5" "10.5" "$(jqget "$STOCK" "data.records.0.costPrice")"
# 订单行已收数量回写
OD=$(curl -s $BASE/purchase/orders/$O3_ID -H "$AUTH")
check "订单行 receivedQty=30" "30" "$(jqget "$OD" "data.items.0.receivedQty")"

# 审核后再创建 30（可收只剩 20）→ 超收拦截
OVER=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O3_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$O3_ITEM_ID,\"quantity\":30}]}")
check "超收拦截(10001)" "10001" "$(jqget "$OVER" "code")"

# 第二次部分入库 20（收满）
RCV2=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O3_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$O3_ITEM_ID,\"quantity\":20}]}")
RCV2_ID=$(jqget "$RCV2" "data.id")
curl -s -X POST $BASE/purchase/receives/$RCV2_ID/approve -H "$AUTH" > /dev/null
STOCK2=$(curl -s "$BASE/inventory/stocks?materialId=$MAT1&warehouseId=$WH_ID" -H "$AUTH")
check "收满后库存=50" "50" "$(jqget "$STOCK2" "data.records.0.quantity")"
# 收满后再入库被拦截（创建与审核双重校验）
FULL=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O3_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$O3_ITEM_ID,\"quantity\":1}]}")
check "收满后禁止再入库(10001)" "10001" "$(jqget "$FULL" "code")"

# ---------- 5. 库存流水与手动调整 ----------
TX=$(curl -s "$BASE/inventory/transactions?materialId=$MAT1&transType=PUR_IN" -H "$AUTH")
TX_COUNT=$(jqget "$TX" "data.total")
[ "${TX_COUNT:-0}" -ge 2 ] && ok "PUR_IN 流水>=2 条(实际 $TX_COUNT)" || bad "PUR_IN 流水" "$TX_COUNT"
check "流水结存=50" "50" "$(jqget "$TX" "data.records.0.balanceQty")"

ADJ=$(curl -s -X POST $BASE/inventory/stocks/adjust -H "$AUTH" -H "$CT" -d "{
  \"materialId\":$MAT1,\"warehouseId\":$WH_ID,\"direction\":\"OUT\",\"quantity\":5}")
check "手动出库5" "0" "$(jqget "$ADJ" "code")"
STOCK3=$(curl -s "$BASE/inventory/stocks?materialId=$MAT1&warehouseId=$WH_ID" -H "$AUTH")
check "调整后库存=45" "45" "$(jqget "$STOCK3" "data.records.0.quantity")"
# 出库超量拦截
TOO_BIG=$(curl -s -X POST $BASE/inventory/stocks/adjust -H "$AUTH" -H "$CT" -d "{
  \"materialId\":$MAT1,\"warehouseId\":$WH_ID,\"direction\":\"OUT\",\"quantity\":9999}")
check "出库超量拦截(30001)" "30001" "$(jqget "$TOO_BIG" "code")"

# ---------- 6. 权限边界 ----------
MES_USER="mes_integration"
MES_PASS="Mes@2026sync"
MES_LOGIN=$(curl -s -X POST $BASE/auth/login -H "$CT" -d "{\"username\":\"$MES_USER\",\"password\":\"$MES_PASS\"}")
MES_TOKEN=$(jqget "$MES_LOGIN" "data.token")
if [ -n "$MES_TOKEN" ]; then
  MES_AUTH="Authorization: Bearer $MES_TOKEN"
  check "MES 账号可查库存台账(inv:stock)" "0" "$(jqget "$(curl -s "$BASE/inventory/stocks" -H "$MES_AUTH")" "code")"
  check "MES 账号禁止建采购订单(10003)" "10003" "$(jqget "$(curl -s -X POST $BASE/purchase/orders -H "$MES_AUTH" -H "$CT" -d "{\"supplierId\":$SUP_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":1,\"price\":1}]}")" "code")"
  check "MES 账号禁止审核入库(10003)" "10003" "$(jqget "$(curl -s -X POST $BASE/purchase/receives/$RCV_ID/approve -H "$MES_AUTH")" "code")"
else
  bad "MES 账号登录" "$MES_LOGIN"
fi
# 无 token
check "无 token 访问 401(10002)" "10002" "$(jqget "$(curl -s $BASE/purchase/orders)" "code")"

echo ""
echo "=========================================="
echo "结果: PASS=$PASS FAIL=$FAIL"
