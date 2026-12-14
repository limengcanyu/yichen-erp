#!/bin/bash
# 易宸 ERP 发票管理端到端测试：销项/进项登记、部分开票、超额拦截、作废释放额度、权限边界
# 凭据运行时从 Login.vue 提取，脚本不含明文密码
BASE=http://127.0.0.1:18080/api/v1
LOGIN_VUE=/Users/rock/IdeaProjects/yichen-erp/yichen-erp-ui/src/views/Login.vue

ADMIN_USER=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/username:\s*'([^']+)'/);console.log(m?m[1]:'')")
ADMIN_PASS=$(node -e "const s=require('fs').readFileSync('$LOGIN_VUE','utf8');const m=s.match(/password:\s*'([^']+)'/);console.log(m?m[1]:'')")
[ -z "$ADMIN_PASS" ] && { echo "FAIL: cannot extract credentials"; exit 1; }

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
  curl -s -X POST "$BASE/base/$1" -H "$AUTH" -H "$CT" -d "$3" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.id?o.data.id:'')}catch{console.log('')}})"
}
create_invoice() { # type target amount
  curl -s -X POST "$BASE/finance/invoices" -H "$AUTH" -H "$CT" \
    -d "{\"invoiceType\":\"$1\",\"targetId\":$2,\"amount\":$3}"
}
issue_invoice() { # id invoiceNo
  curl -s -X POST "$BASE/finance/invoices/$1/issue" -H "$AUTH" -H "$CT" \
    -d "{\"invoiceNo\":\"$2\",\"invoiceTitle\":\"易宸测试抬头\",\"taxNo\":\"91310000TEST\",\"invoiceDate\":\"2026-12-06\"}"
}

