# 质检判定自动放行（M15）设计

> 状态：设计稿，待评审 → 开发 → 测试 → 真机/浏览器验收
> 前置：M14 库存状态维度（`inv_stock.qc_qty` / `blocked_qty` + `inv_status_transfer` 状态转移单，V28）
> 对标：SAP QM 的 UD（Usage Decision）+ 移动类型 321/322/343/344、Oracle Quality 的「检验后 disposition」、用友/金蝶的「报检→检验→入库状态转换」

## 1. 为什么做

M14 上线后，不合格品（`UNQUALIFIED`）会由 MES 完工入库直接落进 `inv_stock.qc_qty`，**出库领不走**——这是对的。但**放行仍然全靠人工**：仓库要打开 ERP「库存状态转移」页，一批一批手开单、审核。一个车间一天几十批，这条路走不通，最后一定会出现「反正要手工放行，不如让检验直接判合格」的绕过。

对标产品全是自动的：SAP 里 QM 的 UD 一判，系统按检验批库存（`INSME`）自动做 321（转 `LABST`）或 349（转冻结/退货）；Odoo 判定通过直接把 quant 从 QC location 挪回 stock location。M15 补的就是这一步：**MES 判定 → ERP 自动搬库存状态**，人只在异常（判定失败需评审、复检）时介入。

## 2. 范围

**做**

1. ERP 开放平台新增写接口 `POST /api/v1/open/v1/inventory/quality-release`（HMAC + 请求体幂等键），按判定结果自动建「库存状态转移单」并直接审核。
2. MES 检验单**确认**（`confirm`，不是 `judge`）后写 Outbox 事件 `INSPECTION_DECIDED`，由投递器推给 ERP；失败重试、超限 DEAD、可在 Outbox Ops 页手工重投（现成能力）。
3. ERP 侧「数量与状态」以**自家台账为准**，不接受 MES 传数量（避免跨系统数量漂移导致残留质检库存或超量报错）。
4. 库存状态转移列表里能看出这是自动单：`remark` 写「MES 检验单 IQC… 判定 PASS 自动放行」，`auditor_id` 为空、`audit_time` 有值。

**不做**

- 不按抽样数量拆批（MES 判定是整批判定，抽样 5 件不代表只放行 5 件；真要做「按数量分批放行」需要 MES 侧先把批次拆开，属于批次管理专项）。
- 不做「检验中自动锁定」：投料前就锁库存要改领料校验链路，且 MES 目前没有「报检即锁」的语义，价值低于成本。
- 不做 UD 撤销的自动回滚：放行后发现判错，走 ERP 人工反向转移（`UNRESTRICTED → QC/BLOCKED`），单号可追溯即可。
- 不做 NCR 与冻结库存的强绑定：NCR 是 MES 的质量记录，冻结是 ERP 的库存事实，两者通过 `inspectionNo` 关联展示，不做自动联动（避免一个 NCR 关闭就把库存解冻这种危险默认）。
- 不做 MES 前端「已放行」状态回显：Outbox Ops 页已有投递状态，检验单详情暂不加徽标。

## 3. 时序论证（先说清这条，接口才敢「跳过」）

M15 最容易做错的地方，是误以为「UD 一定晚于完工入库」。实际不是：检验可以判在完工之前。所以先确认现有链路的时序事实：

**事实 1：MES 完工回写时上报的质量结论不是写死的 `UNINSPECTED`。** `WorkOrderServiceImpl.writeOutbox` 在 `WO_COMPLETED` 事件里调 `QualityFinishedGoodsPort.resolve(workOrderId)`，实现 `QualityFinishedGoodsPort`（quality 模块）取该工单**最新一张 `CONFIRMED` 检验单**（优先 `FINAL`）的判定，映射成 `QUALIFIED / CONCESSION / UNQUALIFIED`，取不到才是 `UNINSPECTED`。

**事实 2：UD 只在 `confirm` 时发一次，之后判定不再变。** `judge` 写结果（可改）、`confirm` 才生效且不可再改，FAIL 的 NCR 也在 `confirm` 生成。复检是**新检验单**，不是改老单。

