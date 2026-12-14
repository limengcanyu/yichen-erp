#!/bin/bash
# 易宸 ERP 财务凭证端到端测试：采购入库自动记账 / 销售出库自动记账 / 借贷平衡 / 冲销 / 科目余额 / 权限边界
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
voucher_by_bizno() { # keyword -> voucher id
  jqget "$(curl -s "$BASE/finance/vouchers?pageNum=1&pageSize=5&keyword=$1" -H "$AUTH")" "data.records.0.id"
}

# ---------- 1. 登录 ----------
LOGIN_RESP=$(curl -s -X POST $BASE/auth/login -H "Content-Type: application/json" \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(echo "$LOGIN_RESP" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"
CT="Content-Type: application/json"

# ---------- 2. 基础数据（幂等） ----------
SUP=$(find_or_create "suppliers" "SUP-E2E" '{"code":"SUP-E2E","name":"端到端供应商"}')
CUST=$(find_or_create "customers" "CUS-E2E" '{"code":"CUS-E2E","name":"端到端客户"}')
MAT=$(find_or_create "materials" "MAT-E2E1" '{"code":"MAT-E2E1","name":"端到端物料A","unit":"个","purchasePrice":10.5}')
WH=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1&keyword=WH01" -H "$AUTH")" "data.records.0.id")
[ -n "$SUP" ] && [ -n "$CUST" ] && [ -n "$MAT" ] && [ -n "$WH" ] \
  && ok "基础数据就绪 sup=$SUP cust=$CUST mat=$MAT wh=$WH" || { bad "基础数据" "sup=$SUP cust=$CUST mat=$MAT wh=$WH"; exit 1; }

# ---------- 3. 采购入库自动记账 ----------
PO=$(curl -s -X POST $BASE/purchase/orders -H "$AUTH" -H "$CT" -d "{
  \"supplierId\":$SUP,\"items\":[{\"materialId\":$MAT,\"quantity\":7,\"price\":10.5}]}")
PO_ID=$(jqget "$PO" "data.id")
curl -s -X POST $BASE/purchase/orders/$PO_ID/submit -H "$AUTH" > /dev/null
check "采购订单审核" "0" "$(jqget "$(curl -s -X POST $BASE/purchase/orders/$PO_ID/approve -H "$AUTH")" "code")"
RCV=$(curl -s -X POST $BASE/purchase/receives -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$PO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$(jqget "$(curl -s $BASE/purchase/orders/$PO_ID -H "$AUTH")" "data.items.0.id"),\"quantity\":7}]}")
RCV_ID=$(jqget "$RCV" "data.id")
RCV_NO=$(jqget "$RCV" "data.docNo")
check "采购入库审核" "0" "$(jqget "$(curl -s -X POST $BASE/purchase/receives/$RCV_ID/approve -H "$AUTH")" "code")"
PV_ID=$(voucher_by_bizno "$RCV_NO")
[ -n "$PV_ID" ] && ok "采购入库自动生成凭证 ($RCV_NO)" || { bad "采购入库自动记账" "未找到凭证"; exit 1; }
PV=$(curl -s $BASE/finance/vouchers/$PV_ID -H "$AUTH")
check "凭证号格式 PZ+日期+流水" "1" "$(jqget "$PV" "data.voucher.docNo" | grep -cE '^PZ[0-9]{8}-[0-9]{3,}$')"
check "凭证状态 POSTED" "POSTED" "$(jqget "$PV" "data.voucher.status")"
check "借方科目=1405 库存商品" "1405" "$(jqget "$PV" "data.lines.0.subjectCode")"
check "贷方科目=2202 应付账款" "2202" "$(jqget "$PV" "data.lines.1.subjectCode")"
check "借方金额=7*10.5=73.5" "73.50" "$(f2 "$(jqget "$PV" "data.lines.0.debitAmount")")"
check "贷方金额=7*10.5=73.5" "73.50" "$(f2 "$(jqget "$PV" "data.lines.1.creditAmount")")"
check "凭证借贷合计相等" "73.50/73.50" "$(f2 "$(jqget "$PV" "data.voucher.totalDebit")")/$(f2 "$(jqget "$PV" "data.voucher.totalCredit")")"
check "来源单据号回写凭证" "$RCV_NO" "$(jqget "$PV" "data.voucher.bizNo")"
# 重复审核不重复记账
check "重复审核入库单被拦截(30002)" "30002" "$(jqget "$(curl -s -X POST $BASE/purchase/receives/$RCV_ID/approve -H "$AUTH")" "code")"
PV_COUNT=$(jqget "$(curl -s "$BASE/finance/vouchers?pageNum=1&pageSize=50&keyword=$RCV_NO" -H "$AUTH")" "data.total")
check "重复审核未产生第二张凭证" "1" "$PV_COUNT"

# ---------- 4. 销售出库自动记账 ----------
SO=$(curl -s -X POST $BASE/sales/orders -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST,\"items\":[{\"materialId\":$MAT,\"quantity\":5,\"price\":20}]}")
SO_ID=$(jqget "$SO" "data.id")
curl -s -X POST $BASE/sales/orders/$SO_ID/submit -H "$AUTH" > /dev/null
curl -s -X POST $BASE/sales/orders/$SO_ID/approve -H "$AUTH" > /dev/null
SO_ITEM=$(jqget "$(curl -s $BASE/sales/orders/$SO_ID -H "$AUTH")" "data.items.0.id")
SD=$(curl -s -X POST $BASE/sales/deliveries -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$SO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$SO_ITEM,\"quantity\":5}]}")
SD_ID=$(jqget "$SD" "data.id")
SD_NO=$(jqget "$SD" "data.docNo")
check "销售出库审核" "0" "$(jqget "$(curl -s -X POST $BASE/sales/deliveries/$SD_ID/approve -H "$AUTH")" "code")"
SV_ID=$(voucher_by_bizno "$SD_NO")
[ -n "$SV_ID" ] && ok "销售出库自动生成凭证 ($SD_NO)" || { bad "销售出库自动记账" "未找到凭证"; exit 1; }
SV=$(curl -s $BASE/finance/vouchers/$SV_ID -H "$AUTH")
LINE_COUNT=$(echo "$SV" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>console.log(JSON.parse(d).data.lines.length))")
check "销售凭证分录数=4" "4" "$LINE_COUNT"
check "收入借方=1122 应收账款" "1122" "$(jqget "$SV" "data.lines.0.subjectCode")"
check "收入贷方=6001 主营业务收入" "6001" "$(jqget "$SV" "data.lines.1.subjectCode")"
check "收入金额=5*20=100" "100.00" "$(f2 "$(jqget "$SV" "data.lines.0.debitAmount")")"
check "成本借方=6401 主营业务成本" "6401" "$(jqget "$SV" "data.lines.2.subjectCode")"
check "成本贷方=1405 库存商品" "1405" "$(jqget "$SV" "data.lines.3.subjectCode")"
TX_RESP=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=SALE_OUT" -H "$AUTH")
COST=$(f2 "$(jqget "$TX_RESP" "data.records.0.costAmount")")
check "结转成本=出库流水成本 $COST" "$COST" "$(f2 "$(jqget "$SV" "data.lines.2.debitAmount")")"
TOTAL=$(node -e "console.log((100+parseFloat('$COST')).toFixed(2))")
check "销售凭证借贷合计=$TOTAL" "$TOTAL/$TOTAL" "$(f2 "$(jqget "$SV" "data.voucher.totalDebit")")/$(f2 "$(jqget "$SV" "data.voucher.totalCredit")")"

# ---------- 5. 科目余额表 + 冲销 ----------
BAL=$(curl -s "$BASE/finance/reports/subject-balance" -H "$AUTH")
check "科目余额接口正常" "0" "$(jqget "$BAL" "code")"
BAL_CODES=$(echo "$BAL" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>console.log(JSON.parse(d).data.map(r=>r.subjectCode).join(',')))")
echo "$BAL_CODES" | grep -q "1122" && ok "余额表含应收账款 1122" || bad "余额表含1122" "$BAL_CODES"
echo "$BAL_CODES" | grep -q "6001" && ok "余额表含主营业务收入 6001" || bad "余额表含6001" "$BAL_CODES"
BEFORE_2202=$(echo "$BAL" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{const r=JSON.parse(d).data.find(x=>x.subjectCode==='2202');console.log(r?r.creditTotal:0)})")
check "冲销采购凭证" "0" "$(jqget "$(curl -s -X POST $BASE/finance/vouchers/$PV_ID/void -H "$AUTH")" "code")"
check "冲销后状态 VOID" "VOID" "$(jqget "$(curl -s $BASE/finance/vouchers/$PV_ID -H "$AUTH")" "data.voucher.status")"
check "重复冲销被拦截(30002)" "30002" "$(jqget "$(curl -s -X POST $BASE/finance/vouchers/$PV_ID/void -H "$AUTH")" "code")"
AFTER_2202=$(curl -s "$BASE/finance/reports/subject-balance" -H "$AUTH" \
  | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{const r=JSON.parse(d).data.find(x=>x.subjectCode==='2202');console.log(r?r.creditTotal:0)})")
DELTA=$(node -e "console.log((parseFloat('$BEFORE_2202')-parseFloat('$AFTER_2202')).toFixed(2))")
check "冲销后科目余额减少 73.50" "73.50" "$DELTA"

# ---------- 6. 权限边界 ----------
if [ -n "$MES_PASS" ]; then
  MTOKEN=$(curl -s -X POST $BASE/auth/login -H "$CT" -d "{\"username\":\"mes_integration\",\"password\":\"$MES_PASS\"}" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
  if [ -n "$MTOKEN" ]; then
    check "MES 禁止访问凭证(10003)" "10003" "$(jqget "$(curl -s $BASE/finance/vouchers -H "Authorization: Bearer $MTOKEN")" "code")"
    check "MES 禁止访问科目余额(10003)" "10003" "$(jqget "$(curl -s $BASE/finance/reports/subject-balance -H "Authorization: Bearer $MTOKEN")" "code")"
  else
    echo "SKIP: MES 账号登录失败（MES_PASS 可能不正确）"
  fi
else
  echo "SKIP: 未设置 MES_PASS，跳过 MES 权限边界测试"
fi
check "无 token 访问凭证返回 401" "401" "$(curl -s -o /dev/null -w "%{http_code}" $BASE/finance/vouchers)"

echo "===== 结果：PASS=$PASS FAIL=$FAIL ====="
[ "$FAIL" -eq 0 ]
