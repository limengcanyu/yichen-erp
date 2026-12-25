# 应收按业务员看（客户归属 / 订单签单人 / 应收快照 / 账龄分组）

> M84 · 迁移 V80 · 2026-12-25
> 对标：SAP `KNVV`（客户销售视图：销售办公室/销售组/销售员）+ `VBAK-ERNAM`（订单创建人）+ `FBL5N` 销售员筛选；
> Oracle AR `RA_CUSTOMER_TRX.SALESREP_ID`（销售员在交易上快照）；
> 用友「客户档案-业务员 / 应收账龄分析（按业务员）」；金蝶「客户-销售员 / 应收账龄表」；Odoo `res.partner.user_id` + `sale.order.user_id`。

## 1. 问题

老板每周会问一句：「张三手上还有多少钱没收回来？」系统现在答不出来。

**根因不是报表不够，是数据里没有「业务员」这个概念**：

- `base_customer` 没有归属人（V3 建表至今 23 列，一列都没有）
- `sales_order` / `sales_delivery` 没有签单人（V7 建表至今）
- `fin_receivable` 没有责任人（V12 建表至今）

真机核对（2026-12-25）：三张表 `\d` 全查一遍，`salesman` / `sales_rep` / `seller` 零命中。所以现在只能按客户看（M50 账龄），不能说「这个客户归谁」「这笔钱谁去催」。

M83 的往来对账单是**给客户看的**，抬头只能是客户方联系人；「我方谁负责这个客户」是**内部信息**，两者不能混。

## 2. 目标与非目标

### 目标

1. 客户档案记「归属业务员」（默认值，用于新单带出）。
2. 销售订单记「签单人」（这一单实际是谁做的）。
3. 应收单在生成时**快照**业务员，账龄可按业务员分组。
4. 现有「应收应付账龄」页加一个「分组」切换：按往来单位 / 按业务员。**不新建页面、不新增菜单**。
5. 历史数据如实归入「未分派」，不猜、不回填。

### 非目标（明确不做）

| 不做 | 为什么 |
|---|---|
| 新建 `base_salesman` 业务员主数据表 | 见 D1 |
| 应付侧加「采购员」维度 | 采购归口通常是部门而不是个人；且这一轮只解决应收。`groupBy=SALESMAN` 传 `PAYABLE` 直接 `10001` |
| 催收记录 / 承诺还款日 / 跟进提醒 | 独立组件（M85）。本轮只回答「谁欠多少」，不做「催了几次」 |
| 业务员业绩考核 / 提成 / 目标 | 那是绩效模块，且要先有「业绩口径」（发货算还是收款算），不在 ERP 核心流程内 |
| 在对账单（M83）抬头显示我方业务员 | 对账单是给客户的文件，不该暴露内部人员姓名 |
| 给客户换业务员时把历史应收一起转过去 | 见 D4 |
| 把业务员从「某人」清空成「未分派」 | 语义不成立（谁签的单是已经发生的事实）。前端业务员下拉**不设 `clearable`**；客户归属下拉可以清（它是默认值） |
| 把**已归属**的应收从 A 改到 B（分错了要改） | 见 D15：只允许 `null → 某人`。真要 A→B 得作废重开，或后续做「归属变更留痕」（要新表，本轮不做） |
| 解析 `remark` 或历史单据回填 `salesman_id` | 坑 151：猜错比不猜更坏 |
| 按业务员做权限隔离（只看自己名下的客户） | 这是数据权限范畴，与 `sys_role` 的行级权限不是一回事，需单独设计 |
| 审批流 / 审批人改签单人 | 订单审批已在 M30，签单人是事实字段，不走审批 |

## 3. 关键决策

### D1 业务员复用 `sys_user`，不建独立主数据表

**决策**：`salesman_id` 指向 `sys_user.id`；**不加外键约束**；允许指向已停用（`status=DISABLED`）或已逻辑删除的用户。

**为什么**：

- 中小企业的销售员通常就是系统用户（要登录看自己的账、要自己开单）。建独立主数据表会立刻出现「同一人两份档案」的同步问题——`sys_user` 里改了名字，`base_salesman` 里还是旧名。
- 大企业里销售员是独立编制（SAP `KNVV-VKBUR` 销售办公室是独立组织单元），但那是「一个人可以有多个销售身份、跨公司代码」的场景，中小离散制造不存在。
- **不加外键**：`sys_user` 在多租户下由拦截器拼 `tenant_id`；且用户被物理清理时不能连带业务数据报错。姓名查不到时前端回退显示 id（与 M50 账龄、M83 对账单同款兜底）。

