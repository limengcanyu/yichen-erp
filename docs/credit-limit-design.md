# 客户信用额度与逾期管控（M47）设计：额度管住「能不能再发」

> 状态：设计已自审（Q1–Q16），待确认后开发
> 里程碑：M47｜迁移：V55｜新增页面：`/sales/credit`｜测试类：`CreditLimitTest`

## 1. 为什么必须做

M37–M46 把财务链条补到了「收付款可核销、核销可作废、发票可红冲」，但**销售侧没有任何「能不能继续给这个客户挂账」的判断**：只要库存够，出库单审核就一定能过，应收会一直往上涨，直到财务在账龄表里看到一堆逾期——那时货已经发了。

具体缺口三处：

1. **`base_customer.credit_limit` 列从 V3 就在，但全项目零引用**（`grep credit_limit` 只有建表与实体字段，没有任何校验）。它是一个「填了也不生效」的字段——比没有更糟。
2. **下单没有上限**：客户可以连开 20 张已审核订单，出库时逐单通过，敞口无上限。
3. **逾期无联动**：M38 有了 `due_date`、M29 有了承诺逾期标红，但「客户欠钱超过 N 天就别再发货」这条最基本的商业规则没有落点。销售只能靠人脑记。

对标看，这是主流 ERP 必备的一环：SAP 的信用管理（`FD32` 维护额度 + `VKM1` 冻结超限的销售订单）、Odoo 的 `res.partner.credit_limit` + 出库前 `credit` 校验、用友/金蝶的「信用管理」（额度 + 账期 + 逾期三重管控）、Oracle 的 `Credit Check Rules`。中小企业不需要信用控制范围与风险类别，但「额度 + 逾期」两个维度必须有。

## 2. 对标与取舍

| 能力 | SAP | Odoo | 用友/金蝶 | 本项目（M47） |
|---|---|---|---|---|
| 额度维护 | `KNKK.KLIMK`（信用控制范围级） | `res.partner.credit_limit` | 客户档案「信用额度」 | `base_customer.credit_limit`（V3 已有，本期启用） |
| 敞口口径 | 未清项 + 未清交货 + 未清发票 + 未清订单 | `credit`（应收）+ `sale.order` 未开票 | 应收余额 + 在途订单 | 未结应收 + 已审核未交订单 |
| 超额动作 | 冻结订单（`VKM1` 人工放行）/ 阻断 | 阻断（`credit_limit` + `check_limit`） | 提示 / 阻断（可配） | `credit_check`：`WARN` 提示 / `BLOCK` 阻断 |
| 逾期管控 | 账龄 + 催款程序 | 无内置（靠 `payment term` 提示） | 逾期天数阈值 + 阻断 | `credit_overdue_days` 阈值，命中即阻断 |
| 检查点 | 订单保存 / 交货 / 开票 | 订单确认 / 出库 | 下单 / 发货 / 开票 | 订单提交 + 订单审批落地 + 出库审批落地 |
| 变更留痕 | 信用额度变更历史 | `mail.thread` 消息 | 信用变更单 | **不做**（见 §11） |

**刻意不对齐的部分**：信用控制范围（多公司/多币种）、风险类别、信用保险、担保、自动放行审批流。中小企业的现实是「一个客户一个额度、超了就找老板签字」，做成可配的多层规则只会让实施成本翻倍。

## 3. 业务规则（三条，其余都是实现细节）

- **R1 额度**：`credit_limit > 0` 才启用额度管控；`0` 表示「不控」（与 SAP「未维护额度即不检查」一致）。超额（`敞口 + 本单金额 > 额度`）时按 `credit_check` 处理：`BLOCK` 拒绝，`WARN` 放行并在前端显示警告。
- **R2 逾期**：`credit_overdue_days > 0` 时启用；客户**最长逾期天数 ≥ 该阈值**即拒绝，与 `credit_check` 无关（它是显式配置的硬阈值）。
- **R3 检查点**：销售订单 `submit`（预检，超限直接拒，用户此时就能改）→ 销售订单 `markApproved`（审批链最后一环，防期间变化）→ 销售出库 `markApproved`（真正发货，最后一道闸）。**草稿不检查**，草稿不占额度。

