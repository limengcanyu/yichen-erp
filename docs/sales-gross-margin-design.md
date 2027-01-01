# 销售毛利分析设计

> 里程碑 **M140**，无迁移（不新增表、不新增列、不新增权限码），报表端点 `/reports/sales-gross-margin`，页面 `/report/sales-gross-margin`。

## 1 现状缺口（读代码确认，不是推测）

### 1.1 系统里没有「销售毛利」这个数

全仓 `grep -rni "grossprofit|gross_profit|毛利"` 命中 28 处，逐条看只有三类：

| 命中位置 | 说明 |
|---|---|
| `ProfitStatementService` / `ProfitStatementMetrics` / `ReportExportAssembler` | **利润表**的「毛利」行：`6001 主营收入 − 6401 主营成本`，公司整体、按月 |
| `ProfitStatementTest` / `ReportExportTest` | 上面那张表的测试 |
| 各关账检查的注释 | 「毛利偏离」只是顺带提一句理由 |

`report` 模块现有 9 个页面（`router/index.ts:74-82`：经营分析、存货成本、工单成本、委外台账、序列号追溯、库龄分析、按仓库存趋势、生产成本月结、供应商绩效），**没有一个回答「这单 / 这个客户 / 这个物料 / 这个业务员赚了多少钱」**。

采购侧有对称能力：`AnalysisController:119 GET /reports/purchase-price`（采购价格趋势）。销售侧没有对应物。

### 1.2 成本数据早就落库了，但没人读

- `V53__sales_return.sql:64`：`sales_delivery_item.cost_amount DECIMAL(18,4)`，注释写着「该行实际出库成本（M44 起回写；历史行为 NULL，退货时按流水兜底）」。
- `SalesDeliveryService:299`：出库审核时 `item.setCostAmount(issue.getTotalCostAmount())` —— **行级实际成本，跨批出库时是各批成本之和，已经是权威值**。
- 但全仓唯一的读取点是 `SalesReturnService.resolveItemCost`（退货回冲用）。

也就是说：**一张出库单的钱（收入）和它的货本（成本）在同一行上并排放着，系统却从没把这两个数相减**。这是「字段写了、没人读」的典型缺口（与 AGENTS 坑 250 同一类信号）。

M135 刚上客户价格协议（数量阶梯 + 生效区间 + `price_source` 留痕），上完之后用户必然要问「按协议价成交的这单到底赚多少」——现在答不出来，只能去利润表看公司整体毛利。

### 1.3 为什么不能直接拿利润表凑

利润表的毛利是**总账口径**：`6001 − 6401` 的期间发生额，且已经吃进了期末的成本调整（材料成本差异分摊 M105、成本重估 M129、完工/在制差异 M127/M128）。这些调整**不落在任何一张出库行上**，所以：

- 从利润表回推「按客户的毛利」在数学上不可能（总账没有客户维度）；
- 从出库行算出的毛利与利润表毛利**天然不相等**，差额就是那批期末调整。

这一点必须在页面上明说，不能让用户看到两个数字后怀疑系统坏了（AGENTS 坑 62 的教训：两套口径并存时，解释必须跟着数字一起出现）。

## 2 对标

| 系统 | 对应功能 | 本设计采纳的部分 |
|---|---|---|
| SAP | `VBOX` 销售分析 / `S_ALR_87012328` 毛利分析，按客户物料层级 | 维度切换 + 行级下钻 |
| Oracle EBS | `DBI` 毛利分析（OM 出货行 = 收入，COGS 来自成本管理器） | **收入与成本都取「出货行」**，不从订单行算 |
| 用友 U8 | 销售毛利分析表（按客户/存货/部门/业务员） | 四个维度 |
| 金蝶 K3 | 销售毛利表，含「毛利额 / 毛利率」双列 | 毛利率口径 + 0/负分母单列 |
| Odoo | `sale.margin` 在 `sale.order.line` 上（订单口径，未发货也算） | **不采纳**：Odoo 是订单预期毛利，本系统要的是已实现毛利 |

关键差别：Odoo 把毛利挂在订单行（预期），SAP/Oracle/用友/金蝶都把毛利挂在**出货/开票行**（已实现）。本系统收入确认点是**出库审核**（`SalesDeliveryService` 记 `贷 6001 / 借 6401`），所以毛利必须按出库行算——订单行只能算「预期毛利」，会与账面收入脱节。

## 3 口径决策

### D1 基底 = 已审核销售出库行