**已否决的方案**：`base_salesman(id, code, name, user_id, ...)`。否决理由与用户已否决的「付款条件/资产类别主数据表」同源：**能复用的主数据不要另立一份**。

### D2 三处字段，各有各的语义，缺一不可

| 表 | 字段 | 语义 | 谁维护 |
|---|---|---|---|
| `base_customer` | `salesman_id` | **当前归属**：这个客户以后归谁 | 客户档案页 |
| `sales_order` | `salesman_id` | **签单人**：这一单实际是谁做的 | 订单建单/改单 |
| `fin_receivable` | `salesman_id` | **应收责任人快照**：这笔钱归谁催 | 系统自动，从 D3 取 |

三者不冗余，回答三个不同问题：

- 客户归属 → 「我新开一单，默认填谁」
- 订单签单人 → 「这单谁签的」（可以不是客户归属人，比如代签、区域调整）
- 应收快照 → 「这笔应收算谁的」（**报表唯一口径**）

`sales_delivery` **不加**：出库单从订单继承，一张出库单一定有来源订单或直接出库（补发/样品），后者没有签单人概念。

**为什么不用现成的 `created_by` 代替 `sales_order.salesman_id`**：`created_by` 是「谁在系统里录的这张单」，中小企业里内勤代录单是常态，录单人和签单人经常不是一个人；而且 `created_by` 是审计字段，任何业务判断都不该压在它上面（它将来会被审计规范改写）。

### D3 应收快照的取值优先级：订单 → 客户 → 空

```
salesmanId = 销售订单.salesman_id
          ?? 客户.salesman_id
          ?? null（未分派）
```

第一级「订单」管代签与区域调整，第二级「客户」管「老板直接开的单没填签单人」，第三级容忍「客户也没维护归属」。

**取快照的时机是应收生成那一刻**（`SalesDeliveryService.markApproved` 里调 `ensureReceivable` 之前），与 `dueDate`（账期天数）同一层。

补充一条容易漏的：**前端建单时默认带出客户归属，等于建单那一刻就把「客户归属」固化成「订单签单人」**。之后客户改归属，这张在途订单的签单人不跟着变——订单是对客户的承诺，「当时约定谁做」不该被主数据变更改写。这与 D4 同一条道理。

### D4 报表按快照归集，**不按客户当前归属**

这是本设计最重要的一条。

**反例**：张三 6 月做了 A 客户一单 10 万，7 月 A 客户划给李四。如果按「客户当前归属」算：

- 查 6 月账龄 → 这 10 万记到李四名下（**6 月李四还没接手**）
- 7 月李四催回来 10 万，收款算谁的业绩？系统说「6 月那笔是李四的」，但那笔业务跟李四毫无关系
- 张三的账上凭空少了 10 万，他去找财务理论时系统帮不了他

按快照归集则：6 月那笔永远归张三，7 月的收款冲减的也是「张三名下那笔」——**责任与事实一致**。

这条与坑 151（原地改小不可重建）、152（发生额不是时点余额）、154（历史事实不被当前值覆盖）是同一族的规矩：**已经发生的事实不能因为主数据变了就改归属**。

### D5 `groupBy=SALESMAN` 只对 `RECEIVABLE` 有效

传 `PAYABLE` → `10001 应付账龄暂不支持按业务员分组`。不静默降级成按单位（静默降级会让用户以为「采购员维度也能看」）。

### D6 历史数据归「未分派」，不回填

V80 之前的所有应收 `salesman_id` 为 `null`。账龄按业务员时单列一行：

- 行标识 `salesmanId = null`
- 显示名「**未分派（历史单）**」
- **排序永远排最后**——它不是一个业务员，是「还没人认领」
- 页面在该行有金额时给一条提示：「未分派金额 X 元，来自 V80 之前生成的应收；如需归属，请在应收台账逐单补录业务员」（补录入口本轮不做，只提示）

### D7 新端点 `/reports/aging/by-salesman`，不改现有 `/reports/aging`

现有 `AgingSummary`（`rows` 是 `AgingPartnerRow`）已被 `ArapAgingTest` 13 例、M83 对账单交叉核对、前端账龄表三处锁住。若在同一个 DTO 里加 `salesmanRows`，`rows` 与 `salesmanRows` 会互斥为空，**一个容器两种形状**（坑 153 的教训）。

