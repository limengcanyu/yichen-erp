# M141 销售履约分析：客户要求日达成 + 三维度（扩展 M29 承诺看板）

> 目标：把「系统只知道我方承诺的那 13% 行」变成「客户要求的 100% 行都有履约结论」，并让「哪个客户 / 哪个物料 / 哪个业务员老迟到」可回答。
>
> 本轮**不新建报表、不新建表、不加权限码**，全部落在 M29 已有的 `/api/v1/sales/promises/*` 与 `PromiseBoard.vue` 上（AGENTS 坑 62：既有口径不完整就地改对，不要新开一张表并存）。

## 1 现状证据

### 1.1 M29 只回答了「我方承诺」，而那部分几乎没有留痕

`SalesPromiseReportService.attainment`（`yichen-erp-sales`，492 行）：

```java
List<SalesOrderItem> promised = itemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
        .isNotNull(SalesOrderItem::getPromisedDate)
        .between(SalesOrderItem::getPromisedDate, start, end));
```

真机实测（`sales_order_item`，2027-01-01）：

```sql
SELECT count(*) AS 总行, count(promised_date) AS 有承诺日, count(delivery_date) AS 有要求日
  FROM sales_order_item WHERE deleted=FALSE;
-- 75 | 10 | 75
```

**客户要求日（`delivery_date`）100% 有值，承诺日（`promised_date`）只有 13%**。也就是说：达成率这个数字，系统只对 10 行有结论，另外 65 行（客户真金白银下的单）在系统里没有任何履约评价。这不是「口径差异」，是**指标覆盖面缺陷**。

而 `delivery_date` 字段注释写得很清楚：「行级交货期（客户要求到货日）」——客户下单时就要求了的日期，一直躺在表里没人用。

### 1.2 没有维度，问不出「谁老迟到」

`PromiseAttainmentView` 只有一组总量（`promisedLines / closedLines / onTimeLines / lateLines / attainmentRate / openOverdueLines …`）。业务上真正要回答的三个问题都答不了：

- 哪个客户我们老迟到？（可能是这个客户的交期天生紧、或他的单总被插队）
- 哪个物料最容易迟到？（缺料/产能瓶颈的具体落点）
- 哪个业务员的订单履约最差？（承诺件数 vs 达成率）

`/lines` 清单能一行一行看，但那是 20 条一页的流水，不是聚合结论。

### 1.3 已有资产（扩展而非新建的依据）

| 资产 | 位置 |
|---|---|
| 接口 | `GET /api/v1/sales/promises/attainment`、`/lines`（权限 `sales:order`） |
| 服务 | `SalesPromiseReportService`（492 行，已含「最后一批出库日」「未结案清单」「晚交分档」） |
| 页面 | `views/sales/PromiseBoard.vue`（329 行：6 个指标卡 + 晚交分档 + 清单 + 导出 CSV） |
| 测试 | `SalesPromiseAttainmentTest`（14 例） |

按坑 62 的判据（动手前先问「是不是已经有了」），**已有一张承诺达成率表，口径缺口是「只覆盖承诺日、没有维度」，任务就是把这张表补全**。再开一张「履约分析」= 两个页面两个达成率，用户先怀疑系统坏了。

## 2 对标

| 体系 | 口径 |
|---|---|
| APICS / SCOR（DS 3.x Delivery） | **Delivery performance 是两个指标**：against customer request date（客户要求日）与 against commit date（我方承诺日），二者不得混算 |
| SAP SD | 交期字段分 `Requested delivery date`（客户要求）与 `Confirmed delivery date`（我方确认），OTD 报表按需切换基准 |
| Oracle EBS OM | `Request Date` / `Promise Date` 两列并存，`Order Management` 的履约报表按 `Request Date` 出默认口径 |
| 用友 / 金蝶 | 「销售订单执行情况表」默认按订单交货日期（客户要求）判断逾期 |

**结论**：双基准是行业标准做法，不是本项目自创；M29 只做了 commit 一侧，M141 补上 request 一侧并做维度化，与这些系统的「按需切换基准」一致。本项目的字段已经是这个形状（`delivery_date` + `promised_date`），不需要迁移。

## 3 口径（D1 ~ D10）

### D1 两个基准，一个入口

`attainment` 与 `lines` 都增加 `basis` 参数：

