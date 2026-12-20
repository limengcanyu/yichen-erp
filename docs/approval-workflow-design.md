# M30 单据审批流设计（自研轻量审批链）

> 版本：v1（2026-12-20）
> 状态：**待确认**
> 目标模块：`yichen-erp-workflow`（当前空壳）+ 9 类单据接入 + 审批规则页 + 待办箱

---

## 1. 背景

`yichen-erp-workflow` 从项目建立至今是空壳，`AGENTS.md` 里唯一一个模块级空缺。现状是：**审批＝一个权限开关**。

```
Controller: @PreAuthorize("hasAuthority('purchase:order:audit')")
Service:    approve(id) { transition(order, "SUBMITTED", "APPROVED"); setAuditorId(...); }
```

有 `xxx:audit` 权限的人点一下就通过，没有"谁先审、谁再审"，没有审批意见，没有待办箱，不知道"这张单卡在谁那儿"。采购申请、采购订单、采购入库、销售订单、销售出库、盘点、调拨、状态转移、发票，九类单据全是这样。

对标：SAP 的 release strategy（审批策略 = 单据类型 + 条件，若干 release code 逐级释放）、Odoo 的 approval（按金额阈值配置审批人）、用友/金蝶的审批流。SAP 的 release indicator 与本设计的"步骤链 + 角色"是同一抽象，只是它把条件做成了任意特征组合。

**目标**：让单据在 `SUBMITTED → APPROVED` 之间多一道可配置的门；审批留痕；待办可见。**不引入 BPMN 建模能力**。

---

## 2. 现状核实（决定设计边界的事实）

| 事实 | 影响 |
|------|------|
| 9 类单据、10 个 `approve` 入口，全部是「改状态 + 记 auditor」 | 接入点明确，但必须逐个改 |
| 所有单据状态机只有 `DRAFT / SUBMITTED / APPROVED / REJECTED / CLOSED`（+`CONVERTED`） | **审批进度不能用新状态承载** |
| `update()` 只允许 `DRAFT / REJECTED` 编辑（`PurchaseOrderService:349`） | 审批中本来就不能改单，不需要额外守卫 |
| MES 推送的请购单直接落 `SUBMITTED`（`createFromSystem`） | 审批流会拦住它，必须能配「只审人工单」 |
| M15 质量放行接口**自动调用** `InvStatusTransferService.approve()` | 系统代审不能被审批流拦住 |
| `sys_org` 没有负责人字段 | 第一版不做「按上级审批」 |
| `sys_user` 有 `org_id`，`sys_user_role` 是多对多 | 审批人可按角色解析 |
| 现有权限粒度 `xxx:audit` 已覆盖 9 类单据 | 不复用会与既有权限体系割裂 |
| 无 `approval` 相关表；下一个迁移号 V41 | 建表从零开始 |

---

## 3. 关键决策：自研轻量审批链，不引 Flowable

根 `pom.xml` 里躺着 `<flowable.version>7.0.0</flowable.version>` 这个属性，但从未引入依赖。这次要明确取舍。

**不用 Flowable 的理由：**

1. **表结构与迁移原则冲突**。Flowable 自带约 30 张 `ACT_*` 表，默认由它自己建表（`database-schema-update`）。本项目硬规则是「表结构变更只走 Flyway」；要用 Flowable 就得把 30 张表的 DDL 抄进 Flyway 并在升级时跟着它走，这份维护成本与收益完全不成比例。
2. **中小企业不需要 BPMN**。Flowable 的价值在并行网关、子流程、事件订阅、补偿。而我们的真实需求是「金额超 5000 加一级财务」，一条线性链。为一条线引入一套 BPMN 引擎与 XML 部署机制，是用 10 倍复杂度解决 1 倍问题。
3. **多租户要重新实现一遍**。Flowable 有自己的 `TENANT_ID_` 概念，与 MyBatis-Plus 租户拦截器是两套体系，得像 `sys_open_app` 那样手工传参并逐个校验，且它的查询不经过我们的拦截器——多一个「容易被忘的租户边界」。
4. **回归面大**。9 类单据 10 个入口都要改，Flowable 的事务、异步作业、历史级别都会渗进现有状态机；出问题时排查链路从 3 层变 7 层。