新增独立端点与 DTO `AgingSalesmanSummary`，**复用** `AgeBucket`、`AgingTotal`、`normalizeAsOf/normalizeBasis/loadSettledMap` 等既有实现，保证「分档边界」「核销时点重放」两份口径完全同源。

**与坑 62（两套账龄表给出两个数字）的区别**：那是两张**页面**、两套**口径**。这里是**同一个页面、同一个 tab、同一批未结数据**，只换分组维度，且用交叉护栏锁死 `Σ 按单位 = Σ 按业务员`（T3）。数字对不上就是 bug，不是「两种视角」。

### D8 前端加「分组」切换，不新建页面

`views/report/Analysis.vue` 的账龄 tab 工具栏加一个 `el-radio-group`：

- 按往来单位（默认，调 `/reports/aging`）
- 按业务员（调 `/reports/aging/by-salesman`，且 `type` 锁死 `RECEIVABLE`、`应付账龄` 按钮置灰）

不新增菜单、不新增权限码（复用 `report:analysis`），避开坑 49 的「三处同批」。

### D9 订单改签单人：跟随现有改单规则，额外加「有出库就拒绝」

**不新开改单通道、不动状态机**。`SalesOrderService.update` 现在的守卫是「只有 `DRAFT` / `REJECTED` 才能改」——签单人跟着这条规则走。在此之上再加一条：

- 该订单**没有未删的出库单**（`sales_delivery WHERE order_id = ? AND deleted = FALSE` 为空）→ 允许改
- 有出库单 → `30002 该订单已出库，应收已按原签单人记档，不能再改`

为什么加这条：应收快照在出库审核时定格，改订单会让「订单说李四、应收记张三」两处打架。而**判据必须是「有没有出库」而不是订单状态**——`APPROVED` 只是审批过了、还没发货就没产生应收，此时若因业务调整要换签单人（驳回→改→重提，现有流程已支持）是合理的。

**已提交/已审批的订单要改签单人**：走现有治理动作用「驳回 → 改 → 重新提交」，不为签单人开特例通道。

### D10 客户归属业务员随时可改

它是「当前归属」，只影响以后新单的默认值，不碰任何历史数据。所以无守卫。

### D11 业务员下拉：新增轻量用户选项接口

`GET /api/v1/system/users/options?keyword=&includeDisabled=false`

- 返回 `[{id, username, realName, status}]`，上限 200 条
- **密码字段必须不出现**（坑 6：任何查询返回前把 password 置 null；options 直接不查该列）
- 默认只返回 `ENABLED`；`includeDisabled=true` 时含停用（用于历史单改签单人时选到已停用的人）
- 关键字匹配 `username` 或 `real_name`

权限：`system:user:list` 太重（那是管理用户）。新接口只用于下拉，挂 `report:analysis` 会串味。**决策：不加权限码**，任何登录用户可调（它只泄露姓名，不泄露角色与密码），与 `SysOrgController./all` 同级处理。

### D12 上限与截断

业务员行 ≤ 200（中小企业到不了），超了截断 + `truncated=true`，**合计仍按全量算**（合计回答「一共欠多少」，不能因截断变小——坑 41/64 的判据：这个合计要跟账龄表对账，所以必须全量）。

### D13 「未分派」不编假 id

用 `null` 表达，不用 `0` 或 `-1`。假 id 会与真用户 id 撞（雪花 id 是正数但语义上 `0` 是合法 bigint），且前端无法区分「查不到姓名」与「未分派」。

### D14 展示字段一律回填、不落库

`salesmanName` 不存任何表，查询时批量 join `sys_user`。出口清单（坑 58：一个都不能漏）：

1. 销售订单列表 `page`（列显示）
2. 销售订单详情 `detail`（抽屉显示）
3. 应收台账列表 `/finance/receivables`（列显示）
4. 账龄按业务员（行显示）
5. 客户档案列表/详情（列 + 表单回显）

**对账单（M83）不回填业务员**——非目标，见 §2。

### D15 逐单补录应收业务员（本轮只给接口，不给页面）

历史 3000 条应收要在页面上一条条点，工作量太大且容易错。本轮：

