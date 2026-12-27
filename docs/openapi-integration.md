# 易宸 ERP 开放平台对接说明（MES / WMS）

> 版本：V16（2026-12-14）  
> 协议：HTTPS + HMAC-SHA256 签名；只读同步接口 + 库存写接口（幂等）。  
> 管理入口：ERP 前端「开放平台」→ 创建应用 → 保存一次性 AppSecret。

## 1. 认证头

| Header | 说明 |
|---|---|
| `X-App-Key` | 应用标识，创建应用时生成 |
| `X-Timestamp` | 当前毫秒时间戳，如 `1797209818000` |
| `X-Nonce` | 随机串，8-64 位，仅允许字母、数字、`_`、`-`，10 分钟内不可重复 |
| `X-Signature` | HMAC-SHA256 结果，小写十六进制 |

服务端允许 ±5 分钟时钟偏差。生产环境需保证调用方 NTP 同步。

## 2. 签名算法

```
canonicalQuery  = 参数按键、值排序后 URL 编码，再以 & 拼接
bodyHash        = SHA256(请求体字节) 的小写十六进制；GET 空体为 e3b0c442...
stringToSign    = METHOD + "\n"
                + PATH + "\n"
                + canonicalQuery + "\n"
                + timestamp + "\n"
                + nonce + "\n"
                + bodyHash
signature       = HMAC-SHA256(AppSecret, stringToSign) 的小写十六进制
```

说明：
- `PATH` 为完整请求路径，包含 `/api/v1`，不含协议、域名与 `?query`。
- 参数名、参数值分别 URL 编码；空格编码为 `+`；先按键排序，同键再按值排序。
- 请求体参与签名，便于后续扩展写接口。

### Java 示例

```java
String canonical = params.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
        .collect(Collectors.joining("&"));
String bodyHash = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(body));
String toSign = method + "\n" + path + "\n" + canonical + "\n"
        + timestamp + "\n" + nonce + "\n" + bodyHash;
Mac mac = Mac.getInstance("HmacSHA256");
mac.init(new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256"));
String signature = HexFormat.of().formatHex(mac.doFinal(toSign.getBytes(UTF_8)));
```

### curl 示例

```bash
TS=$(date +%s000)
NONCE="mes-$(date +%s)-$RANDOM"
SIG=$(...按上述算法计算...)

curl "https://erp.example.com/api/v1/open/v1/base/materials?pageNum=1&pageSize=50" \
  -H "X-App-Key: ak_xxx" \
  -H "X-Timestamp: $TS" \
  -H "X-Nonce: $NONCE" \
  -H "X-Signature: $SIG"
```

## 3. 访问范围（scope）

| Scope | 可访问接口 |
|---|---|
| `base:read` | `/base/materials`、`/base/customers`、`/base/suppliers`、`/base/warehouses` |
| `inventory:read` | `/inventory/stocks`、`/inventory/stock-summary`、`/inventory/costs` |
| `purchase:read` | `/purchase/orders`、`/purchase/requisitions/status`、`/purchase/in-transit` |
| `sales:read` | `/sales/orders`、`/sales/open-items` |
| `inventory:write` | `POST /inventory/inbound`、`POST /inventory/outbound`（写操作，需幂等键） |
| `purchase:write` | `POST /purchase/requisitions`（MES 净需求 → 请购单，需幂等键） |

**MES 读接口需要的 scope**：`base:read,inventory:read,purchase:read,sales:read`；写接口另按最小权限授予（`inventory:write` / `purchase:write`），真机上 MES 把读与写拆成两个应用（读应用 `ak_edc8…` 只多给 `inventory:write`，请购单推送用另一个应用）。**少授一个不会报配置错，只会让对应接口回「无权限访问」，客户端降级成「该项未知」**——例如缺 `purchase:read` 时 MES 净需求页的采购件全部显示「—」，排查时先查 `sys_open_app.scopes`。

`/ping` 不要求 scope，用于连通性检查。写 scope 应与读 scope 分开授予，遵循最小权限原则。

## 4. 接口列表

基础路径：`/api/v1/open/v1`