把两件事拼起来，就得到下面这张「谁先谁后都不出错」的表：

| 时序 | 入库时上报 | 库存落点 | UD 到达时 ERP 看到 | M15 动作 |
|---|---|---|---|---|
| 判定 → 确认 → 完工 | `QUALIFIED` | 非限制 | 已在非限制 | `SKIP`（幂等键仍落库） |
| 判定 → 确认 → 完工 | `UNQUALIFIED` | 质检 | 已在质检 | `SKIP` |
| 判定 → 确认 → 完工 | `CONCESSION` | 非限制 | 已在非限制 | `SKIP` |
| 完工 → 判定确认，判 `PASS` | `UNINSPECTED` | 非限制 | 已在非限制 | `SKIP` |
| 完工 → 判定确认，判 `FAIL` | `UNINSPECTED` | 非限制 | 非限制有余量 | `UNRESTRICTED → BLOCKED` |
| 完工 → 判定 `FAIL`（落质检）→ 复检 `PASS` | 复检单 `QUALIFIED`（若入库在复检后）/ `UNQUALIFIED`（若入库在复检前） | 非限制 / 质检 | 视情况 | `SKIP` 或 `QC → UNRESTRICTED` |
| 复检通过但库存已被冻结 | — | 冻结 | 冻结有余量 | `BLOCKED → UNRESTRICTED` |
| 工单没入库（取消/未完工） | — | 无台账 | 无 `MES_IN` 流水 | `SKIP`，原因写明 |

结论：**「判定 PASS 但还没入库」这种情况不会造成滞留**，因为入库那一刻 MES 会带着 `QUALIFIED` 过来，ERP 直接落非限制，不需要任何人再放行。所以接口对「无流水 / 已在目标状态」一律 `SKIP` 是安全的，MES 侧也不该重试。

**这个安全性的前提是事实 1 一直成立。** 如果以后有人把 `QualityFinishedGoodsPort.resolve` 改成「只认 `FINAL`」或「固定返 `UNINSPECTED`」，`SKIP` 就会变成永久滞留质检库存。改那段代码前先读这一节。

## 3.1 接口怎么定源状态

正因为落点取决于入库时上报的结论，接口不能假设「源状态固定是 QC」。正确做法：**先按判定算出目标状态**（`PASS`/`CONCESSION` → `UNRESTRICTED`，`FAIL` → `BLOCKED`），再看该物料在该仓当前落在哪些状态、各有余量，从「不是目标状态且余量 > 0」的状态里挑源，顺序 `QC → UNRESTRICTED → BLOCKED`；已经在目标状态就直接 `SKIP`。

**数量口径**：搬「该状态当前的整批余量」，不搬入库流水里的历史数量。因为入库后可能已经做过部分转移（例如手工先冻了一半），按历史数量搬会超量报 30001，或者留下放不干净的残留。

**批次口径**：`InventoryService.transferStatus` 现在只动默认批次行（内部写死 `BATCH_DEFAULT` 调 `stockMapper.moveStatusQty`），M14 的状态转移单也是这个口径。M15 沿用，不额外支持按批次放行——带批次入库的物料做状态转移会报「不足」，这是 M14 的既有限制，等批次维度专项一起做。取台账用 `getStock(materialId, warehouseId)`（默认批次），与转移口径完全一致，不会出现「按 A 批次算余量、B 批次被改」的错配。

## 4. ERP 接口契约

```
POST /api/v1/open/v1/inventory/quality-release
Header: X-App-Key / X-Timestamp / X-Nonce / X-Signature   （沿用 OpenApiSignatureFilter）
权限: hasAuthority('SCOPE_inventory:write')
```