- 提供 `PUT /api/v1/finance/receivables/{id}/salesman`（body `{salesmanId}`）——把某一单的 `salesman_id` 从空改成某人（**只允许 `null → 某人`，不允许 `A → B`**）
- 只允许改 `salesman_id IS NULL` 的行：已经有快照的不许改，否则 D4 的「事实不变」就破了
- **本轮不给页面入口**（在应收台账一条条点几百张单不现实，做了也没人用），只给接口：需要批量归属时用脚本调（`/tmp` 造数脚本已具备这个能力），或后续做 Excel 导入时复用它。页面上只做「未分派金额 X 元」的提示条，不引导用户去点。

「只允许 null → 某人」的守卫很重要：如果允许改已有快照，那任何人都能事后把张三的账改到李四头上，报表彻底失去意义。

## 4. 数据模型（V80）

**零新增表、零新增权限、零新增菜单。**

```sql
-- 1. 客户档案：当前归属业务员（默认值）
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS salesman_id BIGINT;
COMMENT ON COLUMN base_customer.salesman_id IS
    '归属业务员（sys_user.id）。只用于新单默认带出，不代表历史应收的归属（M84 D2）';

-- 2. 销售订单：签单人
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS salesman_id BIGINT;
COMMENT ON COLUMN sales_order.salesman_id IS
    '签单人（sys_user.id）。应收生成时优先取它做快照（M84 D3）';

-- 3. 应收单：责任人快照（报表唯一口径）
ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS salesman_id BIGINT;
COMMENT ON COLUMN fin_receivable.salesman_id IS
    '业务员快照（sys_user.id），生成应收那一刻定格。报表按它归集，客户改归属不影响历史（M84 D4）。'
    'V80 之前的历史行为 NULL = 未分派';

-- 4. 索引
CREATE INDEX IF NOT EXISTS idx_base_customer_salesman
    ON base_customer (tenant_id, salesman_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_sales_order_salesman
    ON sales_order (salesman_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_receivable_salesman
    ON fin_receivable (tenant_id, salesman_id) WHERE deleted = FALSE;
```

**为什么 `fin_receivable` 要单独索引**：按业务员分组的账龄是「先按 `salesman_id` 聚合、再逐单算未结」，与按单位查走的是不同索引路径；不建索引在几十万行时是全表扫。

**不加 `salesman_name` 冗余列**：D14。姓名会变（改人社、离职），冗余列必然过期。

## 5. 接口与 DTO

### 5.1 `GET /api/v1/reports/aging/by-salesman`

参数：`type`（只接受 `RECEIVABLE`）、`asOf`、`basis`（`BIZ_DATE` / `DUE_DATE`）、`minOutstanding`、`onlyOverdue`、`keyword`（按业务员姓名/账号过滤）

```java
AgingSalesmanSummary {
    LocalDate asOf;
    String basis;
    String type;             // 恒 RECEIVABLE
    List<AgingSalesmanRow> rows;   // 未结合计降序 → 最长逾期降序 → 业务员名升序 → 未分派最后
    AgingSalesmanTotal total;      // 不用 M50 的 AgingTotal，见下
    boolean truncated;
}

AgingSalesmanRow {
    Long salesmanId;         // null = 未分派
    String salesmanName;     // "未分派（历史单）" / real_name 或 username
    String salesmanStatus;   // ENABLED / DISABLED / null（未分派）
    BigDecimal outstanding, overdueAmount, bucket0To30, bucket31To60, bucket61To90, bucketOver90;
    int openCount;           // 未结单据数
    int maxOverdueDays;
}
```

合计**不复用 M50 的 `AgingTotal`，新建 `AgingSalesmanTotal`**：

```java
AgingSalesmanTotal {
    BigDecimal outstanding, overdueAmount, bucket0To30, bucket31To60, bucket61To90, bucketOver90;
    int openCount;
    int salesmanCount;   // 业务员数（不含未分派）
}
```

为什么新建而不是复用：`AgingTotal` 的第 8 个字段是 `int partnerCount`（**基本类型，填不了 null**），按业务员时它只剩两个选择——塞进「业务员数」或填 0。前者是字段名骗人（坑 153：字段名不能带只有一侧才成立的语义），后者是假数字（坑 45/60：没有意义的数不要给 0）。改 `int` 成 `Integer` 又会动一个已被 `ArapAgingTest` 13 例、M83 对账单交叉核对、前端账龄表三处依赖的类。