**自研的代价**：4 张表 + 一个引擎服务（约 400 行）+ 一个规则配置页。**能力边界明确写死**：线性步骤链、按角色或签、按金额区间匹配、无分支无会签。

**保留对接位**（对齐 `mem://preference/p1_AQQJjMRaPj4`「保留未来与主流系统对接的可能」）：

- 引擎对外只有 `ApprovalEngine` 接口（`start / approve / reject / cancel / current`），业务模块只认接口；
- 将来接 Flowable 或对接 SAP 的释放策略，换实现即可，单据侧零改动；
- `sys_approval_instance` 留 `rule_name` / `total_steps` 快照 + `doc_no`，规则被改后历史仍可追溯，也便于映射到外部系统的策略编号。

---

## 4. 数据模型（V41，4 张表）

全部继承 `BaseEntity`（含 `doc_no / status / version / 审计列 / deleted / remark`），全部带 `tenant_id`——**审批规则是租户级数据，不进租户忽略清单**。

### 4.1 `sys_approval_rule` 审批规则

| 列 | 类型 | 说明 |
|----|------|------|
| `name` | VARCHAR(128) | 规则名，如「采购订单 ≥5 万」 |
| `biz_type` | VARCHAR(32) | 单据类型，见 §5.1 |
| `source` | VARCHAR(16) | `ALL` / `MANUAL` / `EXTERNAL`，默认 `ALL` |
| `min_amount` | DECIMAL(18,4) | 金额下限（含），默认 0 |
| `max_amount` | DECIMAL(18,4) | 金额上限（**不含**），NULL = 无上限 |
| `priority` | INT | 数字小的优先，默认 100 |
| `status` | VARCHAR(16) | `ENABLED` / `DISABLED` |

唯一索引必须写成表达式索引：

```sql
CREATE UNIQUE INDEX uk_sys_approval_rule_scope
    ON sys_approval_rule (tenant_id, biz_type, source, min_amount,
                          COALESCE(max_amount, 999999999999.9999), priority)
    WHERE deleted = FALSE;
```

**为什么不能直接索引 `max_amount`**：PG 的唯一索引把 NULL 视为互不相等，两条「无上限」规则（`max_amount` 都是 NULL）会被判成不同值而同时存在，保存时的"区间不重叠"校验形同虚设。`COALESCE` 归一成一个大数再比较。这与「`normalizeBatch` 不许返回 null」是同一类坑：**参与唯一性判断的列不能靠 NULL 表达语义**。

`rule` / `step` 两表的 `doc_no` 列由 `BaseEntity` 带出，业务上不使用，留空（不生成规则编号）。

### 4.2 `sys_approval_step` 规则步骤

| 列 | 说明 |
|----|------|
| `rule_id` / `step_no` | 步骤属于哪个规则、第几步（1..N，N ≤ 5） |
| `step_name` | 「部门经理」「财务复核」 |
| `role_id` | 该步骤由哪个角色审批（`sys_role.id`） |

唯一索引 `uk_sys_approval_step (rule_id, step_no) WHERE deleted = FALSE`。

### 4.3 `sys_approval_instance` 审批实例（一张单一次流程）

| 列 | 说明 |
|----|------|
| `doc_no` | **存被审单据的单号**（冗余，待办箱列表免 join） |
| `biz_type` / `biz_id` | 关联单据 |
| `rule_id` / `rule_name` | 命中的规则与其**名称快照**（规则改名/删除后历史仍可读） |
| `total_steps` | 总步数（创建时一次确定） |
| `current_step` | 当前待办步号（1..total_steps） |
| `amount` | 提交时的单据金额快照（审批依据不能事后变） |
| `submitter_id` / `submitter_name` | 提交人（名称冗余，用户改名后仍可读） |
| `submitted_time` / `finished_time` | |
| `status` | `PENDING` / `APPROVED` / `REJECTED` / `CANCELLED` |

**部分唯一索引** `uk_approval_instance_pending (tenant_id, biz_type, biz_id) WHERE status = 'PENDING' AND deleted = FALSE`——一张单同时只能有一个进行中的审批，从库层面兜住重复提交（两个并发 `submit` 时，第二个捕获 `DuplicateKeyException` 报 30002）。`AND deleted = FALSE` 不能少：逻辑删除的实例若仍占用唯一性，删过的单据就再也不能提交。