只算 `sales_delivery.status = 'APPROVED'` 的单据行。草稿不计（未确认收入、未扣库存、未记凭证）。

**不按订单行算**：订单行 `price/amount` 是承诺价，未发货就没收入；混进来会把「已下单未发货」算成毛利，与 6001 的发生额对不上。

### D2 收入取 `amount`，成本取 `cost_amount`，NULL 时按流水兜底（**只读**）

- 收入 = `sales_delivery_item.amount`（出库行金额 = 实际发出数量 × 订单价快照）
- 成本 = `sales_delivery_item.cost_amount`
- `cost_amount IS NULL` 时（M44 之前的历史出库行）：按 `inv_transaction`（`biz_type='SALES_DELIVERY'`、`biz_id=出库单 id`、`material_id`）的 `cost_amount` 求和兜底

**兜底只读、绝不回写**：`SalesReturnService.resolveItemCost` 兜底算过一次会 `update` 回 `cost_amount`（那是退货的真需要，要留痕）。报表是只读接口，**不能在 GET 里写库**——并发刷新会互相覆盖、`updated_time` 被报表刷脏、审计上看不出到底谁改的。这条要写进代码注释，防止后人「顺手也回写一下」。

### D3 退货对称冲减

已审核销售退货行（`sales_return.status='APPROVED'`）按 `sales_return_item.amount` / `cost_amount` **做负数**计入同一维度。

退货本来就是「原价冲应收、原成本回 6401」（M44 定），所以：
- 收入冲减 = `amount`
- 成本冲减 = `cost_amount`（退货审核时按原出库行成本摊出来的，`V53:50`）

**不允许只冲收入不冲成本**：那会让毛利凭空涨一截（退货把收入退回去、货还没回库的话成本也不该留）。

### D4 日期基准 = `delivery_date` / `return_date`

不用 `created_time`。报表必须按业务日期过滤，否则「补录昨天的出库单」会被算到今天（与 AGENTS 坑 60/63 同源）。

退货的日期用 `sales_return.return_date`。

### D5 四个维度：客户 / 物料 / 业务员 / 价格来源

| 维度 | 取数路径 |
|---|---|
| 客户 | `sales_delivery.customer_id` |
| 物料 | `sales_delivery_item.material_id` |
| 业务员 | `fin_receivable`（`biz_type='SALES_DELIVERY'`、`biz_id=出库单 id`）的 `salesman_id` |
| 价格来源 | `sales_delivery_item.order_item_id → sales_order_item.price_source`（`AGREEMENT`/`MATERIAL`/`MANUAL`/`NONE`/NULL=历史） |

**业务员为什么不 join 订单头**：`V80__salesman_aging.sql:1-7` 已经定了三个字段三种语义，其中

```
base_customer.salesman_id   客户当前归属 —— 只用于新单默认带出
sales_order.salesman_id     这单谁签的   —— 只用于生成应收时取快照
fin_receivable.salesman_id  这笔钱谁负责 —— 报表唯一口径，出库生成那一刻定格
```

**报表按 `fin_receivable.salesman_id` 归集，这是 M84 D4 写死的；用 `sales_order.salesman_id` 会让同一笔出库在「账龄按业务员」和「毛利按业务员」两张表里归到两个人**。虽然 `SalesOrderService.update:228` 确实守卫了「已出库不许改签单人」、join 订单头也能得到稳定值，但那只是碰巧稳定，口径不一致才是真问题。

`NULL` = 未分派（`V80` 之前的历史行，以及 **0 元出库**——`SalesDeliveryService:357` 只在 `revenueTotal > 0` 时生成应收，见 AGENTS 坑 60）。未分派单列 `unassignedRevenue` 提示，不做任何回填。

退货行的业务员沿用**原出库单那张应收**的 `salesman_id`（退货冲的就是同一张应收，钱的归属不变）。

价格来源维度是本里程碑对 M135 的价值兑现：**能回答「按协议价成交的毛利是否真的高于手工价」**。

### D6 成本缺失单列，不伪装成高毛利

`cost_amount` 与流水兜底都拿不到成本的行（例如 M107 那批「领料成本缺口」的兄弟场景、或物料无成本价）：

- 该行 `cost` 记 0，但**单独计数** `costMissingLines` + `costMissingAmount`
- 返回体顶层给 `costMissing` 汇总，页面用黄色提示条说明「N 行缺成本，已按 0 计，毛利额虚高」