| 方法 | 路径 | 参数 |
|---|---|---|
| GET | `/ping` | 无 |
| GET | `/base/materials` | `pageNum`、`pageSize`、`keyword`、`updatedTimeAfter` |
| GET | `/base/customers` | 同上 |
| GET | `/base/suppliers` | 同上 |
| GET | `/base/warehouses` | 同上 |
| GET | `/inventory/stocks` | `pageNum`、`pageSize`、`materialId`、`warehouseId`、`updatedTimeAfter` |
| GET | `/inventory/stock-summary` | `materialIds`（逗号分隔，最多 50 个） |
| GET | `/purchase/orders` | `pageNum`、`pageSize`、`keyword`、`status`、`updatedTimeAfter` |
| GET | `/purchase/requisitions/status` | `docNos`（逗号分隔，最多 20 个） |
| GET | `/purchase/in-transit` | `materialIds`（逗号分隔，最多 50 个） |
| GET | `/sales/orders` | 同上 |
| GET | `/sales/open-items` | `pageNum`、`pageSize`、`from`、`to`（按行交期过滤，ISO 日期） |
| GET | `/inventory/costs` | `bizNos`（逗号分隔业务单号，最多 50 个） |
| GET | `/inventory/batches` | `materialIds`（逗号分隔，最多 50 个）、`warehouseId`（**必填**）、`onlyAvailable`（默认 true） |
| POST | `/inventory/inbound` | JSON 请求体，见 §4.1（MES 工单完工入库） |
| POST | `/inventory/outbound` | JSON 请求体，见 §4.1（领料出库） |
| POST | `/inventory/quality-release` | JSON 请求体（检验单号 + 判定；合格/让步搬非限制、不合格搬冻结，无流水时 `skipped=true`） |
| POST | `/inventory/cost-adjust` | JSON 请求体（工单号 + 目标金额或分项成本，只调金额不调数量） |
| POST | `/purchase/requisitions` | JSON 请求体（MES 净需求推送，`sourceBizNo` + 行明细） |

`/inventory/stock-summary` 按 `materialId` 聚合**跨仓跨批**的结存：`quantity` 只算**非限制**状态（质检 / 冻结单独返回但不进可用），**不扣 `locked_qty`**（与库存台账「可用量」同口径）。**只回有台账行的物料**——没返回即该物料结存为 0（不是「查不到」）；单个物料可能同时有多仓多批，调用方不要自己再按仓去重加总。`/purchase/in-transit` 同理只回有在途的物料：已审核 PO 的未收差额 + 待审批/已审批请购单**尚未转单的剩余量**（`quantity − converted_qty`，已转单部分不重复计入），**没有交期字段**，因此调用方不能按时间分桶。

`/sales/open-items` 只返回**已审核且未交完**（`delivered_qty < quantity`）的销售订单行，供 MES MRP 做需求源；`deliveryDate` 取行交期（为空时退回订单日期并置 `dateFallback=true`）。注意响应里的 `total` 是字符串。

`/inventory/batches` 返回**批次桶**级明细（`inv_stock` 一行 = 仓 + 物料 + 批号），供 MES 选批使用（M112）：`batchNo`、`quantity`、`lockedQty`、`qcQty`、`blockedQty`、`costPrice`，左连 `base_batch` 档案带出 `expiryDate`、`supplierBatchNo`、`inspectionStatus`、`batchStatus`、`sourceType`、`sourceDocNo`（无档案时为 null，不报错）。两条调用方必须知道的口径：① **不返回 `DEFAULT`**——那是「未按批次管理」的公共桶，不是一个批次，返回它会让调用方以为库存有批次；② 默认只返回 `quantity > 0` 的桶（`onlyAvailable=false` 才回全量）；结果按 `expiry_date NULLS LAST, batch_no` 排好序（FEFO，先到期先出），调用方按顺序取即可。`warehouseId` 必填——批次桶是四维的，不带仓问不出任何桶。

分页：`pageSize` 最大 200，默认 50。  
增量：`updatedTimeAfter` 为 ISO-8601，如 `2026-12-14T00:00:00`；传入后按更新时间升序返回。

