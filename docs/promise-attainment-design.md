# 销售承诺达成率与承诺日预警（M29）设计

> 状态：**已交付（2026-12-20）**
> 前置：M28 销售承诺日回写（`sales_order_item.promised_date`，V39）
> 对标：SAP SD 的「确认交期 vs 实际发货日期」（`VBEP` 确认计划行 / `LIKP-WADAT` 实际发货日）、Odoo `sale.order.line.commitment_date` 与实际出库日期对比；用友/金蝶的「发货及时率」报表。**只对齐「承诺行是否按期发出」这一条，不做客户满意度、不做供应商评分那类复合指标。**

## 1. 为什么做

M28 解决了「承诺下去」，但没人回答「守住了没有」：

- 计划员在 MES 里算出 12-29 承诺给客户，之后**发货晚了三天，系统里没有任何地方显示这件事**；
- 现有的到货预警是**采购侧**的 `purchase/orders/delivery-alerts`（按供应商到货日），销售侧一条都没有；
- 销售订单页只有 `promiseLateCount`（承诺晚于客户要求日的行数），这是「承诺当时的让步」，不是「承诺后的履约」。

所以 M29 补两个视角：**事后看达成率（有没有守住）** + **事中看预警（快到期了还没发）**。

## 2. 口径（先定清楚，代码照着写）

| # | 口径 | 定义 | 为什么 |
|---|------|------|--------|
| 1 | 统计单位 | **订单行**（`sales_order_item`），不是订单、不是数量 | 一张单可能 5 行只晚 1 行；按单算会把 4 行按期算成逾期。数量加权（金额权重）留到有明确要求再做 |
| 2 | 承诺行 | `promised_date IS NOT NULL` 的行 | 没承诺过就没有「守约」可言，不进分母。这正是 M28「算不出不写 null」的直接用途 |
| 3 | 已交付 | `delivered_qty >= quantity` | 真值在订单行（M12-J 已确认），不按出库行 `sum` 重算——两者口径一旦分叉，页面与台账会对不上 |
| 4 | 实际交付日 | `max(sales_delivery.delivery_date)`，只算 `status = APPROVED` 且未删的出库单，按 `sales_delivery_item.order_item_id` 归到订单行 | **用 `delivery_date` 不用 `audit_time`**：业务事实是「哪天发的货」，审核时间可能是隔天补录；同一行多次分批出库取最后一批 |
| 5 | 按期 | `实际交付日 <= promised_date` | 承诺日当天发出算按期（客户按天感知，不是按小时） |
| 6 | 逾期完成 | `实际交付日 > promised_date` | 计入达成率分母，算未按期，并统计延迟天数 |
| 7 | 承诺逾期（未完成） | `delivered_qty < quantity AND promised_date < today` | 还没发、承诺日已过。**这是预警，不是达成率**——它还没结案，算进达成率会把「未来可能补上」的行提前判死 |
| 8 | 承诺临期（未完成） | `delivered_qty < quantity AND promised_date BETWEEN today AND today + N`（N 默认 3，可传 1–30） | 与采购侧 `DUE_SOON` 同一阈值习惯 |
| 9 | 达成率区间 | 按 **`promised_date`** 落在 `[from, to]`，不是按出库日 | 「12-30 承诺、1-5 才发」属于 12 月的履约表现；按出库日统计会把它算进 1 月，12 月的达成率凭空变好 |
| 10 | 达成率 | `按期行数 / (按期行数 + 逾期完成行数)` | 分母**只含已结案的承诺行**；未完成的行在「未结案」里单列，不混进分母 |
| 11 | 数据异常的已交付行 | `delivered_qty >= quantity` 但查不到任何 APPROVED 出库单（历史数据/直改库残留） | 单列 `noDeliveryDateLines` 并从分母剔除，页面给一条黄色提示。**不能当按期算**（会让达成率虚高），也不能当 0 分母（会除零） |
| 12 | 订单状态范围 | **只算 `status = 'APPROVED'` 的订单**（`DRAFT` 未生效、`SUBMITTED` 未审核、`REJECTED` 被驳回、`CLOSED` 已人工关闭） | 销售订单只有 `DRAFT/SUBMITTED/APPROVED/REJECTED/CLOSED` 五态（发货进度在行 `delivered_qty` 上，没有 `DELIVERED` 状态）。`CLOSED` 是主动放弃履行，塞进达成率会把「主动放弃」算成「违约」；`DRAFT/SUBMITTED` 的承诺日还没对外生效 |
| 13 | 是否落库 | **不落库、不建表**，每次实时算 | 与采购 `delivery-alerts` 一致；承诺达成率是报表口径，落快照就要处理「出库单改了怎么办」 |
| 14 | 多租户 | 全部走 MyBatis-Plus 拦截器，不手写 `tenant_id` | 项目铁律 |