请求体（`QualityReleaseRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `idempotencyKey` | string 4–128 | 是 | MES 生成，格式 `UD:{检验单号}`；复检产生新检验单号，天然是新键 |
| `externalNo` | string | 是 | MES 工单号，用于反查完工入库流水（`inv_transaction.biz_no`） |
| `inspectionNo` | string | 是 | 检验单号，写进转移单 `remark` 便于追溯（流水 `biz_no` 记转移单号，见第 5 章第 6 步） |
| `decision` | string | 是 | `PASS` / `CONCESSION` / `FAIL`，其它值报 10001 |
| `remark` | string | 否 | 追加到转移单备注尾部 |

响应体（`QualityReleaseResponse`）：

| 字段 | 说明 |
|---|---|
| `bizNo` | 生成的转移单号（`STyyyyMMdd-XXX`），`skipped=true` 时为 null |
| `fromStatus` / `toStatus` | 实际转移方向，跳过时为 null |
| `quantity` | 实际转移数量，跳过时为 0 |
| `balanceQty` | 转入状态的结存数量 |
| `skipped` | true 表示本次无需变动库存（已在目标状态 / 无入库流水） |
| `reason` | 跳过原因，如「已于 2026-12-17 11:30 处于非限制使用状态，无需重复放行」 |
| `idempotent` | true 表示命中了同 key 的历史结果 |

响应只回「成了没有、搬了多少、单号是什么」，不回单据详情——MES 侧不需要，省一次序列化。字段名对齐库存写接口（`StockWriteResponse.bizNo`），两个接口在 MES 客户端里可以用同一套解析习惯。

**错误语义**

- 40001：同 `idempotencyKey` 但请求内容不同（MES 侧按不可恢复处理，直接 DEAD）。
- 40002：同 key 正在处理中，可重试。
- 30001：库存不足。正常路径不会出现（数量取自台账当前余量），出现即说明两张 UD 并发抢同一批库存；**MES 侧应把它当可重试**（见第 6 章的客户端改动），退避重试时按最新余量重算就能成功，而不是一撞就 DEAD。
- `code=0 + skipped=true` **不是错误**，MES 侧记 `SENT` 并在 `last_error` 里留跳过原因。

## 5. ERP 侧实现

新增 `yichen-erp-openapi`：

- `dto/QualityReleaseRequest.java`、`dto/QualityReleaseResponse.java`
- `service/OpenApiIdempotencySupport.java`（从 `OpenApiWriteService` 抽出的幂等组件，见下）
- `service/OpenApiQualityReleaseService.java`：幂等校验（`api` 常量 `inventory:quality-release`）→ 反查入库流水 → 定源状态与数量 → 调 `InvStatusTransferService.create + approve` → 写响应。
- `OpenApiWriteController` 加一个方法 `@PostMapping("/inventory/quality-release")`。

**为什么要抽幂等组件**：幂等逻辑现在长在 `OpenApiWriteService` 里（`selectOne(appKey, idemKey)` → 同 hash 取缓存 / 异 hash 40001 / PROCESSING 40002 → insert PROCESSING → 业务 → 置 SUCCESS 存 `response_json` → 唯一索引冲突兜并发），约 60 行。新接口直接复制一份，就变成两套实现，一处修另一处漏——这正是「两侧 DTO 不同步」踩过的坑的同类。抽 `OpenApiIdempotencySupport`（`@Component`）暴露三个方法：

- `SysOpenIdempotency begin(String api, String appKey, String idemKey, String requestHash, String docNo, String remark)`：命中 SUCCESS 返回记录（调用方自行反序列化 `responseJson` 回填 `idempotent=true`），命中 PROCESSING 抛 40002，同 key 异 hash 抛 40001，否则 insert PROCESSING 返回新记录。**不预设单号**——业务单号是业务方法才知道的，`begin` 只管幂等（质量放行的单号由库存模块发，传 null，成功后再 `setDocNo`）；`remark` 存请求摘要，便于在库里直接看出这条记录做了什么。
- `void markSuccess(SysOpenIdempotency record, Object response)`：序列化响应 + 置 SUCCESS + `updateById`（`docNo` 由调用方在此之前 set）。
- `void validateKey(String key)` / `void requireContext(String appKey, String requestHash)`：正则与非空校验（`IDEM_PATTERN` 移到这里，`OpenApiWriteService` 引用常量）。
- `String nextDocNo(String prefix)`：按前缀取下一个流水号（MI/MO 这类开放平台自己发的单号）。

`OpenApiWriteService` 改为调它，行为不变（现有 3 个写接口的测试必须全绿，这是这次重构的验收线）。抽取只动结构不动语义；若嫌风险大，退路是新服务直接依赖 `OpenApiWriteService` 的私有复制，但**不推荐**。

复用，不改动：

- `InvStatusTransferService.create(StatusTransferRequest)` + `approve(id)`：单号、方向白名单、条件更新、镜像流水全部现成。`currentUserId()` 在开放平台线程拿不到用户返回 null，`auditor_id` 留空、`audit_time` 有值——「系统自动审核」的语义，靠 `remark` 里的检验单号追溯。**不为自动单新增 auditor 字段**。
- `InventoryService.transferStatus`：条件更新兜并发，更新 0 行抛 30001 让整单回滚。

反查与定源逻辑（`OpenApiQualityReleaseService`）：

1. `inv_transaction` 找 `biz_no = externalNo AND trans_type = 'MES_IN' AND quantity > 0` 的最近一条，拿 `material_id / warehouse_id`；找不到 → `skipped=true, reason="未找到工单 X 的完工入库流水"`。
2. `inventoryService.getStock(materialId, warehouseId)` 取默认批次台账（与 `transferStatus` 的操作对象一致，见 3.1）。
3. 目标状态：`PASS`/`CONCESSION` → `UNRESTRICTED`；`FAIL` → `BLOCKED`。
4. 源状态：按 `QC → UNRESTRICTED → BLOCKED` 顺序找第一个「不是目标状态且该状态余量 > 0」的；都为空 → `skipped=true, reason="该物料在该仓当前无可转移库存"`；已经是目标状态 → `skipped=true, reason="已处于 X 状态，无需重复放行"`。
5. 数量 = 源状态在该仓默认批次的**全部余量**。
6. 建单：`items` 一行（`materialId / warehouseId / quantity`，明细 DTO 没有 `batchNo`），`remark = "MES 检验单 " + inspectionNo + " 判定 " + decision + " 自动放行"`，再 `approve`。**库存流水 `biz_no` 记转移单号 `ST…`**（`transferStatus` 的入参就是它），不是检验单号——要按检验单反查，走转移单 `remark`，或开放平台幂等表 `sys_open_idempotency`（`idem_key = UD:{inspectionNo}`、`doc_no = 该 ST 单号`）。
7. 审核，回填响应。

**并发**：两张 UD 同时到达同一物料（不同检验单）时，`transferStatus` 的条件更新保证后到的那张超量失败并整单回滚，幂等记录同事务回滚，MES 可重试；重试时源状态余量已变，正确结果由第 4 步重新算。

## 6. MES 侧实现

触发点：`InspectionServiceImpl.confirm`（判定**确认**，不是 `judge`）——判定可能是检验员初判，确认才是生效，且 FAIL 的 NCR 也在这里生成，语义一致。

- 新增 `INSPECTION_DECIDED` topic（`OutboxDispatcher.TOPIC_INSPECTION_DECIDED`）。quality 模块不能反向依赖 openapi，所以 `InspectionServiceImpl` 里放的是**同值私有常量** + 注释指向 dispatcher；靠 `OutboxDispatchTest` 断言「EPR 桩真的收到了这个路径」兜住两处字符串一致性（topic 不一致时事件永不投递，测试必红）。
- `confirm` 内写 `OutboxEvent`：`topic=INSPECTION_DECIDED`、`docNo = 检验单号`（BaseEntity 字段，列表按它反查）、`sendStatus=NEW`、`retryCount=0`、租户由拦截器带；`payload` 用 `LinkedHashMap` + `ObjectMapper` 拼（**quality 模块不能依赖 openapi 的 DTO**，与 `MaterialIssueServiceImpl.writeOutbox` 同款写法）：
  ```json
  {"inspectionNo":"IQC20261217-001","workOrderDocNo":"WO20261217-003",
   "decision":"FAIL","workOrderId":"…","confirmedAt":"2026-12-17T11:30:00"}
  ```
- 工单号来源：`InspectionOrder.workOrderId` → 查 `WorkOrderMapper` 拿 `docNo`（quality 已依赖 execution，不新增依赖）。工单为空（来料检/过程检无工单）时不写事件——只有成品检才涉及整批库存放行。
- `OutboxDispatcher` 加分支 → 新 `InspectionDecidedHandler`（openapi 模块）→ `ErpOpenApiClient.releaseQuality(req)`：
  - `idempotencyKey = "UD:" + inspectionNo`
  - `externalNo = workOrderDocNo`、`inspectionNo`、`decision`
  - 走 `client.post(QUALITY_RELEASE_PATH, body)`，签名复用 `ErpSignatures`。
- `ErpOpenApiClient` 加 `releaseQuality(...)` 方法 + `dto/QualityReleaseRequest/Response`（与 ERP 字段一一对应；**两侧 DTO 必须同步**，这条坑已经踩过）。
- `retryableCode(int)` 从 `40002 / 10005` 扩到加 `30001`：放行场景下库存不足就是并发冲突，重试有意义（入库/出库接口原本不会撞到 30001，扩大口径对它们无影响）。

**幂等与重投**：`UD:{inspectionNo}` 保证同一检验单只放行一次；复检生成新检验单号 → 新键 → 允许再次放行（第 3 章「冻结后复检」行）。工单数量被改动后重投会命中 40001 → 投递器置 DEAD，人工在 Outbox Ops 页处理。

## 7. 失败与降级

| 情况 | 行为 |
|---|---|
| ERP 不可达 / 5xx | `ErpCallException(retryable=true)` → `FAILED` + 指数退避重试，直至 `max-retry` 后 `DEAD` |
| 40001 幂等冲突 | 不可恢复，直接 `DEAD`，`last_error` 带原文 |
| 40002 处理中 | 可重试 |
| `skipped=true` | 记 `SENT`，`last_error` 存跳过原因（便于运营核对） |
| MES 侧写 Outbox 失败 | **与确认同事务回滚**，用户重试确认即可 |

**关键约束**：放行失败（ERP 不可达、库存不足）绝不能阻塞 MES 的检验确认——库存是 ERP 的事，质量判定是 MES 的事，两边靠 Outbox 最终一致。

但「写 Outbox」这一步反过来必须与确认同事务：事件写失败就让确认回滚。区别在于——前者是**已知失败**（重试探避即可，确认照常），后者是**事件丢失**（确认成功但 ERP 永远不知道，静默不一致，只能靠人查库发现）。宁可让用户重试一次确认，也不要留一个查不出来的洞。无工单的检验（来料检等）不涉及整批库存放行，直接不写事件、不算失败。

## 8. 前端

**两侧都不新增页面**，这是这次刻意的取舍：能力已经有了，只是把人工那一步自动化。

- ERP「库存状态转移」列表已能看出自动单：方向标签、`remark` 里的检验单号、有审核时间但审核人为空。筛「已审核」就是当天的放行流水。
- 不加 `[MES]` 前缀：备注本身是人话（「MES 检验单 IQC… 判定 PASS 自动放行」），再叠标签要额外解释一遍，且以后接别的来源（来料检、客诉）时前缀会失控。
- MES 侧看 Outbox Ops 页现有列表即可（topic 筛选 + 重投），检验单详情不加「已放行」徽标——库存是 ERP 的事实，MES 去显示一个自己并不拥有的状态，一旦不一致就是两个真相。

## 9. 测试计划

**ERP：`QualityReleaseTest`（新增，7 用例）**

1. **FAIL 入库后复检放行**：入库带 `UNQUALIFIED`（10 件）→ 台账 0/10/0 → 调接口 `decision=PASS` → `skipped=false`、`QC→UNRESTRICTED`、台账 10/0/0、两条镜像流水（`QC_TO_UN`，一负一正）、转移单 `APPROVED`、`auditorId` 为空、`auditTime` 有值、`remark` 含检验单号。
2. **完工未检后判 FAIL**：入库带 `UNINSPECTED`（8 件）→ 台账 8/0/0 → `decision=FAIL` → `UNRESTRICTED→BLOCKED`、台账 0/0/8、流水 `UN_TO_BLOCK`。
3. **已在目标状态跳过**：入库带 `QUALIFIED`（6 件）→ `decision=PASS` → `skipped=true`、`quantity=0`、台账不变、**不产生转移单**。
4. **无入库流水跳过**：`externalNo` 给不存在的工单号 → `code=0 + skipped=true`、`reason` 含「未找到」、不产生转移单。
5. **幂等**：同 key 同内容重复调 → 第二次 `idempotent=true` 且转移单数量不增；同 key 改 `decision` → 40001；**skipped 也进缓存**（第一次 skipped、同 key 第二次仍 skipped + `idempotent=true`）。
6. **冻结后复检放行**：入库 `UNINSPECTED` → `FAIL`（UN→BLOCK）→ 新检验单 `PASS` → `BLOCKED→UNRESTRICTED`，台账回 10/0/0。
7. **非法入参与空余量**：`decision` 传 `MAYBE` → 10001；源状态余量被手工转空后再调 → `skipped=true`（不是 30001，避免 MES 无限重试已无意义的重试）。

**MES：`InspectionDecidedOutboxTest`（新增，4 用例，复用 `OutboxDispatchTest` 的 HttpServer 桩）**

1. 成品检 `confirm` 后生成一条 `INSPECTION_DECIDED` 事件，payload 的 `inspectionNo / workOrderDocNo / decision` 正确。
2. 过程检/无工单的检验单 `confirm` 后**不**生成事件。
3. 投递成功：桩收到 `POST /inventory/quality-release`，签名头齐全，body 中 `idempotencyKey = UD:{docNo}`。
4. 桩返回 40001 → 事件置 `DEAD` 且不再重试；返回 500 → `FAILED` 且 `retryCount=1`。

**回归**：`mvn -q clean package` 两仓全绿（ERP 81 → 87 左右，MES 173 → 177 左右）；跑完清理 `label=org.testcontainers=true` 容器。

## 10. 验收口径

1. **真机（curl）**：ERP 侧先用 MES 的写接口造两次入库（一次 `UNQUALIFIED`、一次 `QUALIFIED`），再用签名脚本调 `quality-release` 各一次，核对台账三列与流水；重复调用验幂等；改 decision 验 40001。
2. **MES 真机**：起 MES 18081 + ERP 18080，走一张工单的「完工 → 检验判定 → 确认」全链路，观察 Outbox 事件从 `NEW → SENT`，ERP 台账对应物料从质检库存变成可用。
3. **浏览器回归**：ERP「库存状态转移」页按「已审核」筛选能看到自动单、详情抽屉备注含检验单号；MES Outbox Ops 页能看到 `INSPECTION_DECIDED` 的 SENT 记录与 `last_error` 里的跳过原因。断言 `pageerror` / `console.error` / 接口 `code≠0` 均为 0。
4. **文档**：两仓 `AGENTS.md` 各加一条进度 + 踩坑（数量以台账为准、跳过不是错误、quality 不依赖 openapi）；`docs/progress-log.md` 追加 M15 段落。

## 11. 风险与取舍

- **整批放行 vs 抽样判定**：MES 判的是「这批合不合格」，不是「这 5 件合格」。接口按整批搬，符合中小离散制造的现实；真要按件分批，得先做批次拆分，本期明确不做。
- **自动审核绕过人工复核**：`auditor_id` 为空会让人不放心。折中：转移单备注写清 `MES 检验单 X 判定 PASS`，列表可筛方向；如果需要更强管控，后续可加「自动单需人工复核」配置项，本期不做。
- **UD 到达时可能已经出过货**：先完工后检的场景（第 3 章表格第 5 行），如果判定 FAIL 之前成品已经被发货，`UNRESTRICTED → BLOCKED` 冻结的只是**剩余量**，已发出的追不回来。这是「库存状态」而非「追溯冻结」的固有限制，跟 SAP 的做法一致；真要做「按批次追溯冻结」得先有出货批次记录，属于销售/批次专项，本期明确不做。
- **FAIL 直接冻结而不是退货**：冻结是企业内部隔离（可复检、可让步），退货要走采购/销售退货单。冻结是更保守、可逆的一步，符合 SAP 349 的思路。
