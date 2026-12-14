#!/bin/bash
# 易宸 ERP 应收应付端到端测试：自动生成 / 部分核销 / 结清 / 超额拦截 / 核销流水 / 利润报表 / 权限边界
# 凭据运行时从 Login.vue 提取，脚本不含明文密码
BASE=http://127.0.0.1:18080/api/v1
LOGIN_VUE=/Users/rock/IdeaProjects/yichen-erp/yichen-erp-ui/src/views/Login.vue

ADMIN_USER=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/username:\s*'([^']+)'/);console.log(m?m[1]:'')")
ADMIN_PASS=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/password:\s*'([^']+)'/);console.log(m?m[1]:'')")
if [ -z "$ADMIN_PASS" ]; then echo "FAIL: cannot extract credentials from Login.vue"; exit 1; fi

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "PASS: $1"; }
bad()  { FAIL=$((FAIL+1)); echo "FAIL: $1  <-- $2"; }
check() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1" "expected=$2 actual=$3"; fi; }
jqget() { echo "$1" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);const p='$2'.split('.');let v=o;for(const k of p){if(v==null){v=null;break}v=v[k]}console.log(v===null||v===undefined?'':v)}catch(e){console.log('')}})"; }
f2() { node -e "console.log(parseFloat('$1').toFixed(2))"; }
find_or_create() {
  local FOUND=$(curl -s "$BASE/base/$1?pageNum=1&pageSize=1&keyword=$2" -H "$AUTH" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.records&&o.data.records[0]?o.data.records[0].id:'')}catch{console.log('')}})")
  if [ -n "$FOUND" ]; then echo "$FOUND"; return; fi
  curl -s -X POST $BASE/base/$1 -H "$AUTH" -H "$CT" -d "$3" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.id?o.data.id:'')}catch{console.log('')}})"
}
report_num() { # field from profit report
  jqget "$(curl -s $BASE/finance/reports/profit -H "$AUTH")" "data.$1"
}