## 4. 数据模型（V55，一张迁移）

`base_customer.credit_limit DECIMAL(18,4) DEFAULT 0` 已存在于 V3，本期只加两列：

```sql
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS credit_check VARCHAR(8) NOT NULL DEFAULT 'BLOCK';
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS credit_overdue_days INT NOT NULL DEFAULT 0;
COMMENT ON COLUMN base_customer.credit_limit IS '信用额度，0 = 不控（SAP：未维护额度即不检查）';
COMMENT ON COLUMN base_customer.credit_check IS '超额动作：WARN 提示放行 / BLOCK 拒绝';
COMMENT ON COLUMN base_customer.credit_overdue_days IS '逾期阻断阈值（天），0 = 不按逾期阻断';
```

- `NOT NULL DEFAULT` 是有意的：迁移后**所有存量客户 = 不控**（额度 0、阈值 0），行为与迁移前完全一致，不会把演示数据锁死。
- 不加索引：信用视图按客户全量算，客户表只有几百行（见 §5⑦）。
- 不建新表：额度是主数据字段，敞口是**实时算**的派生值（和 M29 承诺达成率一样不落快照，理由见 §5⑥）。

权限（挂 `biz:sales`，id 全部动态取号，见坑 48）：

| code | 类型 | 名称 |
|---|---|---|
| `sales:credit` | MENU | 客户信用（`/sales/credit`） |
| `sales:credit:edit` | BUTTON | 调整信用额度 |

改额度还有一个入口是客户表单（已有 `base:customer` 权限），两个入口共用同一段校验。

## 5. 八条口径（最容易被改坏的地方）

### ① 敞口 = 未结应收 + 已审核未交订单，**两段必须都算**

```
敞口(客户, 排除订单?) =
    未结应收 Σ(amount − settled_amount)                    ← finance
  + 已审核未交订单 Σ(quantity − delivered_qty) × price     ← sales（排除指定订单；不认 returned_qty，见 §5③）
  + 本次新增金额（订单审核 = 本单 totalAmount；出库审核 = 0）
```

只算应收的话，**下单阶段的敞口恒为 0**，拦截点全落在出库——客户可以先把订单全下进来占住交期，再慢慢等库存，这恰恰是信用管理要防的场景（SAP 冻结的就是 open order）。反过来只算订单也不行：已发货未收款才是真正的坏账风险。

### ② 出库不加本单金额，订单审核必须排除自身

订单 `markApproved` 时，该订单的「未交余量」刚好等于本单金额，如果不排除自身就会**双算**一次（判成超额而实际没有）。出库 `markApproved` 时，订单余量里已经包含本单待发数量（`delivered_qty` 尚未回写），所以**不能再加本单金额**。这一对判断写反了，症状是「额度 100、只下一张 100 的单，出库却被拒」。

### ③ 退货必须释放额度：信用口径**不认** `returned_qty`

M44 的可发量 = `quantity − delivered_qty + Σ returned_qty`（坑 51：`delivered_qty` 是实发事实，退货是另一个维度，退回的货允许补发）。**但信用侧必须用 `quantity − delivered_qty`，不带 `+ returned`**：

- 退货意味着这笔生意缩水，客户欠的钱（`reduceReceivable` 回减 `amount`）与我方还欠他的货（订单余量）同时减少，额度必须真实释放。
- 若沿用 `+ returned_qty`，客户退 40 的货之后额度仍被占着 40，销售会觉得「系统赖账」。
- 两种口径**刻意不同**：履行口径防少发，金额风险口径防坏账。混用的代价是额度不释放。
- 补发不会因此被拦：退货后应收降 40、订单余量降 40，补发把应收补回 40，敞口始终等于原值——不会出现「退货后发不出货」。

（这条在编码阶段推翻过一次设计稿的原口径，见 §12.3 记录。）

### ④ 逾期只看未结清的应收，最长天数按最老一笔算

