#!/bin/bash
# 易宸 ERP 销售线端到端测试：销售订单 -> 销售出库 -> 库存扣减 -> 库存不足/超发拦截 -> 权限边界
# 凭据从 Login.vue 提取；基础数据幂等（先查再建）
BASE=http://127.0.0.1:18080/api/v1
LOGIN_VUE=/Users/rock/IdeaProjects/yichen-erp/yichen-erp-ui/src/views/Login.vue

ADMIN_USER=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/username:\s*'([^']+)'/);console.log(m?m[1]:'')")
ADMIN_PASS=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/password:\s*'([^']+)'/);console.log(m?m[1]:'')")
[ -z "$ADMIN_PASS" ] && { echo "FAIL: cannot extract credentials"; exit 1; }

PASS=0; FAIL=0
# MES 集成账号密码通过环境变量 MES_PASS 传入：MES_PASS=xxx bash sales-e2e-test.sh
MES_PASS_CANDIDATES=("$MES_PASS")
ok()  { PASS=$((PASS+1)); echo "PASS: $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL: $1  <-- $2"; }
check() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1" "expected=$2 actual=$3"; fi; }

LOGIN_RESP=$(curl -s -X POST $BASE/auth/login -H "Content-Type: application/json" \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(echo "$LOGIN_RESP" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
[ -n "$TOKEN" ] && ok "admin 登录" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"; CT="Content-Type: application/json"

jqget() { echo "$1" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);const p='$2'.split('.');let v=o;for(const k of p){if(v==null){v=null;break}v=v[k]}console.log(v===null||v===undefined?'':v)}catch{console.log('')}})"; }

# ---------- 基础数据（幂等） ----------
find_or_create() {
  local FOUND=$(curl -s "$BASE/base/$1?pageNum=1&pageSize=1&keyword=$2" -H "$AUTH" -H "$CT" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.records&&o.data.records[0]?o.data.records[0].id:'')}catch{console.log('')}})")
  if [ -n "$FOUND" ]; then echo "$FOUND"; return; fi
  curl -s -X POST $BASE/base/$1 -H "$AUTH" -H "$CT" -d "$3" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.id?o.data.id:'')}catch{console.log('')}})"
}
CUST_ID=$(find_or_create "customers" "CUS-E2E" '{"code":"CUS-E2E","name":"端到端客户"}')
MAT1=$(find_or_create "materials" "MAT-E2E1" '{"code":"MAT-E2E1","name":"端到端物料A","unit":"个","purchasePrice":10.5,"salePrice":20}')
WH_ID=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1" -H "$AUTH" -H "$CT")" "data.records.0.id")
[ -n "$CUST_ID" ] && [ -n "$MAT1" ] && [ -n "$WH_ID" ] && ok "基础数据就绪 cust=$CUST_ID mat=$MAT1 wh=$WH_ID" || bad "基础数据" "$CUST_ID/$MAT1/$WH_ID"

# ---------- 造库存：手动入库 100（幂等：先看当前库存） ----------
CUR_QTY=$(jqget "$(curl -s "$BASE/inventory/stocks?materialId=$MAT1&warehouseId=$WH_ID" -H "$AUTH")" "data.records.0.quantity")
[ -z "$CUR_QTY" ] && CUR_QTY=0
TARGET=$((CUR_QTY + 100))
ADJ=$(curl -s -X POST $BASE/inventory/stocks/adjust -H "$AUTH" -H "$CT" -d "{
  \"materialId\":$MAT1,\"warehouseId\":$WH_ID,\"direction\":\"IN\",\"quantity\":100,\"price\":10.5}")
check "造库存+100(原 $CUR_QTY)" "0" "$(jqget "$ADJ" "code")"

# ---------- 销售订单全流程 ----------
SO=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST_ID,\"orderDate\":\"$(date +%F)\",
  \"items\":[{\"materialId\":$MAT1,\"quantity\":40,\"price\":20},{\"materialId\":$MAT1,\"quantity\":1,\"price\":20}]}")
check "重复物料拦截(10001)" "10001" "$(jqget "$SO" "code")"

SO=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST_ID,\"orderDate\":\"$(date +%F)\",
  \"items\":[{\"materialId\":$MAT1,\"quantity\":40,\"price\":20}]}")
SO_ID=$(jqget "$SO" "data.id"); SO_NO=$(jqget "$SO" "data.docNo")
check "创建销售订单 DRAFT" "DRAFT" "$(jqget "$SO" "data.status")"
echo "$SO_NO" | grep -qE "^SO[0-9]{8}-[0-9]{3,}$" && ok "SO 单据号: $SO_NO" || bad "SO 单据号格式" "$SO_NO"
check "总金额=40*20=800" "800" "$(jqget "$SO" "data.totalAmount")"

# 客户不存在拦截
BAD_CUST=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":999999,\"items\":[{\"materialId\":$MAT1,\"quantity\":1,\"price\":1}]}")
check "客户不存在拦截(10001)" "10001" "$(jqget "$BAD_CUST" "code")"

# 提交 -> 审核
check "提交" "0" "$(jqget "$(curl -s -X POST $BASE/sales/orders/$SO_ID/submit -H "$AUTH")" "code")"
check "已提交禁止修改(30002)" "30002" "$(jqget "$(curl -s -X PUT $BASE/sales/orders/$SO_ID -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":1,\"price\":1}]}")" "code")"
check "审核" "0" "$(jqget "$(curl -s -X POST $BASE/sales/orders/$SO_ID/approve -H "$AUTH")" "code")"