**一句话记住两个口径的分界**：达成率看**已结案**（发了没按期），预警看**未结案**（该发还没发）。同一行只能落在其中一边。

## 3. 数据来源（不新增表）

| 数据 | 来源 | 备注 |
|------|------|------|
| 承诺日、要求日、数量、已交量、订单号、客户 | `sales_order` + `sales_order_item` | 已有 |
| 实际交付日 | `sales_delivery`（`delivery_date`）+ `sales_delivery_item.order_item_id` | 一次 `IN` 聚合，不做 N+1 |
| 物料编码/名称 | `base_material` | 批量 `selectBatchIds` 回填 |

**索引**：`idx_so_item_promised`（V39 已建）覆盖 `promised_date` 区间；`sales_delivery_item` 目前只有 `idx_sales_delivery_item_head (delivery_id)`，**V40 补 `idx_sales_delivery_item_order (tenant_id, order_item_id)`**——达成率与预警的核心取数就是「按订单行批量取出库日」，没有这个索引会退化成顺序扫描。

## 4. 接口契约

### 4.1 达成率汇总

`GET /api/v1/sales/promises/attainment?from=2026-12-01&to=2026-12-31`

权限：`hasAuthority('sales:order')`（与销售订单页一致）。

```json
{
  "code": 0,
  "data": {
    "from": "2026-12-01",
    "to": "2026-12-31",
    "dueSoonDays": 3,
    "promisedLines": 42,
    "closedLines": 30,
    "onTimeLines": 24,
    "lateLines": 6,
    "attainmentRate": 0.8,
    "avgLateDays": 2.5,
    "maxLateDays": 6,
    "openLines": 12,
    "openOverdueLines": 4,
    "openDueSoonLines": 3,
    "noDeliveryDateLines": 0,
    "byLateBucket": [
      { "bucket": "1-3", "lines": 4 },
      { "bucket": "4-7", "lines": 2 },
      { "bucket": "8+", "lines": 0 }
    ]
  }
}
```

- `attainmentRate`：`closedLines = 0` 时返回 `null`，**不能返回 0**（0 会被读成「一单都没守住」）。前端显示「—」。
- `avgLateDays`：只对 `lateLines` 求平均，保留 1 位小数；无逾期为 `null`。
- `byLateBucket`：延迟分档（1–3 / 4–7 / 8+ 天），固定三档，不做可配置。

### 4.2 承诺行清单（预警 + 明细共用）

`GET /api/v1/sales/promises/lines?status=OVERDUE|DUE_SOON|OPEN|ALL&dueSoonDays=3&pageNum=1&pageSize=20&keyword=`

| status | 语义 |
|--------|------|
| `OVERDUE` | 未完成且承诺日 < 今天 |
| `DUE_SOON` | 未完成且承诺日在 `[今天, 今天+N]` |
| `OPEN` | 未完成且承诺日 > 今天+N（还早，只做清单） |
| `ALL` | 以上全部（默认 `OVERDUE`） |

返回行：`orderNo / orderDate / customerName / materialCode / materialName / quantity / deliveredQty / unit / deliveryDate / promisedDate / status / overdueDays / lastDeliveryDate`。

### 4.3 销售订单列表的承诺状态筛选

`GET /api/v1/sales/orders?promiseStatus=OVERDUE|DUE_SOON`

在既有 `page` 上加参数（不改既有签名语义，重载一个带 `promiseStatus` 的方法，旧调用走空值）。**查不到时返回空页，不能退化成不筛**（项目既有约定）。

## 5. 实现落点

| 文件 | 动作 |
|------|------|
| `yichen-erp-sales/.../dto/PromiseAttainmentView.java` | 新增（汇总 DTO） |
| `yichen-erp-sales/.../dto/PromiseLineView.java` | 新增（行 DTO） |
| `yichen-erp-sales/.../service/SalesPromiseReportService.java` | 新增：`attainment(from,to)` / `lines(status,dueSoonDays,page)` |
| `yichen-erp-sales/.../controller/SalesPromiseReportController.java` | 新增：两个 GET |
| `yichen-erp-sales/.../service/SalesOrderService.java` | `page` 重载 `promiseStatus`，`fillPromises` 抽出「最后出库日」批量回填 |
| `yichen-erp-sales/.../mapper/SalesDeliveryItemMapper.java` | 若缺 `selectLastDeliveryDates(orderItemIds)` 则加（`@Select` 聚合） |
| `yichen-erp-ui/src/api/sales.ts` | `promiseAttainment` / `promiseLines` |
| `yichen-erp-ui/src/views/sales/PromiseBoard.vue` | 新增页：区间选择 + 6 张卡 + 逾期/临期表 + CSV |
| `yichen-erp-ui/src/views/sales/SalesOrder.vue` | 列表加「承诺状态」筛选与「晚 N 天」标记 |
| 路由/菜单 | `/sales/promises`「承诺履约」（`sales:order`） |