**绝不能静默按 0 算完就交差**：成本和 0 → 毛利率 100%，用户会拿这个数去定价、去考核销售。这与 M107 台账「不假装没数据」是同一条原则。

### D7 毛利率分母 ≤ 0 时给 null，不除

0 元出库（赠品、样品、零价补发，AGENTS 坑 60 的真实场景）与退货大于出库（净额为负）时：

- `grossMarginRate` 返回 `null`（JSON 里是 `null`，不是 0）
- 页面显示 `—`，不显示 `0.00%` 或 `Infinity`

判据：**分母为 0 或负，比率就没有定义**，编一个数出来比留空更糟。

### D8 不含期末成本调整，页面必须标注；不与利润表做对账

本表口径 = 「出库行收入 − 出库行成本」，**不含**：材料成本差异分摊（M105）、存货成本重估（M129）、完工与在制差异结转（M127/M128）。

页面顶部固定一条说明（不是可关的提示）：

> 本表按出库行计算，未含期末成本差异分摊与成本重估，与「经营利润表」的毛利存在差额，差额即期末调整金额。

**不做自动对账差列**：利润表毛利与业务毛利之间的差额来自多张期末凭证，硬凑一个「差额」列出来只会让人追着问「这 894 是什么」（M76 的账实差就是这么来的）。第一版给说明，不给假精度。

### D9 权限复用 `report:analysis`，但菜单必须新增

同级 9 张报表全部共用 `report:analysis`（`router/index.ts:74-82`）。本表继续复用，**不新增权限码**——省掉 `sys_permission` 种子 + 角色授权 + 前端权限点三处改动（AGENTS 坑 48/56 的坑就埋在这里）。

但**菜单必须新增两处**（AGENTS 坑 49：侧栏真值在 `views/layout/Index.vue` 的手写数组里，不是从 `sys_permission` 渲染的）：
1. `router/index.ts` 加路由
2. `views/layout/Index.vue` 的 `menus` 数组加一项（`group: 'overview'`，与其它报表同组）

漏掉第 2 处 = 页面路由可达、用户点不到（M43 踩过，回归脚本里「侧栏有入口」这条断言不能删）。

### D10 不做的事

- **不做导出**：第一版先让数对、让口径说清楚；导出要处理列宽、合计行、缺成本标记，等口径稳定后单独做。
- **不做订单预期毛利**：与 D1 冲突（未发货不算收入）。
- **不做图表**：先出表。趋势图要按月聚合，而月聚合必须先解决「跨月退货怎么归月」，不在本期。
- **不做「毛利为负」的告警**：负毛利是真实的（清库、竞品打压），交给用户看，不弹窗。

## 4 影响面

### 4.1 无迁移

不建表、不加列、不加权限码。这是本里程碑刻意的选择：**指标能从既有列算出来，就不要新建汇总表**。汇总表一旦建了就要维护（出库改了要重算、退货改了要重算、成本兜底回写后要重算），而当前数据量（中小离散制造，单租户出库行十万级）直接聚合 SQL 完全够。

### 4.2 后端（`yichen-erp-report`）

| 文件 | 改动 |
|---|---|
| `dto/SalesGrossMarginLine.java` | 新建：行级形状（docId/docNo/bizDate + 四维度 id/code/name + qty/revenue/cost），Mapper 直接返回 |
| `dto/SalesGrossMarginRow.java` | 新建：维度聚合行（dimKey/dimCode/dimName + lineCount/qty/revenue/cost + grossAmount/grossMarginRate + costMissingLines/Revenue + unassignedLines/zeroRevenueLines） |
| `dto/SalesGrossMarginResponse.java` | 新建：`rows` + 合计（qty/revenue/cost/grossAmount/grossMarginRate）+ `costMissing*` + `unassigned*` + `zeroRevenueLines` + `truncated` / `scannedLines` + 查询回显 |
| `mapper/SalesGrossMarginMapper.java` | 新建：`outboundLines`（含 COALESCE 成本兜底子查询）+ `returnLines`（负数）**两条 `@Select`，不 UNION** |
| `service/SalesGrossMarginService.java` | 新建：日期 cap、维度白名单、行数上限、聚合、缺成本口径、比率 null |
| `controller/SalesGrossMarginController.java` | 新建：`GET /reports/sales-gross-margin`，权限 `report:analysis` |

SQL 的租户条件由 MyBatis-Plus 租户拦截器给 `@Select` 自动补（与 `SalesPriceAgreementMapper` 同口径），**手写 SQL 里不写 `tenant_id`**。