CT="Content-Type: application/json"
LOGIN_RESP=$(curl -s -X POST "$BASE/auth/login" -H "$CT" -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(echo "$LOGIN_RESP" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"; CT="Content-Type: application/json"
SUFFIX="$$-$(date +%s)"

# ---------- 基础数据 + 生成应收应付 ----------
SUP=$(find_or_create "suppliers" "SUP-INV" '{"code":"SUP-INV","name":"发票测试供应商"}')
CUST=$(find_or_create "customers" "CUS-INV" '{"code":"CUS-INV","name":"发票测试客户"}')
MAT=$(find_or_create "materials" "MAT-INV" '{"code":"MAT-INV","name":"发票测试物料","unit":"个","purchasePrice":10.5}')
WH=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1&keyword=WH01" -H "$AUTH")" "data.records.0.id")
[ -n "$SUP" ] && [ -n "$CUST" ] && [ -n "$MAT" ] && [ -n "$WH" ] && ok "基础数据就绪" || { bad "基础数据" "sup=$SUP cust=$CUST mat=$MAT wh=$WH"; exit 1; }

PO=$(curl -s -X POST "$BASE/purchase/orders" -H "$AUTH" -H "$CT" -d "{\"supplierId\":$SUP,\"items\":[{\"materialId\":$MAT,\"quantity\":3,\"price\":10.5}]}")
PO_ID=$(jqget "$PO" "data.id")
curl -s -X POST "$BASE/purchase/orders/$PO_ID/submit" -H "$AUTH" >/dev/null
curl -s -X POST "$BASE/purchase/orders/$PO_ID/approve" -H "$AUTH" >/dev/null
PO_ITEM=$(jqget "$(curl -s "$BASE/purchase/orders/$PO_ID" -H "$AUTH")" "data.items.0.id")
RCV=$(curl -s -X POST "$BASE/purchase/receives" -H "$AUTH" -H "$CT" -d "{\"orderId\":$PO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$PO_ITEM,\"quantity\":3}]}")
RCV_ID=$(jqget "$RCV" "data.id"); RCV_NO=$(jqget "$RCV" "data.docNo")
check "采购入库审核" "0" "$(jqget "$(curl -s -X POST "$BASE/purchase/receives/$RCV_ID/approve" -H "$AUTH")" "code")"
AP_RESP=$(curl -s "$BASE/finance/payables?pageNum=1&pageSize=5&keyword=$RCV_NO" -H "$AUTH")
AP_ID=$(jqget "$AP_RESP" "data.records.0.id")
[ -n "$AP_ID" ] && ok "入库自动生成应付" || { bad "自动生成应付" "$AP_RESP"; exit 1; }
check "应付初始已开票=0" "0.00" "$(f2 "$(jqget "$AP_RESP" "data.records.0.invoicedAmount")")"

SO=$(curl -s -X POST "$BASE/sales/orders" -H "$AUTH" -H "$CT" -d "{\"customerId\":$CUST,\"items\":[{\"materialId\":$MAT,\"quantity\":2,\"price\":25}]}")
SO_ID=$(jqget "$SO" "data.id")
curl -s -X POST "$BASE/sales/orders/$SO_ID/submit" -H "$AUTH" >/dev/null
curl -s -X POST "$BASE/sales/orders/$SO_ID/approve" -H "$AUTH" >/dev/null
SO_ITEM=$(jqget "$(curl -s "$BASE/sales/orders/$SO_ID" -H "$AUTH")" "data.items.0.id")
SD=$(curl -s -X POST "$BASE/sales/deliveries" -H "$AUTH" -H "$CT" -d "{\"orderId\":$SO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$SO_ITEM,\"quantity\":2}]}")
SD_ID=$(jqget "$SD" "data.id"); SD_NO=$(jqget "$SD" "data.docNo")
check "销售出库审核" "0" "$(jqget "$(curl -s -X POST "$BASE/sales/deliveries/$SD_ID/approve" -H "$AUTH")" "code")"
AR_RESP=$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")
AR_ID=$(jqget "$AR_RESP" "data.records.0.id")
[ -n "$AR_ID" ] && ok "出库自动生成应收" || { bad "自动生成应收" "$AR_RESP"; exit 1; }
check "应收初始已开票=0" "0.00" "$(f2 "$(jqget "$AR_RESP" "data.records.0.invoicedAmount")")"
VOUCHER_COUNT_BEFORE=$(echo "$(curl -s "$BASE/finance/vouchers?pageNum=1&pageSize=10&keyword=$SD_NO" -H "$AUTH")" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>console.log(JSON.parse(d).data.total))")
check "出库仅生成 1 张凭证" "1" "$VOUCHER_COUNT_BEFORE"

# ---------- 销项部分开票 ----------
OUT_A=$(create_invoice OUTPUT "$AR_ID" 30); OUT_A_ID=$(jqget "$OUT_A" "data.id")
OUT_B=$(create_invoice OUTPUT "$AR_ID" 30); OUT_B_ID=$(jqget "$OUT_B" "data.id")
[ -n "$OUT_A_ID" ] && [ -n "$OUT_B_ID" ] && ok "登记两张 30 元销项草稿" || { bad "登记销项草稿" "$OUT_A / $OUT_B"; exit 1; }
check "销项草稿状态 DRAFT" "DRAFT" "$(jqget "$OUT_A" "data.status")"
check "销项单号格式 XF" "1" "$(jqget "$OUT_A" "data.docNo" | grep -cE '^XF[0-9]{8}-[0-9]{3,}$')"
check "来源单号=销售出库单" "$SD_NO" "$(jqget "$OUT_A" "data.sourceNo")"
OUT_NO_A="OUT-$SUFFIX-A"; OUT_NO_B="OUT-$SUFFIX-B"
check "销项 A 开票成功" "0" "$(jqget "$(issue_invoice "$OUT_A_ID" "$OUT_NO_A")" "code")"
check "应收已开票累计=30" "30.00" "$(f2 "$(jqget "$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
check "超额草稿 B 开票被拦截(10001)" "10001" "$(jqget "$(issue_invoice "$OUT_B_ID" "$OUT_NO_B")" "code")"
check "拦截后已开票仍=30" "30.00" "$(f2 "$(jqget "$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
check "已开票发票不能重复开票(30002)" "30002" "$(jqget "$(issue_invoice "$OUT_A_ID" "$OUT-$SUFFIX-DUP")" "code")"
check "作废销项 A" "0" "$(jqget "$(curl -s -X POST "$BASE/finance/invoices/$OUT_A_ID/void" -H "$AUTH")" "code")"
check "作废后已开票释放为 0" "0.00" "$(f2 "$(jqget "$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
check "作废发票不能重复作废(30002)" "30002" "$(jqget "$(curl -s -X POST "$BASE/finance/invoices/$OUT_A_ID/void" -H "$AUTH")" "code")"
check "原草稿 B 可重新开票" "0" "$(jqget "$(issue_invoice "$OUT_B_ID" "$OUT_NO_B")" "code")"
check "重新开票后已开票=30" "30.00" "$(f2 "$(jqget "$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
check "超额登记 31 元被拦截(10001)" "10001" "$(jqget "$(create_invoice OUTPUT "$AR_ID" 31)" "code")"
OUT_C=$(create_invoice OUTPUT "$AR_ID" 20); OUT_C_ID=$(jqget "$OUT_C" "data.id")
check "登记剩余 20 元销项" "0" "$(jqget "$OUT_C" "code")"
check "税局发票号码重复被拦截(10001)" "10001" "$(jqget "$(issue_invoice "$OUT_C_ID" "$OUT_NO_B")" "code")"
check "剩余 20 元使用新号码开票成功" "0" "$(jqget "$(issue_invoice "$OUT_C_ID" "OUT-$SUFFIX-C")" "code")"
check "应收已开票满额=50" "50.00" "$(f2 "$(jqget "$(curl -s "$BASE/finance/receivables?pageNum=1&pageSize=5&keyword=$SD_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
INV_LIST=$(curl -s "$BASE/finance/invoices?pageNum=1&pageSize=10&invoiceType=OUTPUT&targetId=$AR_ID" -H "$AUTH")
check "销项发票列表可查" "0" "$(jqget "$INV_LIST" "code")"
check "销项发票记录=3" "3" "$(jqget "$INV_LIST" "data.total")"
check "发票号码回显" "$OUT_NO_B" "$(jqget "$(curl -s "$BASE/finance/invoices/$OUT_B_ID" -H "$AUTH")" "data.invoiceNo")"
VOUCHER_COUNT_AFTER=$(echo "$(curl -s "$BASE/finance/vouchers?pageNum=1&pageSize=10&keyword=$SD_NO" -H "$AUTH")" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>console.log(JSON.parse(d).data.total))")
check "开票未重复生成凭证" "$VOUCHER_COUNT_BEFORE" "$VOUCHER_COUNT_AFTER"

# ---------- 进项票登记 ----------
IN_A=$(create_invoice INPUT "$AP_ID" 31.5); IN_A_ID=$(jqget "$IN_A" "data.id")
[ -n "$IN_A_ID" ] && ok "登记 31.5 元进项草稿" || { bad "登记进项草稿" "$IN_A"; exit 1; }
check "进项单号格式 JX" "1" "$(jqget "$IN_A" "data.docNo" | grep -cE '^JX[0-9]{8}-[0-9]{3,}$')"
check "进项来源单号=采购入库单" "$RCV_NO" "$(jqget "$IN_A" "data.sourceNo")"
check "进项开票成功" "0" "$(jqget "$(issue_invoice "$IN_A_ID" "IN-$SUFFIX-A")" "code")"
check "应付已开票=31.5" "31.50" "$(f2 "$(jqget "$(curl -s "$BASE/finance/payables?pageNum=1&pageSize=5&keyword=$RCV_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
check "进项票作废成功" "0" "$(jqget "$(curl -s -X POST "$BASE/finance/invoices/$IN_A_ID/void" -H "$AUTH")" "code")"
check "进项作废后应付已开票=0" "0.00" "$(f2 "$(jqget "$(curl -s "$BASE/finance/payables?pageNum=1&pageSize=5&keyword=$RCV_NO" -H "$AUTH")" "data.records.0.invoicedAmount")")"
check "作废后状态 VOID" "VOID" "$(jqget "$(curl -s "$BASE/finance/invoices/$IN_A_ID" -H "$AUTH")" "data.status")"

# ---------- 权限边界 ----------
if [ -n "$MES_PASS" ]; then
  MTOKEN=$(curl -s -X POST "$BASE/auth/login" -H "$CT" -d "{\"username\":\"mes_integration\",\"password\":\"$MES_PASS\"}" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
  if [ -n "$MTOKEN" ]; then
    check "MES 禁止查看发票(10003)" "10003" "$(jqget "$(curl -s "$BASE/finance/invoices" -H "Authorization: Bearer $MTOKEN")" "code")"
    check "MES 禁止开票(10003)" "10003" "$(jqget "$(curl -s -X POST "$BASE/finance/invoices/$OUT_B_ID/issue" -H "Authorization: Bearer $MTOKEN" -H "$CT" -d '{"invoiceNo":"NO"}')" "code")"
  else
    echo "SKIP: MES 账号登录失败"
  fi
else
  echo "SKIP: 未设置 MES_PASS，跳过 MES 权限边界测试"
fi
check "无 token 访问发票返回 401" "401" "$(curl -s -o /dev/null -w "%{http_code}" "$BASE/finance/invoices")"

echo "===== 结果：PASS=$PASS FAIL=$FAIL ====="
[ "$FAIL" -eq 0 ]