`due_date < today AND status <> 'SETTLED' AND deleted = false`。`status = PARTIAL` 也算逾期（欠钱不还就是欠钱不还）。`due_date` 为 NULL 的历史行（V48 之前没有账期）**按不逾期处理**，否则升级当天全库爆红。

### ⑤ 校验必须在「写操作之前」，且状态不变

- 订单 `markApproved`：校验放在 `transition(order, "SUBMITTED", "APPROVED")` **之前**——拒的时候单据必须仍是 `SUBMITTED`，审批人还能驳回或让销售改。
- 出库 `markApproved`：校验放在 `inventoryService.decreaseAtCost(...)` **之前**——虽然 `@Transactional` 会回滚库存，但日志里出现「先扣后回滚」会让真机排查误判（M42 的经验）。
- 报错码统一 `30005 CREDIT_LIMIT_EXCEEDED`，文案必须点名「额度 / 已占用 / 本单 / 超出」四个数，销售才能一眼知道缺多少（对照 M43/M44 的「可冲减只剩 Z」文案风格）。

### ⑥ 敞口实时算，不落快照、不建表

与 M29 承诺达成率同策略：额度、应收、订单余量都是当下事实，落快照就多一份「什么时候算的」的对账负担。代价是每次视图要跑几个聚合查询，客户数量级（几百）完全撑得住。

### ⑦ 视图在内存过滤与分页，不到 SQL 里拼敞口

`onlyOver` / `onlyOverdue` 这类筛选依赖算出来的敞口值，SQL 里分页再内存过滤会让「第 2 页只有 3 条」。做法与 M29 `lines` 一致：**取客户（上限 2000）→ 批量取应收聚合 → 批量取订单聚合 → 内存拼装 → 过滤 → 内存分页**。客户超过 2000 时退化为「按关键词过滤后取前 2000」，并在页面提示收窄条件。

### ⑧ 软校验，不保证并发强一致

检查是「读 → 判」，不加锁：两个销售同时提交两张单，可能都通过、合计超限一张单的金额。这是可接受的（SAP 的信用检查同样不是事务级强一致，靠 `VKM1` 事后冻结兜底）。**不能**为了「强一致」去锁客户行——那会把下单串行化。但落地写库仍走既有 `updateById` + 状态守卫（坑 52 的范围不变）。

## 6. 实现落点

```
yichen-erp-admin/src/main/resources/db/migration/V55__customer_credit.sql   新增 2 列 + 2 权限 + ADMIN 授权

yichen-erp-common/.../ErrorCode.java                        + CREDIT_LIMIT_EXCEEDED(30005)
yichen-erp-base/.../entity/BaseCustomer.java                + creditCheck / creditOverdueDays
yichen-erp-base/.../controller/BaseCustomerController.java  + PUT /{id}/credit（独立额度调整入口）
yichen-erp-base/.../dto/CustomerCreditRequest.java          新增（额度 / 级别 / 逾期阈值，三项必填）

yichen-erp-finance/.../service/CustomerCreditQueryService.java   新增（只读聚合，finance 拥有「应收口径」）
yichen-erp-finance/.../dto/ReceivableCreditSnapshot.java          新增（未结 / 逾期金额 / 逾期笔数 / 最长逾期天数）
yichen-erp-finance/.../mapper/FinReceivableMapper.java            + @Select 按客户批量聚合（一次查回一页客户）

yichen-erp-sales/.../service/SalesCreditService.java              新增（敞口组装 + 判定 + 视图 + 预检）
yichen-erp-sales/.../dto/CreditSnapshot.java                      新增（额度 / 敞口 / 可用 / 逾期 / 订单余量）
yichen-erp-sales/.../dto/CreditCheckResult.java                   新增（允许? 级别 文案）
yichen-erp-sales/.../dto/CreditViewRow.java                       新增（视图行）
yichen-erp-sales/.../controller/SalesCreditController.java        新增（3 个只读接口）
yichen-erp-sales/.../service/SalesOrderService.java               submit 预检 + markApproved 硬校验
yichen-erp-sales/.../service/SalesDeliveryService.java            markApproved 硬校验（扣库存之前）

yichen-erp-ui/src/api/sales.ts                          + 信用视图 / 明细 / 预检 / 改额度
yichen-erp-ui/src/views/sales/CreditLimit.vue           新增页面
yichen-erp-ui/src/views/sales/Order.vue                 选客户后信用条（额度/已用/可用）+ 超限黄红提示
yichen-erp-ui/src/views/base/Customer.vue               表单加「信用额度 / 超额动作 / 逾期阈值」三字段 + 列表「信用额度」列
yichen-erp-ui/src/router/index.ts                       + /sales/credit
yichen-erp-ui/src/views/layout/Index.vue                + 侧栏「客户信用」（坑 49：三处都要改）

yichen-erp-admin/src/test/java/com/yichen/CreditLimitTest.java   新增（15 例）
```