**出库行与退货行刻意不 UNION**：两条的驱动表不同（`sales_delivery_item` vs `sales_return_item`），而租户拦截器解析表名补条件时，一条 UNION 里的多张表容易只补到第一张——分开写既有语义，也避开这个陷阱。

客户名/物料名/业务员名一律在 SQL 里 join（`base_customer`/`base_material`/`fin_receivable`+`sys_user`）：`report` 模块依赖只有 common / framework / base / finance / purchase / inventory，**不依赖 sales、system**，Service 只做聚合。

成本兜底写成 `COALESCE(d.cost_amount, (SELECT SUM(t.cost_amount) FROM inv_transaction t WHERE … SALE_OUT …))`，利用 `COALESCE` 短路，只有 `cost_amount` 为 NULL 的行才执行子查询。

### 4.3 前端（`yichen-erp-ui`）

| 文件 | 改动 |
|---|---|
| `views/report/SalesGrossMargin.vue` | 新建：查询区（日期区间 + 维度切换 + 关键字）→ 汇总卡（收入/成本/毛利/毛利率，缺成本时卡片转黄）→ 明细表（维度列 + 双金额列 + 毛利率 + 缺成本标记）→ 说明条 |
| `api/report.ts` | 加 `salesGrossMargin(params)` |
| `router/index.ts` | 加 `report/sales-gross-margin` 路由 |
| `views/layout/Index.vue` | `menus` 数组加一项（`group: 'overview'`） |

## 5 判据（真机 + 测试）

1. 出库 10 件 × 100 元、行成本 600 → 收入 1000、成本 600、毛利 400、毛利率 40.00%
2. 同客户退回 2 件（成本 120）→ 收入 800、成本 480、毛利 320、毛利率 40.00%（比率不变）
3. 只退 1 件且出库与退货**跨维度**（客户不同不可发生，但跨物料可验证）→ 各维度各自冲减，合计仍平衡
4. 0 元出库（`price=0`）→ `grossMarginRate = null`，页面显示 `—`
5. 历史出库行 `cost_amount IS NULL` → 按流水兜底出成本，且**查完库里的 `cost_amount` 仍是 NULL**（只读证据）
6. 物料无成本、流水也没有 → 计入 `costMissingLines`，页面黄条提示，`grossAmount` 按 0 成本算
7. 草稿出库单不计入（审核前后总收入不变）
8. 按业务员维度：出库后改订单签单人被拒（M84 既有守卫），报表业务员不漂移
9. 按价格来源维度：协议价单 `AGREEMENT`、手工价单 `MANUAL`，各自毛利可对比
10. 日期过滤按 `delivery_date`：把出库单 `delivery_date` 改成区间外、`created_time` 留在区间内 → 报表不计入（证明没按 `created_time`）

## 6 反向验证计划

| 改动 | 期望变红 |
|---|---|
| 把 `status='APPROVED'` 过滤去掉（草稿计入） | 判据 7 |
| 把退货冲减整段注释掉 | 判据 2 |
| 把 `cost_amount IS NULL` 兜底去掉（NULL 当 0） | 判据 5 |
| 缺成本计数改成不计数 | 判据 6 |
| 日期过滤从 `delivery_date` 换成 `created_time` | 判据 10 |
| 兜底时顺手 `update cost_amount` | 判据 5 的「库内仍 NULL」 |

## 7 实测记录

### 7.1 测试：`SalesGrossMarginTest` 18 例全绿

`yichen-erp-admin/src/test/java/com/yichen/SalesGrossMarginTest.java`，跑在 Testcontainers `postgres:18-alpine` 上，18 例 63.5s。

覆盖判据 1/2/4/6/7/9/10 + 白名单 + 关键字 + 未分派 + 价格来源 NULL（真机缺陷回归）。

### 7.2 反向验证（三条实测变红后恢复）

| 改动 | 实测 |
|---|---|
| 去掉 `h.status='APPROVED'` / `rh.status='APPROVED'` | **2 红**：`draftDeliveryNotCounted`（expected 0 but 1）、`draftReturnNotCounted`（expected 400 but 320） |
| 退货成本改成 `0 AS cost` | **1 红**：`returnOffsetsRevenueAndCost`（expected 480 but 600） |
| 缺成本分支改成「按 0 累加、不计数」 | **1 红**：`unknownCostCountedAsMissing`（expected 1 but 0） |