**不改**：`promised_date` 写入链路（M28 已定）、MES 侧任何代码、采购 `delivery-alerts`。

## 6. 页面

**承诺履约页 `/sales/promises`**

- 顶部：日期区间（默认「近 30 天承诺」= 今天−23 ~ 今天+7）、`dueSoonDays`（默认 3）、刷新、导出 CSV；
- 卡片：承诺行数、已结案、**达成率**（大数字）、逾期完成行 / 平均延迟、未结案、承诺逾期；
- 表一「承诺逾期未发」：订单号、客户、物料、数量、已交、承诺日、逾期天数、要求日（点订单号跳销售订单详情）；
- 表二「承诺临期」：同上，列「剩余天数」；
- 空态文案区分「区间内没有承诺行」与「没有逾期」——两者含义完全相反。

**销售订单列表**：加「承诺状态」下拉（全部 / 承诺逾期 / 承诺临期），列表行已有「承诺日」列，逾期行加 `晚 N 天` 红标。

## 7. 测试清单（`SalesPromiseAttainmentTest`，约 12 例）

1. 按期：承诺 12-20、12-20 出库 → 计入 `onTimeLines`；
2. 逾期完成：承诺 12-20、12-23 出库 → 计入 `lateLines`，`avgLateDays=3`；
3. 分批出库取最后一批：12-19 + 12-22 两次 → 实际交付日 12-22；
4. 草稿出库单不算：只有 DRAFT 出库单 → 视为未交付，进 `noDeliveryDateLines`；
5. 未承诺行不进分母；
6. 未完成且承诺日已过 → `openOverdueLines`，**不进达成率分母**；
7. 未完成且承诺日在 N 天内 → `openDueSoonLines`；
8. 承诺日当天出库算按期（边界 `<=`）；
9. 区间按承诺日：承诺 12-31、1-2 出库，查 12 月 → 计入 12 月且逾期；
10. `closedLines=0` 时 `attainmentRate=null`（不是 0）；
11. 数据异常（已交付但无出库单）→ `noDeliveryDateLines=1`、`closedLines` 不含它；
12. 列表 `promiseStatus=OVERDUE` 只回逾期行；`sales_order` 草稿行、`CLOSED` 行都不出现；
13. 权限：无 `sales:order` 401/403。
14. V40 索引存在（`pg_indexes` 断言），避免漏迁移后真机变慢。

## 8. 不做（明确边界）

- 不做数量/金额加权达成率、客户维度、物料维度、业务员维度切片；
- 不做趋势图、周/月报表、目标值（如「达成率 ≥ 95%」）与红黄绿灯规则；
- 不落快照、不做定时跑批、不发通知；
- 不做承诺历史（多值）——M28 已定单值，改承诺只覆盖；
- 不改 MES、不做跨系统回写、不给 MES 开放接口；
- 不做「承诺逾期自动改承诺日」这种自我安慰逻辑。

## 9. 与既有功能的关系

| 既有 | 关系 |
|------|------|
| M28 `promised_date` | 本段的唯一输入；写入链路不动 |
| `promiseLateCount`（M28） | 语义是「承诺晚于客户要求日」，与本段「承诺后是否守住」是两件事，**不合并、不改名** |
| 采购 `delivery-alerts` | 供应商侧，与本段无关；阈值习惯（`dueSoonDays=3`）保持一致 |
| 销售出库单 | 只读 `delivery_date`，不改成审核时间 |
| 经营报表 | 达成率属于履约质量，不塞进利润报表 |

## 10. 自审

**Q1 为什么达成率不收「未完成」的行？**
未完成行还没结案，明天可能补发。放进分母等于每天都在「判死」一批还有机会的行，达成率会随日期自然下滑，读不出真实履约水平。未完成单独给「未结案 / 已逾期」两个数，谁该被追是预警的事。