**为什么 finance 只给「应收快照」而不判额度**：finance 不知道销售订单（不反向依赖 sales）。所以 `CustomerCreditQueryService` 只回答「这个客户欠多少、逾期多少天」，判定与敞口组装放在 sales——它是唯一同时能看到订单与应收的地方（sales 已依赖 finance，既有 `ArapService` 就是先例）。

**权限降级**：`check` 接口要 `sales:credit`。只有 `sales:order` 权限的销售看不到额度条（前端 `hasPermission('sales:credit')` 才渲染），下单流程不受 403 影响——不能因为「查不到信用」就让开单也失败。

## 7. 接口契约

### 7.1 信用视图（分页）

`GET /api/v1/sales/credit?pageNum=1&pageSize=20&keyword=&onlyOver=false&onlyOverdue=false`（权限 `sales:credit`）

```json
{ "records": [{
    "customerId": 213..., "code": "KH001", "name": "华东机械",
    "creditLimit": 100000.0000, "creditCheck": "BLOCK", "creditOverdueDays": 30, "creditDays": 30,
    "unsettledAmount": 62000.0000, "openOrderAmount": 45000.0000,
    "exposure": 107000.0000, "available": -7000.0000, "usageRate": 107.0,
    "overdueAmount": 12000.0000, "maxOverdueDays": 47, "overdueCount": 2, "openReceivableCount": 5
  }], "total": 18, "truncated": false }
```

`truncated=true` 表示客户数超过 2000 被截断（§5⑦）。`usageRate` 允许 > 100（超限要一眼看到），`available` 允许为负。

### 7.2 单客户明细

`GET /api/v1/sales/credit/{customerId}`（权限 `sales:credit`）→ `{ snapshot, receivables[], openOrders[] }`

- `receivables[]`：`docNo / bizNo / dueDate / amount / settledAmount / unsettled / status / overdueDays`
- `openOrders[]`：`docNo / orderDate / totalAmount / remainingAmount / remainingQty`（只回有剩余量的行）

### 7.3 预检（前端信用条）

`GET /api/v1/sales/credit/check?customerId=&amount=&excludeOrderId=`（权限 `sales:credit`）

→ `{ allowed, level, limitAmount, exposure, available, overdueDays, overdueAmount, message }`

`level` = `NONE`（不控）/ `WARN`（超限但放行）/ `BLOCK`（超限拒绝）/ `OVERDUE`（逾期拒绝）。订单页在选客户、改数量、改单价时调它，把额度条画成绿色/黄色/红色；`allowed=false` 时把「保存/提交」按钮置灰并显示 `message`（不是等点了才报错）。

### 7.4 调整额度

`PUT /api/v1/base/customers/{id}/credit`（权限 `base:customer`），body `{ creditLimit, creditCheck, creditOverdueDays }`

- `creditLimit ≥ 0`、`creditCheck ∈ {WARN, BLOCK}`、`creditOverdueDays ∈ [0, 365]`；
- 只改这三列，**不碰** `credit_days`（账期是 M38 的字段，改它会影响 due_date 生成，必须走客户编辑）；
- 用 `lambdaUpdate().set(...)` 显式写三列（坑 16：`updateById` 会把 `0` 当正常值但漏 null，这里三列都非空，用 wrapper 更稳）。