| `basis` | 基准日 | 含义 | 真机覆盖 |
|---|---|---|---|
| `REQUEST` | `sales_order_item.delivery_date` | 客户要求到货日（**页面默认**） | 75/75 |
| `COMMIT` | `sales_order_item.promised_date` | 我方承诺交完日（**接口默认，保持既有契约**） | 10/75 |

**两个默认值刻意不同**：接口不带 `basis` 时按 `COMMIT`（既有调用方与 14 例既有测试的语义不变，避免为了一个新的前端默认值去动老契约）；页面首次加载显式传 `REQUEST`（用户最该看的是客户要求的达成情况）。页面顶部把当前基准写出来，切换时提示「换基准 = 换问题，两个达成率不是同一个数」。

### D2 判定沿用「最后一批出库日」，不改成「首批」

M29 用的是**最后一批**出库日（`deliveryDate` 取 max），注释写明「全部发出那天才算结案」。这与 M137 供应商绩效的「首批」判定**方向相反，但两边都对**：

- 销售侧承诺的语义是「**哪天能交完**」→ 分三批发、第三批拖了，就是对客户失约，看最后一批；
- 采购侧要求供应商的语义是「**哪天开始有货**」→ 首批发出来就说明他有货，看首批。

**本轮不动这条**：改判定会让历史达成率数字整体变化，而这是 M29 刻意定的。设计里写明差异，避免后人对齐时改错。

### D3 达成率分母与分子

```
分母 closedLines = 有该基准日 + 已交付(delivered_qty >= quantity) + 能查到已审核出库日 的行
分子 onTimeLines = 分母中「最后一批出库日 <= 基准日」的行
达成率 = onTimeLines / closedLines（分母 0 → null，不显示 0%）
```

与 M29 一致，唯一变化是「基准日」跟着 `basis` 走、以及分母多了一层「`delivery_date` 非空」筛选（REQUEST 基准下真机全有值，逻辑上仍要判）。

### D4 未填基准日单列，不伪装成按期

`COMMIT` 基准下真机 65 行没有 `promised_date`。这些行：

- **不进分母**（没有基准日就没有「准时」可言）
- 单列 `missingBasisLines` 计数 + `missingBasisRevenue`（按行金额）
- 页面给一条固定说明：「N 行没有承诺日，我方承诺在系统里没留痕（M28 由 MES 交期承诺回写，未回写的订单没有）——切到「客户要求日」看这 N 行的履约情况」

这条是本里程碑对用户最有信息量的提示：**它把「承诺日覆盖率只有 13%」这个数据质量问题摆到台面上**，而不是让它表现为「承诺行数很少，说明我们不承诺」。

### D5 维度：客户 / 物料 / 业务员

`dimension` 参数：`NONE`（默认，沿用既有总量）/ `CUSTOMER` / `MATERIAL` / `SALESMAN`。

每个维度行给：`行数 / 已结案 / 按期 / 逾期完成 / 达成率 / 平均延迟天数 / 逾期未交 / 逾期临期`。

> 实现时去掉了「维度行内的未填基准日」一列：未填基准日的行**根本不在该基准的行集里**，维度表里它永远是 0，放在表里只会误导。缺口放在总览层（D4）单列，维度表只回答「谁的数据差」。

维度 key 与名称：
- CUSTOMER：`base_customer.code` / `name`（`customer_id` 空 → `__NULL__`「未指定客户」）。`sales_order.customer_id` 是 `NOT NULL`，所以这个兜底分支正常不会出现，属防御
- MATERIAL：`base_material.code` / `name`
- SALESMAN：`sales_order.salesman_id` → `sys_user.real_name`，空 → `__NULL__`「未指派业务员」

### D6 业务员取订单头签单人，**不用** `fin_receivable`（与 M140 刻意相反）

M140 销售毛利规定业务员一律取 `fin_receivable.salesman_id`（M84 D4「报表唯一口径」），因为毛利发生在出库之后、那笔钱已经有了应收。**履约分析反过来**：

- 履约发生在**订单阶段**，`fin_receivable` 只在出库时生成（`SalesDeliveryService`，且 `revenueTotal > 0` 才生成）；
- 最该被看见的「一分未发」的逾期行**根本不会有应收**——用 `fin_receivable` 会把它们全变成「未分派」，正好把责任人藏起来。

所以这里取 `sales_order.salesman_id`（这单谁签的）。**同一仓两个报表用不同业务员口径是有意为之**，两处代码都写明原因（避免后人「统一」）。真机：`sales_order.salesman_id` 只在 3 张已审核订单上有值（46 张 NULL），所以「未指派」会占绝大多数——如实显示，不回填。

