#!/bin/bash
# 易宸 ERP 库存进阶端到端测试：安全库存预警 / 盘点盘盈盘亏 / 调拨（含成本结转与回滚）/ 权限边界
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
add2() { node -e "console.log((parseFloat('$1')+parseFloat('$2')).toFixed(2))"; }
sub2() { node -e "console.log((parseFloat('$1')-parseFloat('$2')).toFixed(2))"; }

# ---------- 1. 登录 ----------
LOGIN_RESP=$(curl -s -X POST $BASE/auth/login -H "Content-Type: application/json" \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
TOKEN=$(echo "$LOGIN_RESP" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
[ -n "$TOKEN" ] && ok "admin 登录获取 token" || { bad "admin 登录" "$LOGIN_RESP"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"
CT="Content-Type: application/json"

# ---------- 2. 基础数据（幂等） ----------
MAT=$(curl -s "$BASE/base/materials?pageNum=1&pageSize=1&keyword=MAT-E2E1" -H "$AUTH" | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const o=JSON.parse(d);console.log(o.data.records[0]?o.data.records[0].id:'')}catch{console.log('')}})")
[ -z "$MAT" ] && MAT=$(jqget "$(curl -s -X POST $BASE/base/materials -H "$AUTH" -H "$CT" -d '{"code":"MAT-E2E1","name":"端到端物料A","unit":"个","purchasePrice":10.5}')" "data.id")
# 调出仓必须是有库存的仓库：优先按编码 WH01，否则遍历仓库找有台账的
WH1=$(jqget "$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=1&keyword=WH01" -H "$AUTH")" "data.records.0.id")
if [ -z "$WH1" ]; then
  for WID in $(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=20" -H "$AUTH" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.records.map(r=>r.id).join(' '))}catch{console.log('')}})"); do
    HRESP=$(curl -s "$BASE/inventory/stocks?pageNum=1&pageSize=1&materialId=$MAT&warehouseId=$WID" -H "$AUTH")
    HQ=$(jqget "$HRESP" "data.records.0.quantity")
    if [ -n "$HQ" ]; then WH1=$WID; break; fi
  done
fi
WH2=$(curl -s "$BASE/base/warehouses?pageNum=1&pageSize=20" -H "$AUTH" \
  | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{const rs=JSON.parse(d).data.records;const w=rs.find(r=>String(r.id)!=='$WH1');console.log(w?w.id:'')}catch{console.log('')}})")
if [ -z "$WH1" ]; then WH1=$(jqget "$(curl -s -X POST $BASE/base/warehouses -H "$AUTH" -H "$CT" -d '{"code":"WH-E2E1","name":"端到端主仓"}')" "data.id"); fi
if [ -z "$WH2" ]; then WH2=$(jqget "$(curl -s -X POST $BASE/base/warehouses -H "$AUTH" -H "$CT" -d '{"code":"WH-E2E2","name":"端到端备仓"}')" "data.id"); fi
[ -n "$WH1" ] && [ -n "$WH2" ] && [ -n "$MAT" ] \
  && ok "基础数据就绪 wh1=$WH1 wh2=$WH2 mat=$MAT" || { bad "基础数据" "wh1=$WH1 wh2=$WH2 mat=$MAT"; exit 1; }

getqty() { # material warehouse -> qty
  jqget "$(curl -s "$BASE/inventory/stocks?pageNum=1&pageSize=1&materialId=$1&warehouseId=$2" -H "$AUTH")" "data.records.0.quantity"
}
Q0=$(getqty "$MAT" "$WH1")
[ -n "$Q0" ] && ok "读取初始库存 Q0=$(f2 "$Q0")" || { bad "读取初始库存" "无台账，请先跑采购+库存 e2e-test.sh"; exit 1; }

# ---------- 3. 安全库存预警 ----------
SAFE=$(add2 "$Q0" "1000")
check "设置安全库存" "0" "$(jqget "$(curl -s -X PUT $BASE/inventory/stocks/safety -H "$AUTH" -H "$CT" -d "{\"materialId\":$MAT,\"warehouseId\":$WH1,\"safetyQty\":$SAFE}")" "code")"
WARN=$(curl -s "$BASE/inventory/stocks/warning?pageNum=1&pageSize=20&warehouseId=$WH1" -H "$AUTH")
check "预警列表命中物料MAT" "$MAT" "$(jqget "$WARN" "data.records.0.materialId")"
check "预警台账安全库存=$SAFE" "$SAFE" "$(f2 "$(jqget "$WARN" "data.records.0.safetyQty")")"
check "台账显示安全库存字段" "$SAFE" "$(f2 "$(jqget "$(curl -s "$BASE/inventory/stocks?pageNum=1&pageSize=1&materialId=$MAT&warehouseId=$WH1" -H "$AUTH")" "data.records.0.safetyQty")")"
check "取消预警（安全库存=0）" "0" "$(jqget "$(curl -s -X PUT $BASE/inventory/stocks/safety -H "$AUTH" -H "$CT" -d "{\"materialId\":$MAT,\"warehouseId\":$WH1,\"safetyQty\":0}")" "code")"