## 8. 交付步骤

1. V55 迁移 → 编译 → 重启 → 真机确认两列与两个权限落地（`SELECT MAX(id) FROM sys_permission` 动态取号）。
2. `CustomerCreditQueryService` + `ArapService.creditOf/creditsOf`（finance 侧，含逾期天数）。
3. `SalesCreditService`（敞口组装、判定、视图、预检）+ 三张单据挂钩。
4. `CreditLimitTest` 15 例，全绿。
5. 前端：`CreditLimit.vue`、订单页信用条、客户表单三字段、路由 + 侧栏（坑 49 三处）。
6. 真机造数：一客户额度 100、已开票未收 60、在审订单 30 → 再下 20 的单提交应被拒（文案点名 110 > 100）。
7. 浏览器回归（`yichen-drama/e2e/m47-check.mjs`）：侧栏入口 → 视图 → 行内改额度 → 订单页信用条变红 → 提交被拒 → 调大额度后提交通过。
8. 文档同步（`AGENTS.md` 进度段与验证手段、`docs/progress-log.md`）→ 提交推送。

## 9. 自审 Q1–Q16

**Q1 为什么 `credit_limit = 0` 是「不控」而不是「一分钱都不能欠」？**
存量客户全部是 0（V3 默认值），若按「0 = 不能挂账」解释，升级当天所有客户都不能下单。SAP 的语义也是「未维护额度即不检查」。真正想拦客户的场景，管理员会把额度设成一个具体数（哪怕是 1）。这条必须在页面文案里写明（「0 = 不限」），否则实施会误设。

**Q2 为什么敞口要包含「已审核未交订单」？只算应收不是更简单？**
见 §5①。只算应收会让下单阶段敞口恒为 0，拦截点全落到出库，客户可以先占满交期再慢慢等货。SAP `VKM1` 冻结的就是已确认未交货的订单。

**Q3 未交订单金额为什么用 `price × 剩余量` 而不是行 `amount`？**
`amount` 是整行金额，部分出库后无法拆分。`price` 为 NULL 时按 0 处理（历史数据可能有），不抛错——额度校验不该因为脏数据让整张单提交不了。

**Q4 退货为什么不回减 `delivered_qty`？信用侧又为什么不认 `returned_qty`？**
`delivered_qty` 是「实发累计」这个事实（坑 51），退货是另一个维度，不能回减。但信用侧算订单余量时**不认 `returned_qty`**（§5③）：退货让交易缩水，额度必须释放；M44 认 `returned_qty` 是履行口径（允许补发），与金额风险口径不是一回事。两个口径并存不矛盾——补发时应收会补回，敞口回到原值。

**Q5 出库为什么不再加本单金额？**
订单余量已含本单待发数量（`delivered_qty` 未回写），再加就是双算（§5②）。写反的症状是「额度刚好够一张单，出库却被拒」。

**Q6 `WARN` 级别的「提示」怎么让用户看见？后端返回值只有 code/message。**
不靠 `Result.message`（成功时是 `success`，塞警告文案会污染统一响应）。前端在选客户时调 `check` 接口画额度条，`level=WARN` 显示黄色条「已超额度 X，本次仍可提交」。后端在 `WARN` 放行时记 `log.info`（客户、敞口、本单），便于事后追溯。

**Q7 审批链走了一周，期间额度被别的单吃掉了怎么办？**
`markApproved` 再校验一次（这正是 R3 存在的理由）。报错文案引导两条路：「驳回本单」或「调大客户额度」。审批人不需要知道具体是哪张单吃掉的（明细在信用视图里查）。

**Q8 逾期命中被拒后销售怎么处理？**
文案点名「逾期 N 笔、金额 X、最长 Y 天」。处理路径是催款/核销（M37 已有），或由有权限的人临时调大 `credit_overdue_days`——系统不做「特批放行」工作流（§11）。