第一次把缺成本分支写成 `if (false)` 得到的是 NPE（error 而非 failure），换成等价写法后拿到干净的断言失败——**反向验证要的是断言失败，不是异常**。

### 7.3 真机验收（18080，本里程碑无迁移，Flyway 停在 v105）

同区间（2026-10-03 ~ 2027-01-01）接口与手写 SQL 完全一致：

| 客户 | 行数 | 收入 | 成本 | 毛利 |
|---|---|---|---|---|
| CUS-AN | 4 | 960.0000 | 200.6523 | 759.3477 |
| CUS-E2E | 17 | 2558.0000 | 962.0000 | 1596.0000 |
| CUS-INV | 4 | 200.0000 | 84.0000 | 116.0000 |
| CUS-RL | 1 | 160.0000 | 2000.0000 | −1840.0000 |
| CUST-001 | 8 | 282.0000 | 162.7213 | 119.2787 |
| **合计** | **34** | **4160.0000** | **3409.3736** | **750.6264（18.04%）** |

MATERIAL 维度 7 行、SALESMAN 维度 3 行、PRICE_SOURCE 维度 2 行，合计三项均为 4160 / 3409.3736 / 750.6264。

### 7.4 真机缺陷：`Map.of` 的 `get(null)` 抛 NPE（PRICE_SOURCE 维度 10005）

点「按价格来源」直接 `{"code":10005,"message":"系统内部错误"}`，日志 `NullPointerException: Cannot invoke "Object.hashCode()" because "pk" is null`。

根因：`Map.of(...)` 是不可变 Map，**`get(null)` 直接抛 NPE**（不是返回 null）。真机 31 行历史出库行的 `price_source` 是 NULL（V102 之前没有这一列），测试造数全部带值就抓不到。

修法 `nameOf` 显式判空 → 落「未记录」；补测试 `nullPriceSourceGroupedAsUnrecorded`（断言 `dimKey=__NULL__`、`dimName=未记录`），再跑 18 例全绿后才敢说修好了。

**这条是本里程碑唯一被真机抓到的缺陷**，也说明「测试全绿 + 四个维度只核对了三个」仍然会漏——维度枚举必须逐个在真机上点一遍。

### 7.5 合计口径的修正：跟筛选，不取全量

初版按坑 41 写成「过滤只影响展示、合计全量」，真机 `?keyword=E2E` 返回 **1 行 2558 而合计 4160**，用户看到会先怀疑系统坏了。

按坑 64 的判据改为**合计跟筛选**（`keyword` 在累加前生效）：本表 D8 已写明不与总账对账，合计只回答「现在看到的这批赚多少」。`scannedLines` 仍取全量行数，用于判断数据规模。页面表尾文案同步改成「同时收窄表格与上方合计」。

### 7.6 缺成本与 0 元的真机验证（造数，验完即删）

当期真实数据的 `costMissingLines` 恰好是 0，判据 6 没被覆盖，因此直插一组「未进账」的测试数据（不审核、不产生流水与凭证）：

- 出库行 10 件 × 100 元、`cost_amount IS NULL`、无 `SALE_OUT` 流水 → **缺成本 1 行 / `costMissingRevenue` 1000**，该行毛利率 100%（页面黄条提示）
- 出库行 2 件 × 0 元 → `zeroRevenueLines=1`，该行 `grossMarginRate` 为 null（页面 `—`）
- 业务员未分派 2 行、`unassignedRevenue` 1000

验完 `DELETE` 掉 4 张表的相关行，复核残留为 0（单据/行/流水/凭证），接口回到基线 34 行 4160 / 3409.3736 / 750.6264。

### 7.7 浏览器回归：`e2e/m140-sales-gross-margin.mjs` 30 通过 / 0 失败

覆盖侧栏入口（坑 49）、口径说明不可关闭、四个汇总卡与接口逐项一致、8 列表头、末列未被挤出、负毛利标红、三个维度切换（物料 7 行 / 价格来源含「未记录」/ 业务员含「未分派」）、关键字收窄表格与合计、重置、无 pageerror / 无 code≠0。

**反证**：把 `views/layout/Index.vue` 的「销售毛利」菜单项注释掉再跑 → 29 通过 / **1 失败**（侧栏入口那条），恢复后回到 30/0。脚本不是永绿。

顺带修了页面可读性：业务员未分派行原来首列只有一个「—」，用户分不清「没人」还是「没数据」，`nameOf` 改成返回「未分派」，测试与 e2e 各加一条断言。