### D7 逾期清单的逾期天数按所选基准算

`lines` 增加 `basis`：逾期天数 = `today − 基准日`，只回未交完的行（`delivered_qty < quantity`）。`OVERDUE / DUE_SOON / OPEN` 的状态语义与 `dueSoonDays` 不变，只是「几天前/几天后」的起点从承诺日变成所选基准日。

### D8 关闭订单的未发完行不进逾期清单

`status=CLOSED` 且 `delivered_qty < quantity` → 订单已终止（客户取消或双方结案），追它没有意义。**不进逾期清单**，在 `attainment` 里单列 `closedUnfinishedLines` 计数提示「N 行随订单关闭而终止」。

真机有 1 行属于这种情况（CLOSED 2 行里 1 行未发完），不加这条守卫，逾期清单永远清不掉一行。

### D9 合计跟筛选（坑 64 / 258）

维度表的合计与 `missingBasis*` 都按 keyword 过滤后的行算——本表不与任何外部账对账，合计只回答「现在看到的这批」。`scannedLines` 保留全量行数。

### D10 不做的事

- **不改「最后一批」判定**（D2）
- **不加评分**：供应商侧评分有下游动作（准入/淘汰），客户侧算个总分没有任何人会拿它做什么
- **不做退货率**：退货率回答的是质量问题，不是履约问题，单独一期（M137 的退货率是供应商质量问题，语义对称但不是同一件事）
- **不做交期承诺能力分析**（`promised_date − delivery_date` 的偏差）：那是「我们敢不敢承诺」的问题，需要 MES 产能数据，不在本期
- **不新增权限码、不新增菜单**：复用 `sales:order` 与既有「承诺看板」入口（省掉坑 48/49/56 的三处同改）

## 4 影响面

### 4.1 无迁移

`delivery_date`、`promised_date`、`delivered_qty` 都是既有列。不建表、不加列。

### 4.2 后端（`yichen-erp-sales`）

| 文件 | 改动 |
|---|---|
| `service/SalesPromiseReportService.java` | `attainment(from,to,basis,dimension,keyword)` 重载（旧签名委托新签名，默认 COMMIT/NONE）；`lines(...,basis)` 增加基准；新增维度聚合与 `missingBasis*` |
| `dto/PromiseAttainmentView.java` | 加 `basis` / `dimension` / `missingBasisLines` / `missingBasisRevenue` / `closedUnfinishedLines` / `rows`（维度行） |
| `dto/PromiseBasisRow.java`（新建） | 维度行形状 |
| `controller/SalesPromiseReportController.java` | 两个端点加 `basis` / `dimension` / `keyword` 参数，白名单校验 |

### 4.3 前端（`yichen-erp-ui`）

| 文件 | 改动 |
|---|---|
| `views/sales/PromiseBoard.vue` | 顶部加「基准」切换（客户要求日 / 我方承诺日，默认客户要求日）+「维度」下拉（总览 / 客户 / 物料 / 业务员）；新增维度表；`missingBasisLines` 与 `closedUnfinishedLines` 两条说明；基准切换时提示「换基准 = 换问题」 |
| `api/sales.ts` | `promises.attainment` / `lines` 参数扩展 |

不动路由、不动侧栏菜单（页面已存在）。

## 5 判据（测试 + 真机）

1. REQUEST 基准：要求日 1-10、最后一批 1-08 → 准时
2. REQUEST 基准：要求日 1-10、最后一批 1-12 → 晚 2 天
3. 同一行两个基准结论不同（要求日 1-10 准时、承诺日 1-06 晚 2 天）→ 两个基准真的分开算
4. 无 `promised_date` 的行：REQUEST 基准进分母正常参与；COMMIT 基准计入 `missingBasisLines`，不进分母
5. 交期未到且未发完 → 不进达成率分母（未结案）、不进逾期清单
6. 交期已过且未发完 → 进逾期清单，逾期天数 = `today − 基准日`
7. `CLOSED` 且未发完 → 不进逾期清单，计入 `closedUnfinishedLines`
8. 草稿 / 已提交订单行 → 全部不计（任何计数都不变）
9. 退货不回减 `delivered_qty`（坑 51）：发 10 退 3 → 仍算已结案，准时结论不变
10. 维度表各行 `closedLines / onTimeLines` 之和 = 总量；`missingBasisLines` 之和 = 总量
11. keyword 过滤后合计跟着收窄（D9）
12. 非法 `basis` / `dimension` → `10001`，不进 SQL