**Q9 会不会把演示数据锁死？**
不会。迁移后所有客户 = 额度 0 + 阈值 0 = 不控，行为零变化。只有手工设了额度的客户才进管控。

**Q10 并发两个单同时通过怎么办？**
接受（§5⑧）。不为信用检查加行锁，也不引入分布式锁——收益（少超一张单）远小于代价（下单串行化）。

**Q11 视图分页会不会错乱？**
过滤依赖算出来的敞口，所以必须内存过滤后内存分页（§5⑦）。客户数超过 2000 时截断并提示 `truncated`，而不是悄悄少数据。

**Q12 权限为什么要两个（`sales:credit` / `sales:credit:edit`）？**
销售员要能查客户还能欠多少（下单时会问），但不该能改额度（那是财务/老板的动作）。改额度的主入口是客户表单（`base:customer`），`sales:credit:edit` 只控制信用页的行内编辑按钮。

**Q13 新错误码 30005 会不会影响既有前端？**
不会。`request.ts` 对非 0 code 统一弹 `message`，30005 走同一条路径。文案由后端拼好（含四个金额），前端不加逻辑。

**Q14 校验放在 `transition` / `decreaseAtCost` 之前会不会有问题？**
不会有副作用，且是必须的：拒单时单据状态必须仍是 `SUBMITTED`（审批人能驳回），库存必须未动（避免日志出现「先扣后回滚」）。校验只读，放在最前面最安全。

**Q15 `SUBMITTED`（在审）订单算不算占用？**
不算。只有 `APPROVED` 才占额度，与 SAP「已确认订单」一致。否则会出现死锁：订单要审批通过才能占额度，而审批时又要查额度——虽然排除自身能绕开，但两单同时在审时仍会互相挤占，审批人看到的额度会莫名变少。在审期间占额度这件事，用「提交预检」覆盖（R3 第一道）。

**Q16 客户 `status = DISABLED` 要不要拦？**
不在本期范围。停用客户的拦截属于客户主数据治理，与信用是两件事，硬塞进来会让文案与责任人都说不清。如果将来要做，位置在 `SalesOrderService.validateRequest`（已有客户存在性校验旁边）。

## 10. 测试计划（`CreditLimitTest`，15 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 额度 0（不控） | 任意金额订单 submit + approve 通过 |
| 2 | `WARN` 超限 | submit 通过、approve 通过（不阻断） |
| 3 | `BLOCK` 超限 | submit 抛 30005，状态仍 `DRAFT` |
| 4 | `BLOCK` 未超限 | submit → approve 通过，订单 `APPROVED` |
| 5 | 审批前额度被调低 | `submitted` 的单 `markApproved` 抛 30005，状态仍 `SUBMITTED` |
| 6 | 出库审批超限 | 订单已审核后把额度调低 → 出库 `markApproved` 抛 30005，库存未变、`delivered_qty` 未变 |
| 7 | 已结清应收不占敞口 | 应收 `SETTLED` 后额度完全可用 |
| 8 | 部分核销 | 敞口 = `amount − settled`，可用额度按差额算 |
| 9 | 退货释放额度 | 订单 100 全发后退 40 → 应收 60、订单余量 0、敞口 60；新单 40 可提交（60+40=100），新单 50 被拒 |
| 10 | 逾期阈值命中 | `credit_overdue_days=30`、逾期 47 天 → 拒，文案含「47」与逾期金额 |
| 11 | 逾期阈值 0 | 逾期客户仍可下单 |
| 12 | 排除自身 | 额度 100、单张 100 的订单 submit 通过（不双算） |
| 13 | 出库不双算 | 同上订单出库审批通过（额度刚好够） |
| 14 | 视图汇总 | 两客户（一超限一正常）+ `onlyOver=true` 只回超限那个；`usageRate > 100` |
| 15 | 额度接口校验 | 负数额度 / 非法级别 / 阈值 400 分别抛 10001 |

沿用 M43/M44 的造数习惯：`@BeforeEach` 幂等建客户（独立 code，避免污染其它用例）、库存用 `InventoryService.increaseTx` 铺货、应收直接 `ensureReceivable` 造（不必真走一遍出库）。