# ---------- 4. 盘点：盘盈 ----------
REAL1=$(add2 "$Q0" "10")
CK1=$(curl -s -X POST $BASE/inventory/checks -H "$AUTH" -H "$CT" -d "{\"warehouseId\":$WH1,\"items\":[{\"materialId\":$MAT,\"realQty\":$REAL1}]}")
CK1_ID=$(jqget "$CK1" "data.id")
CK1_NO=$(jqget "$CK1" "data.docNo")
check "创建盘点单(盘盈10) DRAFT" "DRAFT" "$(jqget "$CK1" "data.status")"
echo "$CK1_NO" | grep -qE "^CK[0-9]{8}-[0-9]{3,}$" && ok "盘点单号格式 $CK1_NO" || bad "盘点单号格式" "$CK1_NO"
CK1_DETAIL=$(curl -s $BASE/inventory/checks/$CK1_ID -H "$AUTH")
check "账面快照=创建时库存" "$(f2 "$Q0")" "$(f2 "$(jqget "$CK1_DETAIL" "data.items.0.bookQty")")"
check "盘盈差异=+10" "10.00" "$(f2 "$(jqget "$CK1_DETAIL" "data.items.0.diffQty")")"
check "审核盘盈单" "0" "$(jqget "$(curl -s -X POST $BASE/inventory/checks/$CK1_ID/approve -H "$AUTH")" "code")"
Q1=$(getqty "$MAT" "$WH1")
check "盘盈后库存=Q0+10" "$(add2 "$Q0" "10")" "$(f2 "$Q1")"
TX1=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=CHECK_IN" -H "$AUTH")
check "CHECK_IN 流水关联盘点单号" "$CK1_NO" "$(jqget "$TX1" "data.records.0.bizNo")"

# ---------- 5. 盘点：盘亏 ----------
REAL2=$(sub2 "$Q1" "4")
CK2=$(curl -s -X POST $BASE/inventory/checks -H "$AUTH" -H "$CT" -d "{\"warehouseId\":$WH1,\"items\":[{\"materialId\":$MAT,\"realQty\":$REAL2}]}")
CK2_ID=$(jqget "$CK2" "data.id")
CK2_NO=$(jqget "$CK2" "data.docNo")
check "盘亏差异=-4" "-4.00" "$(f2 "$(jqget "$(curl -s $BASE/inventory/checks/$CK2_ID -H "$AUTH")" "data.items.0.diffQty")")"
check "审核盘亏单" "0" "$(jqget "$(curl -s -X POST $BASE/inventory/checks/$CK2_ID/approve -H "$AUTH")" "code")"
Q2=$(getqty "$MAT" "$WH1")
check "盘亏后库存=Q1-4" "$(sub2 "$Q1" "4")" "$(f2 "$Q2")"
TX2=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=CHECK_OUT" -H "$AUTH")
check "CHECK_OUT 流水关联盘点单号" "$CK2_NO" "$(jqget "$TX2" "data.records.0.bizNo")"

# ---------- 6. 调拨：正常 ----------
DEST0=$(getqty "$MAT" "$WH2")
[ -n "$DEST0" ] || DEST0="0.00"
TF=$(curl -s -X POST $BASE/inventory/transfers -H "$AUTH" -H "$CT" -d "{
  \"fromWarehouseId\":$WH1,\"toWarehouseId\":$WH2,
  \"items\":[{\"materialId\":$MAT,\"quantity\":3}]}")
TF_ID=$(jqget "$TF" "data.id")
TF_NO=$(jqget "$TF" "data.docNo")
check "创建调拨单 DRAFT" "DRAFT" "$(jqget "$TF" "data.status")"
echo "$TF_NO" | grep -qE "^TF[0-9]{8}-[0-9]{3,}$" && ok "调拨单号格式 $TF_NO" || bad "调拨单号格式" "$TF_NO"
# 同仓调拨被拦截
SAME=$(curl -s -X POST $BASE/inventory/transfers -H "$AUTH" -H "$CT" -d "{
  \"fromWarehouseId\":$WH1,\"toWarehouseId\":$WH1,\"items\":[{\"materialId\":$MAT,\"quantity\":1}]}")