# ---------- 销售出库 ----------
# 未审核订单不能出库
O2=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":10,\"price\":20}]}")
O2_ID=$(jqget "$O2" "data.id")
EARLY=$(curl -s -X POST $BASE/sales/deliveries -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O2_ID,\"warehouseId\":$WH_ID,\"items\":[]}")
check "未审核订单禁止出库(30002/10001)" "30002" "$(jqget "$EARLY" "code")"
curl -s -X POST $BASE/sales/orders/$O2_ID/submit -H "$AUTH" > /dev/null
curl -s -X POST $BASE/sales/orders/$O2_ID/approve -H "$AUTH" > /dev/null

SO_ITEM_ID=$(jqget "$(curl -s $BASE/sales/orders/$SO_ID -H "$AUTH")" "data.items.0.id")
SD=$(curl -s -X POST $BASE/sales/deliveries -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$SO_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$SO_ITEM_ID,\"quantity\":25}]}")
SD_ID=$(jqget "$SD" "data.id"); SD_NO=$(jqget "$SD" "data.docNo")
check "创建出库单(部分出库25/40)" "DRAFT" "$(jqget "$SD" "data.status")"
echo "$SD_NO" | grep -qE "^SD[0-9]{8}-[0-9]{3,}$" && ok "SD 单据号: $SD_NO" || bad "SD 单据号格式" "$SD_NO"

# 审核出库 -> 库存扣减
check "审核出库" "0" "$(jqget "$(curl -s -X POST $BASE/sales/deliveries/$SD_ID/approve -H "$AUTH")" "code")"
NEW_QTY=$(jqget "$(curl -s "$BASE/inventory/stocks?materialId=$MAT1&warehouseId=$WH_ID" -H "$AUTH")" "data.records.0.quantity")
check "库存扣减后=$TARGET-25" "$((TARGET - 25))" "$NEW_QTY"
OD=$(curl -s $BASE/sales/orders/$SO_ID -H "$AUTH")
check "订单行 deliveredQty=25" "25" "$(jqget "$OD" "data.items.0.deliveredQty")"

# 超发拦截（可发 15，填 20）
OVER=$(curl -s -X POST $BASE/sales/deliveries -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$SO_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$SO_ITEM_ID,\"quantity\":20}]}")
check "超发拦截(10001)" "10001" "$(jqget "$OVER" "code")"

# 库存不足拦截：O2 要 10 个但剩余库存可能不足？剩余=$((TARGET-25))>=15 足够。
# 造一个超量订单测试 30001
O3=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":999999,\"price\":20}]}")
O3_ID=$(jqget "$O3" "data.id")
curl -s -X POST $BASE/sales/orders/$O3_ID/submit -H "$AUTH" > /dev/null
curl -s -X POST $BASE/sales/orders/$O3_ID/approve -H "$AUTH" > /dev/null
O3_ITEM_ID=$(jqget "$(curl -s $BASE/sales/orders/$O3_ID -H "$AUTH")" "data.items.0.id")
SD2=$(curl -s -X POST $BASE/sales/deliveries -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$O3_ID,\"warehouseId\":$WH_ID,\"items\":[{\"orderItemId\":$O3_ITEM_ID,\"quantity\":999999}]}")
SD2_ID=$(jqget "$SD2" "data.id")
check "库存不足拦截(30001)" "30001" "$(jqget "$(curl -s -X POST $BASE/sales/deliveries/$SD2_ID/approve -H "$AUTH")" "code")"
SD2_STILL=$(curl -s $BASE/sales/deliveries/$SD2_ID -H "$AUTH")
check "库存不足时出库单保持 DRAFT(事务回滚)" "DRAFT" "$(jqget "$SD2_STILL" "data.delivery.status")"

# SALE_OUT 流水
TX=$(curl -s "$BASE/inventory/transactions?materialId=$MAT1&transType=SALE_OUT" -H "$AUTH")
TXN=$(jqget "$TX" "data.total")
[ "${TXN:-0}" -ge 1 ] && ok "SALE_OUT 流水>=1(实际 $TXN)" || bad "SALE_OUT 流水" "$TXN"
check "流水关联出库单号" "$SD_NO" "$(jqget "$TX" "data.records.0.bizNo")"

# ---------- 权限边界 ----------
MES_TOKEN=""
for MP in "${MES_PASS_CANDIDATES[@]}"; do
  MES_TOKEN=$(jqget "$(curl -s -X POST $BASE/auth/login -H "$CT" -d "{\"username\":\"mes_integration\",\"password\":\"$MP\"}")" "data.token")
  [ -n "$MES_TOKEN" ] && break
done
if [ -n "$MES_TOKEN" ]; then
  MES_AUTH="Authorization: Bearer $MES_TOKEN"
  check "MES 禁止建销售订单(10003)" "10003" "$(jqget "$(curl -s -X POST $BASE/sales/orders -H "$MES_AUTH" -H "$CT" -d "{\"customerId\":$CUST_ID,\"items\":[{\"materialId\":$MAT1,\"quantity\":1,\"price\":1}]}")" "code")"
  check "MES 禁止审核出库(10003)" "10003" "$(jqget "$(curl -s -X POST $BASE/sales/deliveries/$SD_ID/approve -H "$MES_AUTH")" "code")"
else
  bad "MES 登录" "token empty"
fi

echo ""
echo "=========================================="
echo "结果: PASS=$PASS FAIL=$FAIL"