## 6 反向验证计划

| 改动 | 期望变红 |
|---|---|
| 忽略 `basis`，两种情况都用 `promised_date` | 判据 1、3、4 |
| 维度聚合漏掉 `__NULL__` 组 | 判据 10 |
| 逾期清单不过滤「未到交期」 | 判据 5 |
| 逾期清单不排除 `CLOSED` | 判据 7 |
| 分母把 `missingBasisLines` 也算进去 | 判据 4 |
| keyword 过滤只作用在表体、合计仍全量 | 判据 11 |

## 7 实测记录

### 7.1 测试：`SalesFulfillmentTest` 16 例全绿，既有 14 例不动

`yichen-erp-admin/src/test/java/com/yichen/SalesFulfillmentTest.java`，16 例，覆盖判据 1~12：

| 用例 | 锁住的判据 |
|---|---|
| `requestBasisOnTime` | 1（要求日 -5、实发 -7 → 按期；承诺日刻意放到区间外） |
| `requestBasisLate` | 2（要求日 -12、实发 -10 → 晚 2 天） |
| `sameLineTwoBasesDisagree` | 3（同一行：对客户按期、对我方承诺晚 1 天） |
| `defaultBasisIsCommit` | 接口向后兼容：不传 basis 按 COMMIT |
| `missingCommitDateCountedSeparately` | 4（草稿行不算缺口，真机 28 而非 52） |
| `notDueYetNotInDenominator` | 5（未到期不进分母、不进清单） |
| `overdueListUsesSelectedBasis` | 6（要求日已过 4 天进清单；承诺日未到不进） |
| `closedOrderUnfinishedNotInList` | 7（CLOSED 未发完单列，不进清单） |
| `draftAndSubmittedIgnored` | 8（草稿/已提交完全不计） |
| `returnedQtyDoesNotReduceDelivered` | 9（退货不回减 delivered_qty，坑 51） |
| `customerDimensionSumsToTotal` | 10（维度之和 = 总览） |
| `materialDimensionAndNone` | 10 + 维度为 NONE 时 rows 为空 |
| `salesmanDimensionShowsUnassigned` | 10 + 未指派签单人显示「未指派业务员」 |
| `keywordNarrowsTotals` | 11（关键字收窄合计） |
| `invalidParamsRejected` | 12（非法 basis/dimension → 10001） |
| `controllerPassesBasisAndDimension` | 接口层透传 |

回归：`SalesPromiseAttainmentTest` 14 例 + `SalesPromiseWriteTest` 13 例全绿（接口默认 COMMIT 的作用）。

### 7.2 反向验证 3 条

| 故意改坏 | 结果 |
|---|---|
| `basisColumn` + `basisDate` 都恒取 `promised_date`（忽略基准） | **4 失败 + 1 错误**：`requestBasisOnTime` / `requestBasisLate` / `sameLineTwoBasesDisagree` / `overdueListUsesSelectedBasis` / `missingCommitDateCountedSeparately` |
| `filterRows` 不生效（关键字只当摆设） | **`keywordNarrowsTotals` 红**：`expected: <1> but was: <2>` |
| 页面 `basis` 初值改成 `COMMIT` | **e2e 11 通过 / 5 失败**（默认基准 + 4 个指标卡） |

第一次做反向验证时只改了「取行用的列」，判定日仍按正确基准取 → 只有 2 例红（`missingCommitDateCountedSeparately`、`overdueListUsesSelectedBasis`）。这说明**「选行」和「判定」是两条会分叉的路径**，正是 7.5 那个缺陷的来源。

### 7.3 真机两基准对照（2026-12-01 ~ 2027-01-01）

| 指标 | 客户要求日 REQUEST | 我方承诺日 COMMIT |
|---|---|---|
| 履约/承诺行数 | **38** | **8** |
| 已结案 | 27 | 2 |
| 按期 | 26 | 1 |
| 晚交 | 1（平均 3 天） | 1 |
| 达成率 | **96.30%** | **50.00%** |
| 逾期未交 | 11 | 6 |
| 未填基准日 | 0 | **28 行 / 2,000.38 万** |
| 随关闭终止 | 1 | 0 |