**结论**：新建一个 8 字段的 DTO（10 行代码）比动一个被三处锁住的类安全。`bucket()` / `sum()` 这些计算逻辑仍然共用同一份静态工具方法，不复制口径。

### 5.2 `GET /api/v1/system/users/options`

```java
[{ "id": 1, "username": "admin", "realName": "系统管理员", "status": "ENABLED" }]
```
上限 200，无分页。`keyword` 匹配 `username` / `real_name`（`ILIKE`，必须带 `jdbcType=VARCHAR`，坑 123）。

### 5.3 `PUT /api/v1/finance/receivables/{id}/salesman`

body `{"salesmanId": 1}`，权限 `fin:receivable`（复用应收台账的码，不新增）。守卫：

- 该应收不存在或已删 → `10004`
- 该应收 `salesman_id` 已非空 → `30002 该应收已归属业务员，不能改（只允许补录未分派的历史单）`
- `salesmanId` 对应用户不存在 → `10001 指定的业务员不存在`

### 5.4 既有接口的字段扩展

- `GET /api/v1/sales/orders`（列表）与 `/{id}`（详情）：响应加 `salesmanId` + `salesmanName`
- 建单/改单 body 加 `salesmanId`（可选；为空时：新建取客户归属，改单表示清空？**不，为空表示「不改」**，清空走显式 `salesmanId=0`？）
  → **决策**：`salesmanId` 为 `null` = 不设置/不改；要清空传 `-1`？太丑。
  → 改为：**建单时 `null` 走客户归属兜底；改单时空值不改（坑 16：`updateById` 跳 null 正好符合语义）**。清空业务员这个操作本轮不支持（业务单据上「谁签的单」不该被清空）。
- `GET /api/v1/finance/receivables`：响应加 `salesmanId` + `salesmanName`
- `GET /api/v1/base/customers`：响应加 `salesmanId` + `salesmanName`
  - 该接口直接返回 `BaseCustomer` 实体，`salesmanId` 加列后自动透出；`salesmanName` 用 `@TableField(exist = false)` 挂展示字段并在 `list` 里批量回填（坑 58）。`update` 收到该字段不会写库（`exist = false` 天然不参与 SQL）

## 6. 算法

### 6.1 应收生成时取快照（1 处改动）

`SalesDeliveryService.markApproved` 生成应收前：

```
Long salesmanId = 订单.salesman_id ?? 客户.salesman_id ?? null;
arReq.setSalesmanId(salesmanId);
```

订单/客户都查不到时取 null，**不抛异常**（坑 65：风控/归属类取数查不到要放行 + 留痕，不能把出库业务拦死）。

`ArapCreateRequest` 加 `salesmanId` 字段；`ArapService.ensureReceivable` 写入 `FinReceivable.salesmanId`。

### 6.2 按业务员分组（复用 M50 的取数，只换聚合键）

```
lines = loadOpenLines(RECEIVABLE, asOf, ...)   // 现有方法，返回 OpenLine
// OpenLine 加 salesmanId 字段
for l in lines:
    key = l.salesmanId            // 允许 null
    row = agg.computeIfAbsent(key, AgingSalesmanRow::new)
    bucket(row, ageDays(basis, l, asOf), overdueDays(l.dueDate, asOf), l.outstanding)
rows = 排序（未分派最后）
fillSalesmanNames(rows)           // 批量查 sys_user，查不到回退 id
total = sum(rows)                 // 全量，截断前算
```

**`loadOpenLines` 要改吗**：它现在 `SELECT` 应收行时没取 `salesman_id`。加一个字段进 `OpenLine` record 与 SQL（`AgingMapper` 或 `@Select`）——这是同一个取数口，**按单位分组时该字段不参与聚合，不影响 M50 任何断言**。

**`keyword` 的实现与按单位不同**：按单位走 `PartnerDirectory.search`（远程搜往来单位）；按业务员要在 `sys_user` 里搜 `username`/`real_name`（`ILIKE` + `jdbcType=VARCHAR`，坑 123），拿到 `salesmanIds` 后在内存里过滤行。两者不能共用那一段代码。

**这条是关键复用**：两套分组必须共用「未结金额」的算法（`amount − settledAt` + `fallbackDate`），否则会出现「按单位 100 / 按业务员 102」这种两边都对不上的鬼数。

### 6.3 交叉护栏（不写在业务代码里，写在测试里）