### 4.4 `sys_approval_task` 审批步骤实例（留痕）

| 列 | 说明 |
|----|------|
| `instance_id` / `step_no` / `step_name` / `role_id` | 步骤快照 |
| `approver_id` / `approver_name` | 实际操作人（未处理时为空） |
| `action_time` / `comment` | 动作时间、审批意见 |
| `status` | `PENDING` / `APPROVED` / `REJECTED` / `CANCELLED` |

唯一索引 `uk_approval_task (instance_id, step_no)`；待办查询索引 `idx_approval_task_todo (tenant_id, role_id, status)`。

**实例创建时一次性生成全部步骤**（全 `PENDING`），驳回后把剩余步骤标记 `CANCELLED`。理由：页面要能显示「审批中 2/3」，这个 3 必须在提交时就确定；只在通过时逐条生成会让"总共几级"变成不可知。

---

## 5. 审批链解析与执行

### 5.1 单据类型（`biz_type` 取值）

| biz_type | 单据 | 金额来源 | 现有 approve 入口 |
|----------|------|----------|------------------|
| `PURCHASE_REQUISITION` | 请购单 | `total_amount` | `PurchaseRequisitionService.approve` |
| `PURCHASE_ORDER` | 采购订单 | `total_amount` | `PurchaseOrderService.approve` |
| `PURCHASE_RECEIVE` | 采购入库 | `total_amount` | `PurchaseReceiveService.approve` |
| `SALES_ORDER` | 销售订单 | `total_amount` | `SalesOrderService.approve` |
| `SALES_DELIVERY` | 销售出库 | 0（头表无 `total_amount`） | `SalesDeliveryService.approve` |
| `INV_CHECK` | 盘点单 | 0 | `InvCheckService.approve` |
| `INV_TRANSFER` | 调拨单 | 0 | `InvTransferService.approve` |
| `INV_STATUS_TRANSFER` | 状态转移单 | 0 | `InvStatusTransferService.approve` |

发票（`fin_invoice`）**不接入**：它没有"提交→审核"语义，登记即生效、走 `issue / void`，硬塞进来只会多一条永远不会被触发的分支。

**金额取单据头的 `total_amount`，取不到就是 0**。这条要说清：没有金额的单据永远只能命中「`min_amount=0, max_amount=NULL`」的规则，配「≥5000 要审」对盘点单调拨单不会生效——不这样定，用户会以为配了没用。

### 5.2 规则匹配

```
候选 = rule where status=ENABLED
             and biz_type = 当前单据类型
             and (source = 'ALL' or source = 当前单据来源 'MANUAL'|'EXTERNAL')
             and amount >= min_amount
             and (max_amount is null or amount < max_amount)
排序：priority 升序 → priority 相同则 source != 'ALL' 优先 → 仍相同 → 报 10001「审批规则配置冲突」
无可选 → 视为「无审批」，直接通过
```

保存规则时校验：同 `(biz_type, source, priority)` 下金额区间不得重叠，重叠直接拒绝（错误信息点名冲突规则）。不同 `source`、不同 `priority` 的区间允许重叠——那是显式的优先级表达。无金额单据的匹配限制见 §5.1 与 C17。

### 5.3 执行

```
submit(doc):
  前置：doc.status 必须是 SUBMITTED，否则 30002（不能给草稿建实例）
  amount/source ← 单据
  rule ← match()
  rule == null → 直接 markApproved(doc)        // 口径 C3
  else → 建 instance(PENDING, current_step=1) + N 个 task(PENDING)

approveTask(taskId, comment):
  校验：task.status == PENDING；当前人 ∈ task.role 的用户集合；当前人 ≠ submitter
  条件更新：UPDATE task SET status='APPROVED', approver=当前人 WHERE id=? AND status='PENDING'
          更新 0 行 → 30002「该审批已被他人处理」
  case 还有下一步:
      条件更新 instance.current_step = step+1 WHERE current_step=本步 AND status='PENDING'（0 行 → 30002）
  case 最后一步:
      instance.status='APPROVED', finished_time=now
      callback.onApproved(bizType, bizId)      // 与审批同事务，失败整体回滚

rejectTask(taskId, comment):
  comment 必填
  条件更新 task → REJECTED；剩余 task → CANCELLED
  instance → REJECTED
  callback.onRejected(bizType, bizId, comment)
```