# ---------- 1. 登录 ----------
LOGIN_RESP=$(curl -s -X POST $BASE/auth/login -H "Content-Type: application/json" \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(echo "$LOGIN_RESP" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"
CT="Content-Type: application/json"

# ---------- 2. 基础数据 + 利润报表基线 ----------
SUP=$(find_or_create "suppliers" "SUP-E2E" '{"code":"SUP-E2E","name":"端到端供应商"}')
CUST=$(find_or_create "customers" "CUS-E2E" '{"code":"CUS-E2E","name":"端到端客户"}')
MAT=$(find_or_create "materials" "MAT-E2E1" '{"code":"MAT-E2E1","name":"端到端物料A","unit":"个","purchasePrice":10.5}')
WH=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1&keyword=WH01" -H "$AUTH")" "data.records.0.id")
[ -n "$SUP" ] && [ -n "$CUST" ] && [ -n "$MAT" ] && [ -n "$WH" ] \
  && ok "基础数据就绪" || { bad "基础数据" "sup=$SUP cust=$CUST mat=$MAT wh=$WH"; exit 1; }
R0=$(report_num revenue); C0=$(report_num cost)
check "利润报表基线可读" "0" "$(jqget "$(curl -s $BASE/finance/reports/profit -H "$AUTH")" "code")"

# ---------- 3. 采购入库 -> 应付 ----------
PO=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP,\"items\":[{\"materialId\":$MAT,\"quantity\":3,\"price\":10.5}]}")
PO_ID=$(jqget "$PO" "data.id")
curl -s -X POST $BASE/purchase/orders/$PO_ID/submit -H "$AUTH" > /dev/null
curl -s -X POST $BASE/purchase/orders/$PO_ID/approve -H "$AUTH" > /dev/null
PO_ITEM=$(jqget "$(curl -s $BASE/purchase/orders/$PO_ID -H "$AUTH")" "data.items.0.id")
RCV=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$PO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$PO_ITEM,\"quantity\":3}]}")
RCV_ID=$(jqget "$RCV" "data.id"); RCV_NO=$(jqget "$RCV" "data.docNo")
check "采购入库审核" "0" "$(jqget "$(curl -s -X POST $BASE/purchase/receives/$RCV_ID/approve -H "$AUTH")" "code")"
AP=$(curl -s "$BASE/finance/payables?pageNum=1&pageSize=5&keyword=$RCV_NO" -H "$AUTH")
AP_ID=$(jqget "$AP" "data.records.0.id")
[ -n "$AP_ID" ] && ok "入库自动生成应付 ($RCV_NO)" || { bad "自动生成应付" "$AP"; exit 1; }
check "应付单号格式 YF" "1" "$(jqget "$AP" "data.records.0.docNo" | grep -cE '^YF[0-9]{8}-[0-9]{3,}$')"
check "应付金额=3*10.5=31.5" "31.50" "$(f2 "$(jqget "$AP" "data.records.0.amount")")"
check "应付初始状态 OPEN" "OPEN" "$(jqget "$AP" "data.records.0.status")"
check "应付未结金额=31.5" "31.50" "$(f2 "$(node -e "console.log(Number('$(jqget "$AP" "data.records.0.amount")')-Number('$(jqget "$AP" "data.records.0.settledAmount" || echo 0)'))")")"
# 部分付款
check "部分付款 10" "0" "$(jqget "$(curl -s -X POST $BASE/finance/payables/$AP_ID/settle -H "$AUTH" -H "$CT" -d '{"amount":10,"method":"BANK"}')" "code")"
AP1=$(curl -s "$BASE/finance/payables?pageNum=1&pageSize=5&keyword=$RCV_NO" -H "$AUTH")
check "部分付款后状态 PARTIAL" "PARTIAL" "$(jqget "$AP1" "data.records.0.status")"
check "已付金额=10" "10.00" "$(f2 "$(jqget "$AP1" "data.records.0.settledAmount")")"
check "超额付款被拦截(10001)" "10001" "$(jqget "$(curl -s -X POST $BASE/finance/payables/$AP_ID/settle -H "$AUTH" -H "$CT" -d '{"amount":100}')" "code")"
# 结清
check "结清剩余 21.5" "0" "$(jqget "$(curl -s -X POST $BASE/finance/payables/$AP_ID/settle -H "$AUTH" -H "$CT" -d '{"amount":21.5,"method":"BANK"}')" "code")"
AP2=$(curl -s "$BASE/finance/payables?pageNum=1&pageSize=5&keyword=$RCV_NO" -H "$AUTH")
check "结清后状态 SETTLED" "SETTLED" "$(jqget "$AP2" "data.records.0.status")"
check "结清后已付=31.5" "31.50" "$(f2 "$(jqget "$AP2" "data.records.0.settledAmount")")"
PAY_TX=$(curl -s "$BASE/finance/settlements?settleType=PAY&targetId=$AP_ID" -H "$AUTH")
PAY_COUNT=$(echo "$PAY_TX" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>console.log(JSON.parse(d).data.length))")
check "付款核销流水=2 条" "2" "$PAY_COUNT"
check "核销单号格式 HX" "1" "$(jqget "$PAY_TX" "data.0.docNo" | grep -cE '^HX[0-9]{8}-[0-9]{3,}$')"