**Q2 为什么用 `delivered_qty` 判已交付，而不是 `sum(出库行)`？**
`delivered_qty` 是订单行的结算字段，出库审核时累加，也是「能不能再出库」的校验依据（超卖校验用它）。两套口径并存时，页面显示「已交 100/100」但出库行只有 90，对账无人能判对错。**唯一例外**是查不到出库单的情况，按 `noDeliveryDateLines` 暴露而不是偷偷改用出库行数量。

**Q3 实际交付日为什么不用 `audit_time`？**
`audit_time` 是录入动作的时间：仓库 12-31 发货、1-2 补录审核，用审核时间会把这单判成 1 月逾期，责任人换成了录单的文员。SAP 用 `WADAT`（实际发货日）、Odoo 用 `date_done`，都是业务日期。`sales_delivery.delivery_date` 已在 V7 存在，不需要加字段。

**Q4 区间为什么按承诺日而不是交付日？**
按交付日统计，只要把承诺往后拖一拖，逾期就会「跑到下个月」，本月达成率立刻好看。按承诺日统计，承诺归属哪个月就由哪个月负责，是这套指标唯一说得通的口径。这也是 SAP 确认交期报表按确认日期归集的原因。

**Q5 达成率为 0 与 null 怎么区分？**
`closedLines > 0 且 onTimeLines = 0` → `0.0`（真的一单没守住）；`closedLines = 0` → `null`（区间内没有结案的承诺行，指标不成立）。返回 0 会让看板显示「达成率 0%」，比「—」危险得多——同一坑 M24-B 的 `netQty=null` 已经踩过。

**Q6 承诺日当天发货为什么算按期？**
客户按天感知交付，「12-20 承诺、12-20 17:30 发出」在客户侧就是按期。若改成按小时，就需要引入「承诺时刻」字段，而 MES 的 ATP 只算到天（`promised_date DATE`），双方口径会立刻分叉。

**Q7 为什么预警不做通知（站内信/邮件）？**
先在页面上看得见，是「有没有这个视角」的问题；通知是「怎么触达」的问题，需要收件人配置、去重、免打扰策略。这一层等页面真被用起来再做，否则只是给没人看的指标加噪音。

**Q8 为什么预警不按客户要求日再算一套？**
要求日已经有 `promiseLateCount` 这个「承诺时让步」的展示，且要求日是客户给的、不是我方承诺的——拿它做「逾期」会把「客户要求 12-20、我们承诺 12-25、12-25 发出」判成逾期，而这是守约。**唯一该追的逾期是「没做到自己答应的事」**。

**Q9 分批出库、部分行出库怎么算？**
按行：`delivered_qty >= quantity` 才算结案，实际交付日取该行**最后一批** APPROVED 出库单的 `delivery_date`。部分出库（已交 60/100，承诺日已过）落在「未结案逾期」——它既没完成，也不该被当作已完成逾期，预警里显示「已交 60/100」。

**Q10 线上已有 `promised_date` 但订单是草稿/已作废，会不会算进去？**
不会：订单状态过滤在 SQL 层（`sales_order.status IN (...)` 且 `deleted = false`），与 `page` 的可见范围一致。测试用例 12 覆盖。

**Q11 数据量会不会撑不住实时算？**
承诺行是订单行的一个子集（只有做过 ATP 承诺的），区间默认 30 天；`idx_so_item_promised` 上做区间扫描 + 一次 `IN` 聚合出库日，量级在几千行以内。真到十万级再考虑落快照，现在加表只会多一个同步点。

**Q12 与 M27/M28 的口径冲突吗？**
不冲突也不复用：ATP 回答「哪天能交」（未来），M28 回答「答应了哪天」（现在），M29 回答「答应的做到了吗」（过去）。三者共用同一个 `promised_date` 字段，但**任何一段都不允许反过来改另外两段的输入**——尤其不能因为「承诺逾期了」就自动重算承诺日。

## 11. 交付节奏

1. 本设计文档 + 自审 → 用户确认；
2. 后端：两个 DTO + 报表服务 + 两个接口 + `page` 的 `promiseStatus` 重载；
3. 测试：`SalesPromiseAttainmentTest` 约 12 例 + 既有销售测试回归；
4. 前端：承诺履约页 + 销售订单页筛选；
5. 真机造数（按期/逾期/未发逾期/临期各一条）+ 浏览器回归 + 文档同步 + 推送。

## 12. 验收记录

**验收时间**：2026-12-20

### 12.1 测试

`SalesPromiseAttainmentTest` **14 例全绿**（真实 PostgreSQL 18 + Testcontainers + Flyway，含 V40 迁移）：