`Σ(按单位各行 outstanding) == Σ(按业务员各行 outstanding)`，同 asOf 同 basis。这不是运行时校验（每次查都跑两遍太贵），而是 T3 的断言 + 真机手工核对。

## 7. 错误码

| 场景 | 码 | 文案 |
|---|---|---|
| `groupBy=SALESMAN` + `type=PAYABLE` | `10001` | 应付账龄暂不支持按业务员分组 |
| 补录业务员时该用户不存在 | `10001` | 指定的业务员不存在 |
| 补录业务员时该应收已归属 | `30002` | 该应收已归属业务员，不能改（只允许补录未分派的历史单） |
| 补录业务员时应收不存在 | `10004` | 应收单不存在 |
| 订单改签单人但已出库 | `30002` | 该订单已出库，应收已按原签单人记档，不能再改 |
| 订单改签单人时该用户不存在 | `10001` | 指定的业务员不存在 |

## 8. 测试清单

**`SalesmanAgingTest`（finance + sales，约 16 例）**

| # | 用例 | 断言 |
|---|---|---|
| T1 | 客户归属 + 订单未指定 + 出库生成应收 | `fin_receivable.salesman_id` = 客户归属 |
| T2 | 订单指定了与客户不同的业务员 | 应收取**订单**的 |
| T3 | **交叉护栏**：同一 asOf/basis，按单位 Σ = 按业务员 Σ | 两者 `compareTo == 0` |
| T4 | 分散到两个业务员 + 一笔未分派 | 3 行，未分派排最后，`total.outstanding` 是三者之和 |
| T5 | 客户改归属后查历史账龄 | 历史应收仍归原业务员（D4 核心） |
| T6 | 订单有出库后再改签单人 | `30002`，原值不变 |
| T7 | 订单无出库（DRAFT/APPROVED 都测）改签单人 | 成功，且后续出库生成的应收用新签单人 |
| T8 | 补录未分派应收的业务员 | 成功，按业务员分组里出现该行、未分派金额减少 |
| T9 | 补录已有快照的应收 | `30002` |
| T10 | 补录时用户不存在 | `10001` |
| T11 | `type=PAYABLE` 调 by-salesman | `10001` |
| T12 | 账龄基准 `DUE_DATE` 与 `BIZ_DATE` 分档不同 | 两口径各自正确（复用 M50 的 `AgeBucket` 边界 30/31/60/61/90/91） |
| T13 | `onlyOverdue` / `minOutstanding` 过滤 | 被滤掉的行不进合计（与 M50 口径⑧一致） |
| T14 | 业务员已停用 | 行仍显示姓名 + `status=DISABLED`，金额照算 |
| T15 | 业务员被逻辑删除 | 姓名回退显示 id，不 500 |
| T16 | 201 个业务员 | 200 行 + `truncated=true`，`total` 仍全量 |
| T17 | **未分派桶独立验证** | 按业务员结果里 `salesmanId=null` 那一行的 `outstanding`，与直接 SQL 查 `salesman_id IS NULL AND status <> 'SETTLED'` 的 `Σ(amount − settled_amount)` 相等（不靠 T3 的同源关系自证） |
| T18 | 已结清的应收补录业务员 | 允许（不判状态），补录后不进账龄（`status=SETTLED` 本来就不在未结里），不报错 |

**必跑回归**：`ArapAgingTest`（13）、`ArapStatementTest`（19，M83 交叉核对依赖账龄）、`SalesDeliveryTest`、`SalesOrderTest`、`CustomerTest`、`CreditLimitTest`（15）、`PaymentTermTest`（8）——共约 7 类。

## 9. 前端

1. `views/base/Customer.vue`：表单加「归属业务员」（`el-select` + 用户 options，远程搜索，可清空）；列表加「业务员」列。
2. `views/sales/Order.vue`：建单/改单加「业务员」，**默认带出客户归属**（选了客户后自动填，用户可改）；列表加「签单人」列；详情回显。
3. `views/finance/Receivable.vue`（应收台账）：列表加「业务员」列，未分派显示灰色「未分派」。
4. `views/report/Analysis.vue` 账龄 tab：加「分组」radio（往来单位 / 业务员）；选业务员时 `type` 锁 `RECEIVABLE`、应付按钮置灰、表格列换成业务员（未分派行加底色）；`truncated` 给提示条。
5. `api/`：`system.ts` 加 `userOptions`；`report.ts` 加 `agingBySalesman`；`finance.ts` 加 `updateReceivableSalesman`；`sales.ts`/`base.ts` 的 interface 加字段。

