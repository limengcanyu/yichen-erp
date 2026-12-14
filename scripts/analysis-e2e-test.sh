#!/bin/bash
# 易宸 ERP 经营分析端到端测试：账龄分桶、采购加权均价、库存周转、权限边界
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
f4() { node -e "console.log(parseFloat('$1').toFixed(4))"; }
find_or_create() {
  local FOUND=$(curl -s "$BASE/base/$1?pageNum=1&pageSize=1&keyword=$2" -H "$AUTH" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.records&&o.data.records[0]?o.data.records[0].id:'')}catch{console.log('')}})")
  if [ -n "$FOUND" ]; then echo "$FOUND"; return; fi
  curl -s -X POST "$BASE/base/$1" -H "$AUTH" -H "$CT" -d "$3" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data&&o.data.id?o.data.id:'')}catch{console.log('')}})"
}
row_field() { # json materialId field
  echo "$1" | M="$2" F="$3" node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);const r=(o.data.rows||[]).find(x=>String(x.materialId)===String(process.env.M));console.log(r?r[process.env.F]:'')}catch{console.log('')}})"
}
aging_total() { jqget "$(curl -s "$BASE/reports/aging?type=$1&asOf=$2" -H "$AUTH")" "data.total"; }
today() { date +%Y-%m-%d; }
days_later() { date -v+${1}d +%Y-%m-%d 2>/dev/null || date -d "+${1} days" +%Y-%m-%d; }
days_ago() { date -v-${1}d +%Y-%m-%d 2>/dev/null || date -d "-${1} days" +%Y-%m-%d; }

CT="Content-Type: application/json"
LOGIN_RESP=$(curl -s -X POST "$BASE/auth/login" -H "$CT" -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(jqget "$LOGIN_RESP" "data.token")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"
SUFFIX="$$-$(date +%s)"

# ---------- 基础数据 + 账龄基线 ----------
SUP=$(find_or_create "suppliers" "SUP-AN" '{"code":"SUP-AN","name":"分析测试供应商"}')
CUST=$(find_or_create "customers" "CUS-AN" '{"code":"CUS-AN","name":"分析测试客户"}')
MAT_CODE="MAT-AN-$SUFFIX"
MAT=$(find_or_create "materials" "$MAT_CODE" "{\"code\":\"$MAT_CODE\",\"name\":\"分析测试物料$SUFFIX\",\"unit\":\"个\",\"purchasePrice\":10}")
WH=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1&keyword=WH01" -H "$AUTH")" "data.records.0.id")
[ -n "$SUP" ] && [ -n "$CUST" ] && [ -n "$MAT" ] && [ -n "$WH" ] && ok "基础数据就绪" \
  || { bad "基础数据" "sup=$SUP cust=$CUST mat=$MAT wh=$WH"; exit 1; }

TODAY=$(today); FUTURE=$(days_later 200)
AR_BASE=$(aging_total AR "$TODAY"); AP_BASE=$(aging_total AP "$TODAY")
AR_FUTURE_BASE=$(aging_total AR "$FUTURE"); AP_FUTURE_BASE=$(aging_total AP "$FUTURE")
AR_OVER_BASE=$(jqget "$(curl -s "$BASE/reports/aging?type=AR&asOf=$TODAY" -H "$AUTH")" "data.over90")
AP_OVER_BASE=$(jqget "$(curl -s "$BASE/reports/aging?type=AP&asOf=$TODAY" -H "$AUTH")" "data.over90")
AR_FUTURE_OVER_BASE=$(jqget "$(curl -s "$BASE/reports/aging?type=AR&asOf=$FUTURE" -H "$AUTH")" "data.over90")
AP_FUTURE_OVER_BASE=$(jqget "$(curl -s "$BASE/reports/aging?type=AP&asOf=$FUTURE" -H "$AUTH")" "data.over90")
check "应收账龄基线可读" "0" "$(jqget "$(curl -s "$BASE/reports/aging?type=AR" -H "$AUTH")" "code")"
check "应付账龄基线可读" "0" "$(jqget "$(curl -s "$BASE/reports/aging?type=AP" -H "$AUTH")" "code")"
check "非法账龄类型拦截(10001)" "10001" "$(jqget "$(curl -s "$BASE/reports/aging?type=XX" -H "$AUTH")" "code")"