| 用例 | 覆盖口径 |
|------|----------|
| 按期（含承诺日当天） | #5 边界 `<=` |
| 逾期完成 + 平均/最大延迟 + 分档 | #6、#10 |
| 分批出库取最后一批 | #4 |
| 只有草稿出库单 → 单列数据异常、不进分母 | #11 |
| 未承诺行不进统计 | #2 |
| 未完成且承诺日已过 → 未结案逾期 | #7 |
| 未完成且 N 天内到期 → 临期 | #8 |
| 区间按承诺日归集 | #9 |
| 无结案行时 `attainmentRate=null` | #10 |
| `OVERDUE` 清单只回 APPROVED 订单的未交完行 | #12（含 DRAFT / CLOSED 排除） |
| 订单列表 `promiseStatus` 筛选 + 查不到返回空页 | §4.3 |
| 订单列表回填承诺逾期行数与最大天数 | §5 |
| 接口需 `sales:order` 权限 | #13 |
| V40 索引存在 | #14 |

既有销售测试回归 **23 例全绿**（`CoreBusinessFlowTest` 6 / `SalesPromiseWriteTest` 13 / `SalesOrderDeliveryDateTest` 3 / `SalesTraceabilityTest` 1）。

### 12.2 真机验收（`/tmp/m29-accept.py`，19/19）

造数：把 `SO20261219-001`（MAT-001 5 件）的承诺日改成 12-15，今天 12-20 走真实出库 → 逾期 5 天；`SO20261217-002`（MAT-001 10 件，承诺 12-29）今天出库 → 按期；`SO20261220-002`（MAT-LT-005 30 件）承诺改成 12-18 不出库 → 承诺逾期；`SO20261220-001`（MAT-LT-000 20 件）承诺改成 12-22 → 临期。

| 断言 | 结果 |
|------|------|
| 已结案 2 行 / 按期 1 / 逾期 1 | ✅ |
| `attainmentRate=0.5`、`avgLateDays=5.0`、`maxLateDays=5` | ✅ |
| 逾期分档落在 4-7 天档 | ✅ |
| 未结案 1 行逾期 + 1 行临期（另有今天到期的 1 行也进临期） | ✅ |
| 逾期清单只出现 MAT-LT-005（2 天，已交 0/30） | ✅ |
| 已交完的逾期行不进清单 | ✅ |
| 临期清单含 MAT-LT-000、不含逾期行 | ✅ |
| 订单列表筛 `OVERDUE` 得 `SO20261220-002`，`DUE_SOON` 得 `SO20261220-001` | ✅ |
| 订单头回填 `promiseOverdueCount/promiseOverdueDays` | ✅ |
| 关键字查不到时返回空页（不是全量） | ✅ |

真机观察：出库审核走完整链路（扣库存、写凭证、生成应收）后，达成率立即反映，无需任何同步动作——报表是实时算的。

### 12.3 浏览器回归（`/tmp/pw/browser-m29.cjs`，17/17）

`/sales/promises`：菜单「承诺履约」可见、6 张指标卡齐全、达成率按区间变化（默认近 30 天显示 0.0%，改到 12 月整月显示 50.0%）、逾期分布三档、逾期/临期页签切换（临期列名「剩余天数」）、点订单号跳销售订单并带 keyword；`/sales/orders`：承诺状态筛选生效、承诺日旁「逾期2天」红标；全程 0 控制台错误、0 错误提示条。

截图：`docs/images/m29-promise-attainment.png`、`docs/images/m29-promise-orders.png`。

### 12.4 实现期修正

1. **不做 join**：初版想让 `sales_delivery_item` 直接 join `sales_delivery` 取日期，但 MyBatis-Plus 的租户拦截器会给 join 的每张表拼 `tenant_id`，两张表都有该列 → 列名歧义。改成「单表条件取行 → 按 id 批量取关联表 → 内存归集」，并抽 `CHUNK=500` 分片。
2. **`in` 分片**：订单 id / 订单行 id 集合可能上千，一次性拼 `IN (...)` 会让 SQL 变长且计划劣化。
3. **订单状态在内存过滤**：`CLOSED` 是主动放弃履行，若在 SQL 层用 `status <> 'DRAFT'` 会把它算成违约。
4. **前端默认区间会漏掉远期承诺**：默认「今天−23 ~ 今天+7」时，12-29 的承诺行不在区间，达成率只算 1 行（0.0%）——这是正确行为，回归脚本特意加了「改到整月后变 50.0%」的断言，避免把正确结果误判成 bug。
5. **承诺日列宽 150 → 185**：红色日期 + 「逾期N天」标签在 150px 下换行，加宽后单行显示。