**打印/导出**：本轮不做。

## 10. 真机验收锚点（开发完成后按此核对）

1. **库结构**：`\d base_customer` / `\d sales_order` / `\d fin_receivable` 各出现 `salesman_id`；3 个索引在位；`SELECT count(*) FROM fin_receivable WHERE salesman_id IS NOT NULL` 在造数前恒为 0（历史全是未分派）。
2. **快照链路**：给客户 A 设归属张三 → 张三做一单出库 → 该应收 `salesman_id = 张三`；另一单在订单上指定李四 → 该应收 `salesman_id = 李四`。
3. **归属不回溯**：把客户 A 的归属改成李四 → 查账龄（按业务员）→ 上面两笔仍分别在张三、李四名下；未分派行金额不变。
4. **交叉护栏**：同一 `asOf` / `basis` 下，`/reports/aging?...` 的 `total.outstanding` 与 `/reports/aging/by-salesman?...` 的 `total.outstanding` 相等（真机数字必须逐分相等）。
5. **未分派桶**：`by-salesman` 里 `salesmanId=null` 那行的金额 = `SELECT SUM(amount - COALESCE(settled_amount,0)) FROM fin_receivable WHERE deleted=FALSE AND status <> 'SETTLED' AND salesman_id IS NULL`。
6. **停用用户**：把某业务员置 `DISABLED` → 该行仍显示姓名、`salesmanStatus=DISABLED`、金额照算。
7. **订单守卫**：已出库订单改签单人 → `30002`；未出库的 `APPROVED` 订单（先驳回）改签单人 → 成功。
8. **补录守卫**：未分派应收补录成功；已归属应收补录 → `30002`。
9. **对账单不受影响**（M83 回归）：抬头不出现业务员姓名；`diff=0`、`openTotal` 与账龄仍相等。

## 11. 交付记录

### 11.1 实现与设计的偏差（4 处，均已落地）

| # | 设计原稿 | 实际实现 | 原因 |
|---|---------|---------|------|
| 1 | `sales_order` 索引 `(salesman_id) WHERE deleted=FALSE` | `(tenant_id, salesman_id) WHERE deleted=FALSE` | 多租户表按业务员查必须带租户，与 `idx_fin_receivable_salesman` 对齐 |
| 2 | 客户归属业务员「可清空」 | **不支持清空**（null = 不改） | 清空后客户没有默认签单人，但历史应收仍挂在人头上，语义上「没有归属」与「我不改」无法区分；`BaseList` 下拉为此加了 `clearable: false` 能力 |
| 3 | `by-salesman` 接口 `type` 参数透传 | 显式校验，非 `RECEIVABLE` 抛 `10001 应付账龄暂不支持按业务员分组` | 静默返回应收数据是最糟结果——用户以为在看应付 |
| 4 | `assertNoDelivery` 作为「已出库不许改签单人」的主守卫 | 保留为**防御性冗余**：当前不可达 | 改单守卫要求 `DRAFT/REJECTED`，而订单有出库单必先 `APPROVED`、`reopen` 只接受 `REJECTED`，两者不可能同时成立。真机锚点 7 实际由状态守卫拦下（同样是 `30002`）。将来若放开「已审批可改单」，这条守卫才生效 |

### 11.2 文件清单

**迁移**：`V80__salesman_aging.sql`（三表加 `salesman_id` + 三个部分索引，零新增表/权限/菜单）

**common**：`spi/UserDisplayPort.java`（`+load(Collection)`、`+searchIds(keyword, limit)`、`+record UserRef`）

**system**：`UserDisplayPortImpl`、`SysUserService(+Impl).userOptions`、`SysUserController#options`、`dto/UserOptionView`

**finance**：`AgingService`（`OpenLine.salesmanId` / `bucketIndex` / `bySalesman` / `fillSalesmanNames` / `UNSET_SALESMAN_NAME`）、`ArapService`（`fillSalesmanNames`、`assignSalesman`）、`FinReceivable`、`ArapCreateRequest`、`ArapController`、`dto/{AgingSalesmanRow,AgingSalesmanTotal,AgingSalesmanSummary,AssignSalesmanRequest}`

**base**：`BaseCustomer`（`salesmanId` + `@TableField(exist=false) salesmanName`）、`BaseCustomerController`