## 11. 明确不做

- **信用额度变更历史表**：额度调整只落 `updated_by/updated_time`。真要做审计，后续接统一操作日志，而不是为这一列建一张表。
- **信用控制范围 / 风险类别 / 多币种额度**（SAP `KNKK` 的完整模型）：单客户单额度。
- **超额特批审批流**：不做「超限单走特批」的第二条审批链——M30 的审批链已经够重，再加一层会让销售放弃使用。处理方式是「调额度」或「驳回」。
- **自动冻结/解冻订单**：不做定时任务扫描敞口冻结订单；只在提交与落地两个动作上拦。
- **供应商侧对称管控**（预付款、供应商信用）：采购侧的风险是「付了钱不发货」，与客户挂账不同模型，另案。
- **强一致并发控制**（锁客户行、分布式锁）。
- **MES / 开放平台联动**：信用不影响 MRP 与 ATP（在审订单本来就不进 MRP 供给/需求口径），MES 零改动。
- **客户停用联动**（见 Q16）。

## 12. 交付记录

### 12.1 改动文件

**迁移与权限**：`V55__customer_credit.sql`（`credit_check` / `credit_overdue_days` 两列 + 两条 CHECK + 权限 `sales:credit`(MENU) / `sales:credit:edit`(BUTTON) 动态取号，真机落地 id **150 / 151**，ADMIN 已授权）。

**common / base**：`ErrorCode` 加 `CREDIT_LIMIT_EXCEEDED(30005)`；`BaseCustomer` 加两字段；新增 `CustomerCreditRequest`；`BaseCustomerController` 加 `PUT /{id}/credit`（校验 + `lambdaUpdate` 显式 set 三列 + `updatedTime`）。

**finance（只管应收侧聚合，不反向依赖 sales）**：新增 `ReceivableCreditSnapshot`；`FinReceivableMapper.creditByCustomers` 批聚合；新增 `CustomerCreditQueryService`（IN 分片 500、缺行补零）。

**sales**：新增 `CreditCheckResult` / `CreditViewRow`(含 Detail/ReceivableRow/OpenOrderRow) / `CreditViewPage`、`SalesCreditService`（`assertAllowed` 为三道闸唯一入口）、`SalesCreditController` 三个只读接口；`SalesOrderService.submit/markApproved` 与 `SalesDeliveryService.markApproved` 接入校验。

**前端**：`api/sales.ts` 加四接口与类型；新页 `views/sales/CreditLimit.vue`；`SalesOrder.vue` 弹窗内信用条（`watch` 客户 + 合计金额，`excludeOrderId` 排除自身）；`base/Customer.vue` 加「超限处理 / 逾期阈值」两列与两个表单字段；`router/index.ts` 与 `views/layout/Index.vue` 手写 `menus` 同步（坑 49 三处齐改）。

### 12.2 真机验收（客户 CUS-AN，id 2132283859067236354）

| # | 动作 | 结果 |
|---|------|------|
| 1 | 初始视图 | 额度 0 → `usageRate`/`available` 为 null，敞口 360.00（3 笔应收），标「不控」 |
| 2 | 设额度 1000 / BLOCK / 阈值 0 | 成功，`available=640` |
| 3 | 预检 amount=500 | `OK`，「额度内：可用 ¥640.00」 |
| 4 | 预检 amount=700 | `BLOCK`，「额度 ¥1000.00、已占用 ¥360.00、本单 ¥700.00、超出 ¥60.00」 |
| 5 | `SO20261222-001`（10×60=600）提交 + 审核 | 通过，敞口 960 |
| 6 | `SO20261222-002`（10×70=700）提交 | **30005**，已占用 960 / 本单 700 / 超出 660，单仍 DRAFT |
| 7 | `SD20261222-001` 出库 10 件审核 | 通过（出库不加本单），应收 `YS20261222-001` 600 生成 |
| 8 | 额度调到 2000，`SO20261222-003`（10×10）提交+审核 | 通过，敞口 1060 |
| 9 | 额度调回 1000，`SD20261222-002` 出库审核 | **30005**「额度 ¥1000.00、已占用 ¥1060.00、本单 ¥0.00、超出 ¥60.00」；库存合计 242 未变、该行 `delivered_qty` 仍 0 |
| 10 | 造逾期应收 500（到期 −40 天），阈值 30 | **30005**「1 笔逾期应收、逾期金额 ¥500.00、最长逾期 40 天，已达阻断阈值 30 天」 |
| 11 | 阈值改 0 + 额度改 0，再下单 | 通过（逾期不拦、额度不控），`SO20261222-005` 提交成功 |
| 12 | 视图与明细 | 敞口 1560（960 应收 + 100 未交 + 500 逾期应收）；明细 5 笔应收（逾期 40 天那笔标红）+ 1 张未交订单（剩余 100 / 1 行） |