**这张表就是本里程碑的价值**：按我方承诺日算，达成率只有 50%，看上去很差；但它只覆盖 8 行——另外 28 行（金额 2000 万）根本没承诺日。切到客户要求日，达成率 96.3%、覆盖 38 行，才是「客户实际感受到的履约水平」。两个数字都不是错的，回答的是两个问题（D1）。

SQL 交叉核对（`sales_order_item` + `sales_delivery` 直接聚合）与 API **逐项一致**：38 / 27 / 26 / 1 / 11。

### 7.4 真机缺陷一：未填基准日统计把草稿单也算了（52 → 28）

首版 `missingBasisLines` 只加了三条件（`delivery_date` 非空 + 落在区间 + `promised_date` 为空），**没有限定订单为 APPROVED**。真机跑出 **52 行**，而 SQL 按 APPROVED 口径只有 **28 行**，多出来的 24 行全是还没提交的草稿单——它们本来就不该有任何履约结论。

修法：查出的行再走一次 `approvedOrders(...)` 过滤，与达成率分母同口径。同时把金额从 20,012,475.001 修正为 20,003,838.0。

测试 `missingCommitDateCountedSeparately` 加了「同条件草稿行」并断言缺口仍为 1、金额仍为 100，把这个口径锁死。

### 7.5 真机缺陷二：基准日在「选行」和「判定」两处各取一次

首版 `basisDate(item, basis)` 在 `attainment` 主循环与 `aggregate` 里各调一次，而 `basisColumn(basis)` 又在选行时用一次。反向验证时把 `basisDate` 改成恒取 `promised_date`，直接触发 **`NullPointerException: temporal`**——未填承诺日的行被选进结果（选行用的是要求日列），判定时却拿到 null 去算 `ChronoUnit.between`。

修法：`PromiseRow` 增加 `basisDate` 字段，**在 `toRows` 里算一次、随行携带**；主循环与聚合都用 `row.basisDate()`，并对 null 做显式 `continue`（计入 `noDeliveryDateLines`，不静默当按期）。

### 7.6 e2e：`e2e/m141-sales-fulfillment.mjs` 16 通过 / 0 失败

不造数，以「同一时刻接口返回」为基准。首跑 8/7，三处失败逐一修：

1. **页面区间没对齐**：脚本写死 `2026-12-01~2027-01-01` 打接口，而页面默认区间是「今天−23 ~ 今天+7」= `2026-12-09~2027-01-08` → 页面 33 行 vs 接口 38 行。改为**先从页面两个日期 input 读出实际区间**，再用它打接口。
2. **维度断言在承诺日基准下做**：上一步刚切到承诺日，维度表跟着基准走 → 页面 3 行 vs REQUEST 接口 5 行。改为先切回「客户要求日」再选维度。
3. 反证：把页面 `basis` 初值改成 `COMMIT` → 11 通过 / 5 失败；恢复后回到 16/0。

覆盖：页面可打开 → 默认基准是客户要求日 → 口径提示含「换基准 = 换问题」→ 4 个指标卡与接口一致 → 逾期清单非空 → 切承诺日后行数 9 且出现「有 25 行没有我方承诺日（金额合计 26,282.00）」→ 维度下拉可选 → 维度 5 行且之和 33 = 总览 33 → 无 pageerror / 无 code≠0。

### 7.7 前端

`PromiseBoard.vue`：顶部加基准切换（默认客户要求日）+ 维度下拉（总览/客户/物料/业务员）+ 一行口径提示；维度表 8 列（维度 / 行数 / 已结案 / 按期 / 逾期完成 / 达成率 / 平均延迟 / 逾期未交，定宽合计 630 + 弹性 200，未超表体 1125，坑 43/59）；新增两条提示条（未填承诺日、随关闭终止）；清单「承诺逾期未发/承诺临期」改为「逾期未交/临期」，剩余天数跟基准走；导出文件名带基准。

`vue-tsc --noEmit` 0 错。

## 8 与 M29 的关系（给用户的口径交代）

- 同一张表、同一个入口、同一个权限码 `sales:order`，**没有第二张报表**。
- M29 的口径（承诺日达成 + 逾期/临期预警）**原样保留**：接口不带 `basis` 时仍按 COMMIT，既有 14 例测试与订单页「承诺状态」筛选都不受影响。
- 新增的 REQUEST 基准回答的是「客户要求日」，页面上把它设为默认，因为这是客户实际感受到的口径。
- 判定用的「最后一批出库日」**没改**（D2），与 M137 供应商侧的「首批」仍是刻意相反的两套判定。