---

## 6. 单据侧接入（不动状态机）

### 6.1 依赖方向

`workflow` 不能依赖 `purchase/sales/inventory`（会成环），而业务模块要调 `workflow.start()`。解法与 M12-K 的 `common.spi` 同构：

```
common.spi.ApprovalCallback          // interface: bizType() / onApproved(bizType, bizId) / onRejected(bizType, bizId, comment)
common.spi.ApprovalCallbackRegistry  // 注入 List<ApprovalCallback>，按 bizType 取
workflow.ApprovalEngine              // 依赖 common，通过 registry 回调
purchase/sales/inventory             // 依赖 workflow + 实现 ApprovalCallback
```

依赖仍是单向：业务模块 → workflow → common。

### 6.2 每个单据 service 拆两半

```java
// 人工入口：Controller 的 /approve 调它
public void approve(Long id) {
    Doc doc = requireDoc(id);
    workflow.startOrPass(bizType(), id, doc.getDocNo(), amountOf(doc), sourceOf(doc), doc.getStatus());
}

// 落地：原 approve 方法体搬进来，也是 ApprovalCallback.onApproved 的实现
public void markApproved(Long id) { transition(doc, "SUBMITTED", "APPROVED"); ... }

// 驳回：原 reject 方法体
public void markRejected(Long id, String comment) { ... }
```

**必须保住系统代审那条路**：M15 质量放行的 `InvStatusTransferService.approve()` 是程序自动调用，改成「走审批链」会让自动放行直接卡成待审批。所以 `InvStatusTransferService` 里：

- `approve(id)` ＝人工入口 → 走 `workflow.start(...)`；
- `markApproved(id)` ＝真·状态落地（原方法体），M15 改调它，注释写明「系统代审，不经审批链」。

只改 M15 一处调用方，其它单据的 `approve` 语义不变。

### 6.3 单据列表显示审批进度（不进业务表）

`sales_order` 等 9 张表**不加任何列**。列表的「审批进度」用 `@TableField(exist=false)` 展示字段（`approvalStatus` / `approvalStep` / `approvalSteps`）+ 一次批量查 `sys_approval_instance`（按 `biz_type + biz_id in (...)`，`CHUNK=500`）回填，与 M29 的 `fillPromises` 同一范式。

代价是一次额外查询；收益是**零业务表迁移**，且不存在「单据状态与审批状态两处不同步」的问题。

---