**sales**：`SalesOrder`、`SalesOrderRequest`、`SalesOrderService`（`resolveSalesmanId` / `assertNoDelivery` / `fillSalesmanNames`）、`SalesDeliveryService`

**report**：`AnalysisService.agingBySalesman`、`AnalysisController#/aging/by-salesman`

**前端**：`api/{base,sales,finance,report,user}.ts`、`views/base/BaseList.vue`（`formFields.clearable`）、`views/base/Customer.vue`、`views/sales/SalesOrder.vue`、`views/finance/Receivable.vue`、`views/report/Analysis.vue`

**测试与回归**：`SalesmanAgingTest`（18 例）、`e2e/m84-salesman-aging.mjs`（20 项断言）

### 11.3 验收证据

**单元/集成测试**：`SalesmanAgingTest` 18/18 绿；必跑回归 10 类 98 例全绿（`ArapAgingTest` 13 / `ArapStatementTest` 19 / `CreditLimitTest` 15 / `PaymentTermTest` 9 / `ZeroPriceDeliveryTest` 2 / `SalesReturnTest` 17 / `ReopenOrderIntegrationTest` 4 / `SalesOrderDeliveryDateTest` 3 / `SalesPromiseAttainmentTest` 14 / `UserManagementIntegrationTest` 2）。

**真机验收（22 项全 PASS，Flyway v79 → v80）**

| 锚点 | 结果 |
|------|------|
| 1 三表 `salesman_id` + 三索引 | 通过；造数前 `salesman_id IS NOT NULL` 为 0 笔（历史全未分派） |
| 2 快照链路 | 客户归属张三 → 出库 → `YS20261225-002` = 张三；订单指定李四 → `YS20261225-003` = 李四 |
| 3 归属不回溯 | 客户改归属李四后，两笔应收各自不变 |
| 4 交叉护栏 | `/reports/aging` = `/reports/aging/by-salesman` = **2450.00**（逐分相等）；行合计 = 总计 |
| 5 未分派桶 | API 2318.00 = SQL `SUM(amount − settled)` 2318.00 |
| 6 停用用户 | 李四置 DISABLED 后仍显示姓名 + `salesmanStatus=DISABLED`，金额照算 |
| 7 订单守卫 | 已出库订单改签单人 → `30002`（状态守卫）；草稿单改签单人 → 成功且落库 |
| 8 补录守卫 | 未分派补录成功；已归属再补录 → `30002` |
| 9 对账单不受影响 | 客户 A 12-01~12-25 `diff=0`，`openTotal` 282 = 账龄行合计；抬头无业务员字段 |

**浏览器回归** `e2e/m84-salesman-aging.mjs` **20 OK / 0 FAIL**，5 张截图。关键读数：账龄按业务员 → 李四 86 / 张三 66 / 未分派 2,298，合计 2,450 与按往来单位一致；第三张卡从「4 家」变「2 人」；按业务员时「应付账龄」按钮禁用。

### 11.4 真机验收抓到的一个真 bug（已修）

前端最初把业务员下拉的 `value` 写成 `Number(u.id)`。雪花 id 是 19 位（`2128696275250446337`），超过 JS 安全整数 `2^53`，`Number()` 之后变成 `2128696275250446300` —— **界面上选的是张三，传给后端的是一个不存在的用户 id**。修复：下拉 `value` 全程保持字符串（后端 Long 字段能直接吃 JSON 字符串），`BaseData.salesmanId` / `SalesOrder.salesmanId` / `AgingSalesmanRow.salesmanId` 类型改为 `number | string`。已记入 `AGENTS.md` 坑 155。

同批修的两处视觉问题：未分派行姓名已是「未分派（历史单）」却还多挂一个「未分派」tag（去掉）；`Analysis.vue` 的 `.toolbar` 在三个 tab 下各有一份，回归脚本需 `.first()` 定位。

### 11.5 已知缺口

- 应付侧没有「采购员」维度，`by-salesman` 只服务应收（`type` 显式校验）。
- 历史应收（M84 之前）全归「未分派」，只能靠 `PUT /finance/receivables/{id}/salesman` 逐条补录，无批量工具。
- 客户换归属不会移动历史应收（有意为之，D4）；「把已归属应收从 A 改到 B」不支持。
- 无业务员业绩考核/提成/目标，无催收记录（留给 M85）。