# ---------- 4. 销售出库 -> 应收 ----------
SO=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST,\"items\":[{\"materialId\":$MAT,\"quantity\":2,\"price\":25}]}")
SO_ID=$(jqget "$SO" "data.id")
curl -s -X POST $BASE/sales/orders/$SO_ID/submit -H "$AUTH" > /dev/null
curl -s -X POST $BASE/sales/orders/$SO_ID/approve -H "$AUTH" > /dev/null
SO_ITEM=$(jqget "$(curl -s $BASE/sales/orders/$SO_ID -H "$AUTH")" "data.items.0.id")
SD=$(curl -s -X POST $BASE/sales/deliveries -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$SO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$SO_ITEM,\"quantity\":2}]}")
SD_ID=$(jqget "$SD" "data.id"); SD_NO=$(jqget "$SD" "data.docNo")
check "销售出库审核" "0" "$(jqget "$(curl -s -X POST $BASE/sales/deliveries/$SD_ID/approve -H "$AUTH")" "code")"
AR=$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")
AR_ID=$(jqget "$AR" "data.records.0.id")
[ -n "$AR_ID" ] && ok "出库自动生成应收 ($SD_NO)" || { bad "自动生成应收" "$AR"; exit 1; }
check "应收单号格式 YS" "1" "$(jqget "$AR" "data.records.0.docNo" | grep -cE '^YS[0-9]{8}-[0-9]{3,}$')"
check "应收金额=2*25=50" "50.00" "$(f2 "$(jqget "$AR" "data.records.0.amount")")"
check "超额收款被拦截(10001)" "10001" "$(jqget "$(curl -s -X POST $BASE/finance/receivables/$AR_ID/settle -H "$AUTH" -H "$CT" -d '{"amount":51}')" "code")"
check "全额收款 50" "0" "$(jqget "$(curl -s -X POST $BASE/finance/receivables/$AR_ID/settle -H "$AUTH" -H "$CT" -d '{"amount":50,"method":"BANK"}')" "code")"
AR1=$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")
check "收款后状态 SETTLED" "SETTLED" "$(jqget "$AR1" "data.records.0.status")"
REC_TX=$(curl -s "$BASE/finance/settlements?settleType=RECEIVE&targetId=$AR_ID" -H "$AUTH")
REC_COUNT=$(echo "$REC_TX" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>console.log(JSON.parse(d).data.length))")
check "收款核销流水=1 条" "1" "$REC_COUNT"

# ---------- 5. 利润报表增量核对 ----------
TX_RESP=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=SALE_OUT" -H "$AUTH")
COST=$(f2 "$(jqget "$TX_RESP" "data.records.0.costAmount")")
R1=$(report_num revenue); C1=$(report_num cost); P1=$(report_num grossProfit)
D_REV=$(node -e "console.log((Number('$R1')-Number('$R0')).toFixed(2))")
D_COST=$(node -e "console.log((Number('$C1')-Number('$C0')).toFixed(2))")
D_PROFIT=$(node -e "console.log((Number('$D_REV')-Number('$D_COST')).toFixed(2))")
check "利润报表收入增量=50" "50.00" "$D_REV"
check "利润报表成本增量=出库成本 $COST" "$COST" "$D_COST"
check "毛利润=收入-成本" "$D_PROFIT" "$(node -e "console.log((Number('$P1')-Number('$R0')+Number('$C0')).toFixed(2))")"
check "报表整体借贷恒等（累计利润=收入-成本）" "$(node -e "console.log((Number('$R1')-Number('$C1')).toFixed(2))")" "$(f2 "$P1")"

# ---------- 6. 权限边界 ----------
if [ -n "$MES_PASS" ]; then
  MTOKEN=$(curl -s -X POST $BASE/auth/login -H "$CT" -d "{\"username\":\"mes_integration\",\"password\":\"$MES_PASS\"}" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
  if [ -n "$MTOKEN" ]; then
    check "MES 禁止访问应收(10003)" "10003" "$(jqget "$(curl -s $BASE/finance/receivables -H "Authorization: Bearer $MTOKEN")" "code")"
    check "MES 禁止核销(10003)" "10003" "$(jqget "$(curl -s -X POST $BASE/finance/payables/$AP_ID/settle -H "Authorization: Bearer $MTOKEN" -H "$CT" -d '{"amount":1}')" "code")"
  else
    echo "SKIP: MES 账号登录失败（MES_PASS 可能不正确）"
  fi
else
  echo "SKIP: 未设置 MES_PASS，跳过 MES 权限边界测试"
fi
check "无 token 访问应收返回 401" "401" "$(curl -s -o /dev/null -w "%{http_code}" $BASE/finance/receivables)"

echo "===== 结果：PASS=$PASS FAIL=$FAIL ====="
[ "$FAIL" -eq 0 ]