## 7. 接口

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/workflow/rules` | `sys:approval` | 规则列表（按 bizType/enabled 筛） |
| GET | `/api/v1/workflow/rules/{id}` | `sys:approval` | 规则详情（含 steps） |
| POST | `/api/v1/workflow/rules` | `sys:approval` | 新建（body 含 steps） |
| PUT | `/api/v1/workflow/rules/{id}` | `sys:approval` | 修改（整体替换 steps） |
| DELETE | `/api/v1/workflow/rules/{id}` | `sys:approval` | 逻辑删 |
| POST | `/api/v1/workflow/rules/{id}/status` | `sys:approval` | 启用/停用 |
| GET | `/api/v1/workflow/todos` | 登录即可 | 待我审批（分页，含单号/金额/提交人/第几步） |
| GET | `/api/v1/workflow/todos/count` | 登录即可 | 待办数（顶栏红点） |
| GET | `/api/v1/workflow/instances` | 登录即可 | 按 `bizType + bizId` 查审批历史（实例 + 全部步骤） |
| POST | `/api/v1/workflow/tasks/{id}/approve` | 各单据 `xxx:audit` | 通过（body `comment` 可选） |
| POST | `/api/v1/workflow/tasks/{id}/reject` | 各单据 `xxx:audit` | 驳回（`comment` 必填） |

**待办箱刻意不设权限码**：它只返回"你自己所属角色正在待办"的任务，数据边界天然由角色决定；再加一个 `workflow:todo` 权限，只会制造"新角色忘了勾就看不到待办"这类运维事故。**审批动作的权限是双条件**（口径 C5）：请求人必须 ① 有该单据类型的 `xxx:audit` 权限，② 属于该步骤要求的角色。前者沿用既有权限体系（"能不能做这类操作"），后者回答"是不是轮到你"。`biz_type → 权限码` 用固定映射表，写死在引擎里并加注释说明新增单据类型要同步改两处。

**待办箱不做 `task JOIN instance`**：两张表都有 `tenant_id`，租户拦截器给两个表都拼条件会撞列名（M29 踩过）。做法是「按 `role_id in (...)` 查 task（单表）→ 按 instance_id 批量查 instance（单表）→ 内存组装」，`CHUNK=500` 分片。

---

## 8. 前端

1. **审批规则页** `/system/approval-rules`（新）：列表（单据类型 / 来源 / 金额区间 / 优先级 / 步数 / 状态）+ 编辑弹窗（基本信息 + 步骤表：序号、步骤名、审批角色）。
2. **待办箱** `/workflow/todos`（新）：列表（单号、单据类型、金额、提交人、提交时间、当前第几步/共几步）+ 「通过」「驳回」按钮（驳回必填意见）+ 点单号跳对应单据页（`bizType → route` 映射表）。
3. **单据详情抽屉**：加「审批记录」区块（`GET /workflow/instances`），显示实例状态 + 每步（步骤名、审批人、动作、时间、意见）。
4. **顶栏待办红点**：轮询 `/workflow/todos/count`（60 秒）或登录后取一次，不做推送。
5. **单据列表**：加「审批」列（无规则/已通过不显示，审批中显示「2/3」）。

---

## 9. 口径清单

- **C1 状态机不变**：审批不引入新单据状态，单据在审批期间仍为 `SUBMITTED`，审批进度只在 `sys_approval_instance`。
- **C2 审批进度不进业务表**：9 张表零迁移，列表进度走展示字段 + 批量回填。
- **C3 无匹配规则 = 直接通过**：保持旧行为。否则上线当天所有单据卡住（默认无规则），MES 推送也会全积压。
- **C4 `source` 三值**：`ALL / MANUAL / EXTERNAL`，MES 推送的单据算 `EXTERNAL`，手工建单算 `MANUAL`。给「车间急件不进人工审批」留出口。
- **C5 审批人是双条件**：`xxx:audit` 权限 ∩ 当前步骤角色，缺一不可。
- **C6 或签不做出会签**：同角色任意一人审批即生效，靠条件更新兜并发，第二个人的请求报 30002「已被他人处理」。
- **C7 禁止自审**（硬规则，不给开关）：提交人不能审批自己提交的流程，报 10003「不能审批自己提交的单据」。审批的全部意义就是第二双眼睛；如果只有一个人，那就把规则停用。
- **C8 驳回必填意见**：无意见的驳回等于没驳回，下次还是同样的问题。
- **C9 驳回终止整个流程**：剩余步骤标记 `CANCELLED`，单据转 `REJECTED`（现有逻辑，可改可删可重提）。
- **C10 重提作废旧实例**：`REJECTED → SUBMITTED` 时把旧实例保持 `REJECTED` 不动，新建实例（`current_step` 从 1 起）。历史两条都在，能看出"这单被驳回过一次"。
- **C11 金额是提交时快照**：`instance.amount` 存下来，规则改了不影响进行中的流程；审批依据不能事后被改。
- **C12 最后一步的业务落地与审批同事务**：`onApproved` 抛异常（如销售出库库存不足 30001）→ 整个审批回滚，任务仍 `PENDING`。**审批通过但业务没落地不算通过**。
- **C13 审批中不改单**：`SUBMITTED` 状态下现有 `update()` 已经拒绝（`PurchaseOrderService:349`），无需新增守卫。**第一版不做"撤回"**——撤回会把已发生的审批记录变成"没发生过"，要改就走 `close`（作废）+ 重开单，轨迹完整。
- **C14 单据作废（close）时实例一并作废**：`close` 允许 `SUBMITTED`（M11-D 放开），作废时把进行中的实例标 `CANCELLED`，备注记「单据作废」。
- **C15 `step_name` / `rule_name` / `submitter_name` / `approver_name` 全部冗余存名称**：用户改名、角色删除、规则重构后，历史审批记录仍然是当时的样子。
- **C16 规则最多 5 步、金额区间左闭右开**：`min` 含、`max` 不含，避免相邻规则边界重复计数；超过 5 步报 10001（防配出 20 级审批）。**优先用 5 步限制卡住设计缺陷，不要靠流程本身去"相信用户会配得合理"**。
- **C17 无金额单据只能配无金额门槛的规则**：出库/盘点/调拨/状态转移的金额恒为 0，配「≥5000 要审」永不生效；要么配 `min=0, max=NULL` 全量审，要么不配。这条必须写在规则页的提示文案里，否则用户配完不生效只会认定系统坏了。

---

## 10. 测试清单（`ApprovalWorkflowTest`，预计 23 例）

| # | 用例 | 覆盖口径 |
|---|------|----------|
| 1 | 无规则 → `submit` 后直接 `APPROVED` | C3 |
| 2 | 单步规则 → 提交后仍 `SUBMITTED`，实例 `PENDING/1` | C1 |
| 3 | 单步审批通过 → 单据 `APPROVED` + task 记审批人与时间 | 主链路 |
| 4 | 两步规则 → 第一步通过后仍 `SUBMITTED`，`current_step=2` | 逐步推进 |
| 5 | 两步规则 → 第二步通过才 `APPROVED` | 主链路 |
| 6 | 金额落在第二档 → 命中高金额规则（步数不同） | §5.2 |
| 7 | 金额等于 `min_amount` → 命中；等于 `max_amount` → 不命中 | C16 左闭右开 |
| 8 | 两条同 priority 区间重叠 → 保存被拒（10001） | §5.2 |
| 9 | 不同 priority 区间重叠 → 保存成功，取 priority 小的 | §5.2 |
| 10 | 同角色第二人审同一任务 → 30002「已被他人处理」 | C6 |
| 11 | 提交人自己审 → 10003 | C7 |
| 12 | 有 `audit` 权限但角色不符 → 10003 | C5 |
| 13 | 角色相符但无 `audit` 权限 → 10003 | C5 |
| 14 | 驳回无意见 → 10001 | C8 |
| 15 | 驳回 → 单据 `REJECTED`、剩余步骤 `CANCELLED` | C9 |
| 16 | 驳回后重提 → 新建实例，旧实例仍 `REJECTED` | C10 |
| 17 | `source=MANUAL` 的规则不拦 MES 推送单 | C4 |
| 18 | 最后一步通过但业务落地失败（销售出库库存不足）→ 审批回滚，仍 `PENDING` | C12 |
| 19 | 单据 `close` → 进行中实例 `CANCELLED` | C14 |
| 20 | 待办箱只返回「当前人所属角色正在待办」的任务，且跨单据类型 | §7 |
| 21 | 未登录查待办 → 401 | §7 |
| 22 | M15 质量放行仍**直落**（不经审批链）：配「状态转移单全量两级审批」后调用放行接口，转移单直接 `APPROVED` | Q10 回归 |
| 23 | 两条「无上限」（`max_amount=NULL`）规则同优先级重叠 → **应用层必须拦住**（单靠唯一索引会因 NULL 互不相等而失效） | §4.1 NULL 坑 |

---

## 11. 自审

**Q1（请你确认）自研 vs Flowable**：我在 §3 选了自研，理由是 30 张 `ACT_*` 表与"只走 Flyway"的硬规则冲突、中小企业不需要 BPMN、多租户要重做一遍。如果你认为"对标 SAP"必须用成熟引擎，我改方案，但工作量会翻倍且要接受 Flowable 自己管表结构。

**Q2 为什么不让单据进新状态 `APPROVING`**：9 类单据的状态筛选、CSV、页面按钮、状态守卫、开放平台契约（MES 按状态判断进度）全部依赖现五态。加一个状态等于全局回归，而收益只是"列表上少一次额外查询"。

**Q3 无规则就直通，是不是等于审批流没用**：默认没有规则确实等于没上线，这是有意的——审批规则是租户自己配的，配一条就生效一条。反过来"默认全卡"会让所有既有单据（含 MES 推送）在升级当天停摆。

**Q4 待办箱怎么处理"点进去没权限"**：只能看不能审的情况存在（比如跨部门查看）。第一版待办箱只显示自己能审的任务（双条件都满足），不显示"你能看见但不能审"的，避免点进去一脸错。跨部门查看走单据列表本身。

**Q5 审批数据会不会影响既有报表**：不会。`sys_approval_*` 只被审批页和单据列表的展示字段读取；经营报表、库存、财务链路一行不动。

**Q6 为什么不复用 `sys_oper_log` 记审批**：操作日志记的是"谁调了哪个接口"，回答不了"这张单现在卡在第几步、上一步谁批的"。两者目的不同，都保留。

**Q7 规则改了，进行中的单据怎么办**：实例已快照 `rule_name / total_steps / amount`，步骤实例也已生成（含 `role_id / step_name`），规则后续修改不影响在途流程。这是刻意设计——审批依据不能中途变，否则"先提一张小金额单走完流程，再改单"就成了绕过手段。

**Q8 步骤角色被删了呢**：`sys_approval_step.role_id` 是引用，不做外键；角色被删后该步骤无人可审，待办箱会一直空着、单据卡死。应对：角色删除时**校验是否被启用的规则引用**，被引用则拒绝删除并点名规则。这条要加到角色删除逻辑里（`RoleService.delete`）。

**Q9 有没有性能风险**：待办箱是 `task (tenant_id, role_id, status)` 索引上的分页查询，量级是"每人每天几十条"。单据列表多一次 `in` 查询（500 分片）。都可接受。

**Q10 M15 自动放行怎么改**：`InvStatusTransferService.approve()` 拆成 `approve()`（走审批链）+ `markApproved()`（落地），M15 的调用改成 `markApproved()`，注释写明「系统代审，不经审批链」。**如果漏改，质量放行会静默变成待审批**——这是本次最大回归风险，已列进测试清单（见测试 #22）。

**Q11 为什么待办不能"一键全审"**：批量审批会让"逐级把关"退化成一次点击，且并发/部分失败的语义很难解释清楚（一半成功一半失败界面怎么显示）。第一版一条一条审。

**Q12 前端待办红点轮询够了么**：够。没有消息中心，不做 WebSocket。60 秒轮询一次，接口只回一个数字。

---

## 12. 明确不做（第一版）

会签/加签/转办/委托、条件分支与并行网关、BPMN 图形化设计器、按组织上级/部门负责人审批（`sys_org` 无负责人字段）、审批超时催办与升级、代理审批（请假委托）、消息通知（站内信/邮件/短信）、移动端审批、批量审批、审批意见模板、按金额的"或签加会签"混合、撤回（C13 已说明理由）、Flowable 引入、按明细合计算出库/盘点/调拨的金额门槛（需先给头表补 `total_amount`）、审批规则的条件表达式（按供应商/客户/仓库/物料类别筛）。

---

## 13. 交付计划

| 步骤 | 内容 |
|------|------|
| 1 | V41 建 4 张表 + 权限种子 `sys:approval`（id 先查真库 max 再用 `WHERE NOT EXISTS` 兜重）+ 菜单 |
| 2 | `common.spi.ApprovalCallback` + `Registry`；`workflow` 模块：实体/Mapper/`ApprovalEngine`/规则 CRUD/待办/历史接口 |
| 3 | 9 类单据接入（`approve` 拆 `markApproved`，实现 Callback）；M15 调用方改 `markApproved`；`RoleService.delete` 加「被启用规则引用则拒绝」校验（Q8） |
| 4 | 前端：规则页、待办箱、单据详情审批记录、顶栏红点、列表审批列 |
| 5 | 测试 21 例 + 既有全量回归（201 例） |
| 6 | 真机：配一条「采购订单 ≥1 元两级审批」规则 → 建单 → 两级审 → 核对单据状态与任务留痕；再验 MES 推送单在 `MANUAL` 规则下不被拦 |
| 7 | 浏览器回归（规则页 CRUD、待办通过/驳回、跳转、红点） |
| 8 | 文档：`AGENTS.md`（工作流不再是空壳、审批口径、踩坑）、`progress-log.md`、本文件 §14 验收记录、截图 |

**风险最高的三处**：① M15 自动放行被误拦（Q10）；② 既有 10 个 approve 入口的语义被改坏（销售出库扣库存、采购入库记账、发票联动）；③ 部分唯一索引在 PG 上的写法（`WHERE status='PENDING'`）与 `deleted` 的交互。

---

## 14. 验收记录

（开发完成后填写）