check "同仓调拨被拦截(10001)" "10001" "$(jqget "$SAME" "code")"
check "审核调拨单" "0" "$(jqget "$(curl -s -X POST $BASE/inventory/transfers/$TF_ID/approve -H "$AUTH")" "code")"
Q3=$(getqty "$MAT" "$WH1")
DEST1=$(getqty "$MAT" "$WH2")
check "调出仓库存-3" "$(sub2 "$Q2" "3")" "$(f2 "$Q3")"
check "调入仓库存+3" "$(add2 "$DEST0" "3")" "$(f2 "$DEST1")"
TF_DETAIL=$(curl -s $BASE/inventory/transfers/$TF_ID -H "$AUTH")
[ -n "$(jqget "$TF_DETAIL" "data.items.0.price")" ] && ok "调拨行回写结转成本 price" || bad "调拨行回写结转成本" "$TF_DETAIL"
TXOUT=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=TRANSFER_OUT" -H "$AUTH")
TXIN=$(curl -s "$BASE/inventory/transactions?pageNum=1&pageSize=1&materialId=$MAT&transType=TRANSFER_IN" -H "$AUTH")
check "TRANSFER_OUT 流水关联调拨单号" "$TF_NO" "$(jqget "$TXOUT" "data.records.0.bizNo")"
check "TRANSFER_IN 流水关联调拨单号" "$TF_NO" "$(jqget "$TXIN" "data.records.0.bizNo")"

# ---------- 7. 调拨：库存不足回滚 ----------
BADQ=$(add2 "$Q3" "99999")
TFBAD=$(curl -s -X POST $BASE/inventory/transfers -H "$AUTH" -H "$CT" -d "{
  \"fromWarehouseId\":$WH1,\"toWarehouseId\":$WH2,
  \"items\":[{\"materialId\":$MAT,\"quantity\":$BADQ}]}")
TFBAD_ID=$(jqget "$TFBAD" "data.id")
check "超量调拨审核被拦截(30001)" "30001" "$(jqget "$(curl -s -X POST $BASE/inventory/transfers/$TFBAD_ID/approve -H "$AUTH")" "code")"
check "失败后调拨单仍为 DRAFT" "DRAFT" "$(jqget "$(curl -s $BASE/inventory/transfers/$TFBAD_ID -H "$AUTH")" "data.transfer.status")"
check "失败后调出仓库存未变" "$(f2 "$Q3")" "$(f2 "$(getqty "$MAT" "$WH1")")"
check "失败后调入仓库存未变" "$(f2 "$DEST1")" "$(f2 "$(getqty "$MAT" "$WH2")")"
check "删除失败草稿单" "0" "$(jqget "$(curl -s -X DELETE $BASE/inventory/transfers/$TFBAD_ID -H "$AUTH")" "code")"

# ---------- 8. 权限边界 ----------
if [ -n "$MES_PASS" ]; then
  MTOKEN=$(curl -s -X POST $BASE/auth/login -H "$CT" -d "{\"username\":\"mes_integration\",\"password\":\"$MES_PASS\"}" \
    | node -e "let d='';process.stdin.on('data',c=>d+=c).on('end',()=>{try{console.log(JSON.parse(d).data.token||'')}catch{console.log('')}})")
  if [ -n "$MTOKEN" ]; then
    check "MES 账号禁止访问盘点单(10003)" "10003" "$(jqget "$(curl -s $BASE/inventory/checks -H "Authorization: Bearer $MTOKEN")" "code")"
    check "MES 账号禁止访问调拨单(10003)" "10003" "$(jqget "$(curl -s $BASE/inventory/transfers -H "Authorization: Bearer $MTOKEN")" "code")"
    check "MES 账号禁止设置安全库存(10003)" "10003" "$(jqget "$(curl -s -X PUT $BASE/inventory/stocks/safety -H "Authorization: Bearer $MTOKEN" -H "$CT" -d "{\"materialId\":$MAT,\"warehouseId\":$WH1,\"safetyQty\":1}")" "code")"
  else
    echo "SKIP: MES 账号登录失败（MES_PASS 可能不正确）"
  fi
else
  echo "SKIP: 未设置 MES_PASS，跳过 MES 权限边界测试"
fi
check "无 token 访问盘点单返回 401" "401" "$(curl -s -o /dev/null -w "%{http_code}" $BASE/inventory/checks)"

echo "===== 结果：PASS=$PASS FAIL=$FAIL ====="
[ "$FAIL" -eq 0 ]