### 12.3 交付中发现的真问题（含口径推翻）

1. **「退货释放额度」在最初口径下不成立**（编码阶段推翻，见 §5③）：原设计照 M44 `allowableToDeliver` 让信用侧也认 `returned_qty`，结果是退货后「应收降 40、订单余量回升 40」，合计不变 = 额度没释放。改为信用侧 `remaining = quantity − delivered_qty`（不认 returned）后，退货让交易真实缩水、额度真实释放；已删 `SalesDeliveryItemMapper.sumReturnedByOrderItems` 与 `OrderItemReturnedQty`。**同一字段在「履行口径」与「金额风险口径」下必须分开算**，这是本轮最值得记的一条（已写入 AGENTS.md 坑 54）。
2. **预检接口权限一度只给 `sales:credit`**：订单页用户是 `sales:order`，画不出额度条（403）。放宽为 `hasAnyAuthority('sales:credit','sales:order','sales:delivery')` —— 预检是只读，跟着业务页走。
3. **信用视图列宽总和超容器**：初版 10 列定宽合计约 1580px，「逾期金额」「超限处理」被 fixed 操作列盖住（坑 43 同类）。把「逾期天数 + 逾期金额」合成一列后定宽 955px，全部落在可视区内。
4. **额度 0 + 阈值 0 时下单仍被拒是正确行为**：步骤 11 第一次跑时额度已占 1560，先被额度规则拦（不是逾期规则漏了）。写文档时特意区分，避免后来人误判。

### 12.4 测试结果

`CreditLimitTest` **15 例全绿**（37.5s，真实 PostgreSQL 18 / Testcontainers）。覆盖：额度 0 不控、WARN 超限放行、BLOCK 拒绝且状态不动、额度刚好够、审批前额度被调低（停在 SUBMITTED）、已审核订单占额度、出库不双算、出库前额度被调低（库存与已发数量都不动）、已核销应收释放敞口、部分核销按净额、退货释放额度、逾期命中、阈值 0 不拦、视图汇总与两个筛选、额度接口校验。

定向回归（因 `SalesOrderService`/`SalesDeliveryService`/`FinReceivableMapper` 被改）：`SalesPromiseWriteTest` 13 + `SalesPromiseAttainmentTest` 14 + `SalesReturnTest` 17 + `CreditNoteTest` 13 = **57 例全绿**。全仓规模 **51 类 / 433 例**。

### 12.5 浏览器回归（`yichen-drama/e2e/m47-check.mjs`）

**32 项全通过**：侧栏折叠分组下「客户信用」入口（坑 49 三处齐改的验证点）、视图 8 个列头、只看超限过滤、明细抽屉三段、改额度写库后列表刷新为 ¥3,000.00 / 52.0%、订单页信用条两态（额度充足绿 → 超限红并带四个数）、客户页两列表头与两个表单字段、超限处理下拉两项；全程 `code≠0` 接口 0 条、`pageerror` 0 条。

截图：`docs/images/m47-credit-list.png`（视图）、`docs/images/m47-detail.png`（明细抽屉）、`docs/images/m47-order-bar.png`（订单页超限红条）。