响应示例：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "records": [{ "id": "123", "code": "MAT-001", "name": "物料" }],
    "total": 1,
    "pageNum": 1,
    "pageSize": 50
  }
}
```

## 4.1 库存写接口（幂等）

MES 完工入库、委外领料出库通过 POST 接口写入库存。写接口在签名之上额外要求：

1. 应用需授予 `inventory:write` scope；
2. 请求体携带 `idempotencyKey`（4-128 位字母数字及 `_.:-`），如 `WO20261214-OP10-001`；
3. `idempotencyKey` 位于请求体内，已被 `SHA256(BODY)` 覆盖，无法被中间人篡改。

**请求体**

```json
{
  "idempotencyKey": "WO20261214-OP10-001",
  "materialId": 2129022398425522177,
  "warehouseId": 2129029096125083650,
  "quantity": 10,
  "price": 12.5,
  "externalNo": "WO-20261214-001",
  "remark": "工单完工入库"
}
```

- `materialId` / `warehouseId` / `quantity`（正数）必填；
- `price` 仅入库使用（移动加权成本），出库忽略；
- **入库不传 `price` 时沿用该物料在该仓库的当前结存成本**（无台账才按 0），用于 MES 领料红冲这类"只知道数量、不知道成本"的反向入库，避免按 0 入账稀释移动加权成本；
- `externalNo` 写入库存流水外部单号便于追溯。

**响应**

```json
{
  "code": 0,
  "data": {
    "bizNo": "MI20261214-001",
    "materialId": 2129022398425522177,
    "warehouseId": 2129029096125083650,
    "quantity": 10,
    "balanceQty": 25,
    "unitCost": 12.5,
    "costAmount": 125,
    "idempotent": false
  }
}
```

入库单号 `MI`、出库单号 `MO` + `yyyyMMdd` + 3 位流水。`idempotent=true` 表示命中幂等缓存，本次**未**重复变动库存，返回首次结果。

**成本字段（M21-A）**：`unitCost` / `costAmount` 是本笔过账的成本，正数。

- 出库取 `Σ(批数量 × 批成本)`；跨批不同价时 `unitCost` 是**加权均价**，金额以 `costAmount` 为准（`unitCost × quantity` 可能因四舍五入有极小差）。
- 入库取实际落账价（显式 `price` → `sourceBizNo` 原出库价 → 该批次结存价 → 0）。
- **成本是过账快照**：幂等命中回放的是首次过账时的成本（存于 `sys_open_idempotency.response_json`），期间成本变动不影响历史金额。

**成本回读**：`GET /inventory/costs?bizNos=MB202612170004,MB202612170005`，需 `inventory:read`。返回流水列表（一张单多行即多行），查不到的单号不补空行，超过 50 个直接报 `10001`。

```json
{
  "code": 0,
  "data": [
    { "bizNo": "MB202612170004", "materialId": 2128703411653185538, "warehouseId": 1,
      "batchNo": "MAT-002-20261216-9001", "quantity": 10, "direction": "OUT",
      "unitCost": 10, "costAmount": 100, "transTime": "2026-12-17T20:12:20" }
  ]
}
```

`direction` 为 `OUT` / `IN`，`quantity` 与 `costAmount` 一律正数（库内出库流水是「负数量 + 正金额」，接口已归一）。

**幂等与一致性规则**

- 同一应用 + 同一 `idempotencyKey` 只处理一次；网络超时重试请复用相同幂等键与相同请求内容。
- 幂等键相同但请求体不同（数量/物料/仓库任一变化，指纹不同）→ `40001`。
- 幂等记录与库存台账变动、流水在**同一事务**：库存不足（出库）时整单回滚，可换键或补足库存后重试。
- 并发的相同幂等键请求，未抢到者返回 `40002`，需稍后重试读取缓存结果。
- 幂等记录长期保留，用于业务对账；`nonce` 是传输层 10 分钟防重放，二者职责不同。

## 5. 错误处理

| HTTP | code | 场景 |
|---|---|---|
| 401 | 10002 | 缺少签名头、签名错误、时间戳过期、nonce 重放、应用停用 |
| 200 | 10003 | scope 不足（如无 `inventory:write` 调用写接口） |
| 200 | 10001 | 参数错误（如 pageSize > 200、幂等键/数量不合法、物料或仓库不存在） |
| 200 | 40001 | 幂等键重复但请求内容不一致 |
| 200 | 40002 | 相同幂等键请求正在处理中（并发），请稍后重试 |
| 200 | 30001 | 出库库存不足，整单回滚 |
| 503 | 10002 | nonce 校验依赖的 Redis 暂不可用 |

重放失败与签名失败不区分具体原因，避免向攻击者泄露细节；应用方日志可记录本地 nonce 与时间戳。

## 6. 密钥管理

- AppSecret 使用 AES-256-GCM 加密落库，列表接口永不返回明文或密文。
- 创建、重置密钥时只返回一次明文，关闭弹窗后无法再次查看。
- 生产环境必须通过环境变量设置主密钥：
  `YICHEN_OPENAPI_MASTER_SECRET=<高强度随机字符串>`
- 修改主密钥会导致已有应用密钥无法解密，必须重置所有应用密钥。
- 应用停用后立即拒绝请求；重置密钥后旧密钥立即失效。