# ---------- 两笔采购：5*12 + 2*15，加权成本 12.8571 ----------
create_receive() {
  local QTY=$1 PRICE=$2
  local PO=$(curl -s -X POST "$BASE/purchase/orders" -H "$AUTH" -H "$CT" -d "{
    \"supplierId\":$SUP,\"items\":[{\"materialId\":$MAT,\"quantity\":$QTY,\"price\":$PRICE}]}")
  local PO_ID=$(jqget "$PO" "data.id")
  curl -s -X POST "$BASE/purchase/orders/$PO_ID/submit" -H "$AUTH" >/dev/null
  curl -s -X POST "$BASE/purchase/orders/$PO_ID/approve" -H "$AUTH" >/dev/null
  local PO_ITEM=$(jqget "$(curl -s "$BASE/purchase/orders/$PO_ID" -H "$AUTH")" "data.items.0.id")
  local RCV=$(curl -s -X POST "$BASE/purchase/receives" -H "$AUTH" -H "$CT" -d "{
    \"orderId\":$PO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$PO_ITEM,\"quantity\":$QTY}]}")
  local RCV_ID=$(jqget "$RCV" "data.id")
  curl -s -X POST "$BASE/purchase/receives/$RCV_ID/approve" -H "$AUTH" >/dev/null
  echo "$RCV_ID"
}
R1=$(create_receive 5 12); R2=$(create_receive 2 15)
[ -n "$R1" ] && [ -n "$R2" ] && ok "两笔采购入库审核完成" || { bad "采购入库" "r1=$R1 r2=$R2"; exit 1; }

# ---------- 销售出库：3*20，成本按 12.8571 ----------
SO=$(curl -s -X POST "$BASE/sales/orders" -H "$AUTH" -H "$CT" -d "{
  \"customerId\":$CUST,\"items\":[{\"materialId\":$MAT,\"quantity\":3,\"price\":20}]}")
SO_ID=$(jqget "$SO" "data.id")
curl -s -X POST "$BASE/sales/orders/$SO_ID/submit" -H "$AUTH" >/dev/null
curl -s -X POST "$BASE/sales/orders/$SO_ID/approve" -H "$AUTH" >/dev/null
SO_ITEM=$(jqget "$(curl -s "$BASE/sales/orders/$SO_ID" -H "$AUTH")" "data.items.0.id")
SD=$(curl -s -X POST "$BASE/sales/deliveries" -H "$AUTH" -H "$CT" -d "{
  \"orderId\":$SO_ID,\"warehouseId\":$WH,\"items\":[{\"orderItemId\":$SO_ITEM,\"quantity\":3}]}")
SD_ID=$(jqget "$SD" "data.id"); SD_NO=$(jqget "$SD" "data.docNo")
check "销售出库审核" "0" "$(jqget "$(curl -s -X POST "$BASE/sales/deliveries/$SD_ID/approve" -H "$AUTH")" "code")"

# ---------- 账龄 ----------
AR_NOW=$(aging_total AR "$TODAY"); AP_NOW=$(aging_total AP "$TODAY")
check "应收账龄增加 60" "60.00" "$(node -e "console.log((Number('$AR_NOW')-Number('$AR_BASE')).toFixed(2))")"
check "应付账龄增加 90" "90.00" "$(node -e "console.log((Number('$AP_NOW')-Number('$AP_BASE')).toFixed(2))")"
AR_CUR=$(curl -s "$BASE/reports/aging?type=AR&asOf=$TODAY" -H "$AUTH")
AP_CUR=$(curl -s "$BASE/reports/aging?type=AP&asOf=$TODAY" -H "$AUTH")
AR_FUT=$(curl -s "$BASE/reports/aging?type=AR&asOf=$FUTURE" -H "$AUTH")
AR_OVER_NOW=$(jqget "$AR_CUR" "data.over90"); AR_OVER_FUT=$(jqget "$AR_FUT" "data.over90")
check "当期应收无 90+ 逾期增量" "0.00" "$(node -e "console.log((Number('$AR_OVER_NOW')-Number('$AR_OVER_BASE')).toFixed(2))")"
check "未来截止日应收 90+ 增加 60" "60.00" "$(node -e "console.log((Number('$AR_OVER_FUT')-Number('$AR_FUTURE_OVER_BASE')).toFixed(2))")"
check "账龄各桶合计=总额(应收)" "$(f2 "$(jqget "$AR_CUR" "data.total")")" \
  "$(node -e "const o=JSON.parse(process.argv[1]).data;console.log((Number(o.notDue)+Number(o.d1To30)+Number(o.d31To60)+Number(o.d61To90)+Number(o.over90)).toFixed(2))" "$AR_CUR")"
AP_FUT=$(curl -s "$BASE/reports/aging?type=AP&asOf=$FUTURE" -H "$AUTH")
AP_OVER_FUT=$(jqget "$AP_FUT" "data.over90")
check "未来截止日应付 90+ 增加 90" "90.00" "$(node -e "console.log((Number('$AP_OVER_FUT')-Number('$AP_FUTURE_OVER_BASE')).toFixed(2))")"
check "账龄类型回显 AP" "AP" "$(jqget "$AP_CUR" "data.type")"

# ---------- 采购价格趋势 ----------
FROM=$(days_ago 30)
PRICE=$(curl -s "$BASE/reports/purchase-price?materialId=$MAT&from=$FROM&to=$TODAY" -H "$AUTH")
check "采购价格趋势可读" "0" "$(jqget "$PRICE" "code")"
check "物料名称回显" "分析测试物料$SUFFIX" "$(jqget "$PRICE" "data.materialName")"
check "采购总量=7" "7.00" "$(f2 "$(jqget "$PRICE" "data.totalQuantity")")"
check "采购总额=90" "90.00" "$(f2 "$(jqget "$PRICE" "data.totalAmount")")"
check "加权均价=90/7=12.8571" "12.8571" "$(f4 "$(jqget "$PRICE" "data.avgPrice")")"
check "月度点数量=1" "1" "$(jqget "$PRICE" "data.points.length")"
check "月度最低价=12" "12.0000" "$(f4 "$(jqget "$PRICE" "data.points.0.minPrice")")"
check "月度最高价=15" "15.0000" "$(f4 "$(jqget "$PRICE" "data.points.0.maxPrice")")"
check "月度均价=12.8571" "12.8571" "$(f4 "$(jqget "$PRICE" "data.points.0.avgPrice")")"
check "开始日期晚于结束日拦截(10001)" "10001" \
  "$(jqget "$(curl -s "$BASE/reports/purchase-price?materialId=$MAT&from=$TODAY&to=$FROM" -H "$AUTH")" "code")"

# ---------- 库存周转 ----------
TURN=$(curl -s "$BASE/reports/inventory-turnover?from=$FROM&to=$TODAY" -H "$AUTH")
check "库存周转可读" "0" "$(jqget "$TURN" "code")"
TX=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=SALE_OUT" -H "$AUTH")
TX_COST=$(f4 "$(jqget "$TX" "data.records.0.costAmount")")
check "周转出库数量=3" "3.0000" "$(f4 "$(row_field "$TURN" "$MAT" "outboundQty")")"
check "周转出库成本=流水成本 $TX_COST" "$TX_COST" "$(f4 "$(row_field "$TURN" "$MAT" "outboundCost")")"
check "当前库存=4" "4.0000" "$(f4 "$(row_field "$TURN" "$MAT" "stockQty")")"
check "库存金额=4*12.8571=51.4284" "51.4284" "$(f4 "$(row_field "$TURN" "$MAT" "stockValue")")"
check "周转率≈0.75" "0.7500" "$(f4 "$(row_field "$TURN" "$MAT" "turnoverRate")")"
check "慢周转计数包含该物料" "1" "$(node -e "const o=JSON.parse(process.argv[1]).data;console.log(o.slowMovingCount>=1?1:0)" "$TURN")"
OLD=$(curl -s "$BASE/reports/inventory-turnover?from=2000-01-01&to=2000-01-31" -H "$AUTH")
check "历史区间出库=0" "0.0000" "$(f4 "$(row_field "$OLD" "$MAT" "outboundQty")")"
check "历史区间仍有当前库存=4" "4.0000" "$(f4 "$(row_field "$OLD" "$MAT" "stockQty")")"

# ---------- 权限边界 ----------
if [ -n "$MES_PASS" ]; then
  MTOKEN=$(curl -s -X POST "$BASE/auth/login" -H "$CT" -d "{\"username\":\"mes_integration\",\"password\":\"$MES_PASS\"}" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
  if [ -n "$MTOKEN" ]; then
    check "MES 禁止访问账龄(10003)" "10003" "$(jqget "$(curl -s "$BASE/reports/aging" -H "Authorization: Bearer $MTOKEN")" "code")"
  else
    echo "SKIP: MES 账号登录失败"
  fi
else
  echo "SKIP: 未设置 MES_PASS，跳过 MES 权限边界测试"
fi
check "无 token 访问经营分析返回 401" "401" "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/reports/aging")"

echo "===== 结果：PASS=$PASS FAIL=$FAIL ====="
[ "$FAIL" -eq 0 ]
