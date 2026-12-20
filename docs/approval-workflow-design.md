# M30 单据审批流设计（Flowable 执行引擎 + 自建规则层）

> 版本：v2（2026-12-20）——v1 曾主张自研线性链，经实测与讨论改为引入 Flowable
> 状态：**待确认**
> 目标模块：`yichen-erp-workflow`（当前空壳）+ 9 类单据接入 + 审批规则页 + 待办箱

---

## 1. 背景

`yichen-erp-workflow` 从项目建立至今是空壳，`AGENTS.md` 里唯一一个模块级空缺。现状是：**审批＝一个权限开关**。

```java
@PreAuthorize("hasAuthority('purchase:order:audit')")
public Result<Void> approve(@PathVariable Long id) { ... }
// service: transition(order, "SUBMITTED", "APPROVED"); order.setAuditorId(...);
```

有 `xxx:audit` 权限的人点一下就通过，没有"谁先审、谁再审"，没有审批意见，没有待办箱，不知道"这张单卡在谁那儿"。九类单据（请购、采购订单、采购入库、销售订单、销售出库、盘点、调拨、状态转移）全是这样。

对标：SAP 的 release strategy（审批策略 = 单据类型 + 条件，若干 release code 逐级释放）、Odoo 的 approval、用友/金蝶的审批流。

**目标**：单据在 `SUBMITTED → APPROVED` 之间多一道可配置的门；审批留痕；待办可见。**流程定义由规则生成，用户不画 BPMN。**

---

## 2. 现状核实

| 事实 | 影响 |
|------|------|
| 9 类单据、10 个 `approve` 入口，全是「改状态 + 记 auditor」 | 接入点明确，必须逐个改 |
| 状态机只有 `DRAFT/SUBMITTED/APPROVED/REJECTED/CLOSED`（+`CONVERTED`） | **审批进度不能用新状态承载** |
| `update()` 只允许 `DRAFT/REJECTED` 编辑（`PurchaseOrderService:349`） | 审批中本来就不能改单，不需额外守卫 |
| MES 推送的请购单直接落 `SUBMITTED`（`createFromSystem`） | 审批流会拦住它，必须能配「只审人工单」 |
| M15 质量放行**自动调用** `InvStatusTransferService.approve()` | 系统代审不能被审批流拦住 |
| `sys_role` 有 `code`（`ADMIN`/`WAREHOUSE`/`MES_INTEGRATION`…） | Flowable 的 candidateGroup 直接用角色 code |
| `sys_org` 无负责人字段 | 第一版不做「按上级审批」 |
| 无 `approval` 相关表；下一个迁移号 V41 | 建表从零开始 |

---

## 3. 决策：引入 Flowable 7.0.0，但只让它做执行引擎

### 3.1 为什么放弃 v1 的自研方案

v1 主张自研 4 张表实现线性审批，理由是不用为一条线引入 BPMN 引擎。改成引入 Flowable 的理由：

1. **这个项目长期是 ERP + MES 一体，复杂审批一定会来**。工单变更、报废、超领、超收、退货折让，这些天然需要会签、并行、条件分支。等数据跑起来再迁移，比现在从零立引擎难得多。
2. **自研的「表 + 引擎」迟早要换**。`ApprovalEngine` 接口能保证单据侧不返工，但自研的实例与任务表一旦有了历史数据，迁移时既要做数据搬迁又要保证在途流程不断——那是两级难度。
3. **Flowable 提供的正是最难自己写对的那部分**：并发任务领取的乐观锁、历史快照、任务查询与分页、超时作业调度。自研这几块要踩的坑（尤其 `ACT_RU_TASK` 那种条件更新与并发）不比引入一个成熟引擎少。

### 3.2 但范围必须锁死：Flowable 不做建模，只做执行

引入的是**执行引擎**，不是给用户一套 BPMN 设计器。三条硬约束：

1. **规则仍然配在我们自己的 2 张表里**（单据类型 + 金额区间 + N 个「步骤名 + 角色」）。用户面对的界面与 v1 完全一样，只是没有实例表。
2. **流程定义由步骤链动态生成**（§5），用户永远不碰 BPMN XML。
3. **单据状态机不动**，审批在途期间单据仍是 `SUBMITTED`。

### 3.3 实测结论（2026-12-20，`FlowablePg18SpikeTest` 3/3 通过）

不靠记忆下结论，先跑了探针（验证后已删除，`/tmp` 与临时库 `flowable_spike` 均已清理）：

| 验证项 | 结果 |
|--------|------|
| Flowable 7.0 在 **PostgreSQL 18** 上自建库表 | ✅ 自建 **39 张** `ACT_*` + **8 张** `flw_*`（event registry），共 47 张 |
| 动态生成 BPMN → 部署 → 启动 → 两级 `userTask` 流转 | ✅ 按 `candidateGroups` 查到待办，`businessKey` 可回溯 |
| 多租户隔离 | ✅ `taskTenantId("2")` 查不到租户 1 的任务 |
| 驳回 | ✅ `deleteProcessInstance(pid, reason)` 后历史实例保留，`deleteReason` 可读 |
| Spring Boot 3.2.5 上下文共存（MyBatis-Plus + Security + Flyway） | ✅ 同一库内 47 张 Flowable 表 + 51 张业务表共存，`/actuator/health` UP、`/doc.html` 200 |
| 可执行 jar 体积 | ⚠️ 59.5 MB → **71.8 MB**（+12 MB） |

**实测发现的三个必须记住的坑**：

- **流程定义要按租户部署**。部署时不带 `tenantId`，`startProcessInstanceByKeyAndTenantId(key, bizKey, "1")` 直接报 `Process definition ... was not found`。所以每个租户首次用到某条规则时要部署一份（§5.3）。
- **Flowable 的 async executor 每 10 秒轮询 `ACT_RU_JOB`**，而这些 SQL 走了 `mybatis-plus.configuration.log-impl: StdOutImpl`，日志被刷屏。解法不是只压日志级别，而是**两件事一起做**：`async-executor-activate: false`（审批链只有 `userTask`，没有定时器/异步任务，执行器纯属空转）+ `log-impl: Slf4jImpl`。实测后启动日志 97 行、`ACT_RU_JOB` 出现 **0 次**。
- **Flowable 7 还有一套 `flw_*` 表（event registry），不是 `ACT_*`**。它用 **Liquibase** 建表，changelog 表叫 `flw_ev_databasechangelog`。测试基类若按"非 `act_` 前缀就 TRUNCATE"清理，会清掉这张 changelog 表却留下 `flw_event_deployment` 等实体表；第二个 Spring 上下文初始化时 Liquibase 重放 changeset 1，报 `relation "flw_event_deployment" already exists`，**表现为 32 个测试类集体 error**（M30 步骤 1 实测踩到）。清理规则必须是 `act_ / flw_ / databasechangelog` 三个前缀全排除。

### 3.4 引入后要接受的三项成本

1. **47 张 Flowable 表不归 Flyway 管**（39 `ACT_*` + 8 `flw_*`）：`flowable.database-schema-update=true`，由引擎自建自升级。这是「表结构只走 Flyway」原则的**唯一例外**，理由写在 §4.3。
2. **jar 大 8.5 MB**（59.5 → 68 MB）、启动多约 3 秒；关掉 async executor 后没有额外常驻线程与轮询开销。
3. **既有 200 个测试的上下文变重**：每个 `@SpringBootTest` 都会初始化 Flowable 引擎。测试基类要排除 `act_ / flw_ / databasechangelog` 三类表（§11.2）。实测全量 200 例仍全绿。

---

## 4. 数据模型

### 4.1 自建 3 张表（V41）

全部继承 `BaseEntity`，全部带 `tenant_id`（审批规则是租户级数据，**不进租户忽略清单**）。

**`sys_approval_rule` 审批规则**

| 列 | 说明 |
|----|------|
| `name` | 规则名，如「采购订单 ≥5 万」 |
| `biz_type` | 单据类型，见 §5.1 |
| `source` | `ALL` / `MANUAL` / `EXTERNAL`，默认 `ALL` |
| `min_amount` / `max_amount` | 金额区间，`min` 含、`max` 不含，`max` NULL = 无上限 |
| `priority` | 数字小的优先，默认 100 |
| `status` | `ENABLED` / `DISABLED` |

唯一索引必须是表达式索引：

```sql
CREATE UNIQUE INDEX uk_sys_approval_rule_scope
    ON sys_approval_rule (tenant_id, biz_type, source, min_amount,
                          COALESCE(max_amount, 999999999999.9999), priority)
    WHERE deleted = FALSE;
```

**为什么不能直接索引 `max_amount`**：PG 唯一索引把 NULL 视为互不相等，两条「无上限」规则会被判成不同值而同时存在，保存时的区间校验形同虚设。与「`normalizeBatch` 不许返回 null」是同一类坑：**参与唯一性判断的列不能靠 NULL 表达语义**。

**但唯一索引只能挡「完全相同」，挡不住「区间重叠」**——实测确认：

| 插入 | 结果 |
|------|------|
| 两条完全相同的 `[0, NULL)` | ❌ 拒绝（`COALESCE` 后键相同） |
| 两条完全相同的 `[5000, 10000)` | ❌ 拒绝 |
| `[0, NULL)` + `[5000, NULL)` | ✅ **都能插进去**（`min_amount` 不同 → 索引键不同） |
| 一条已逻辑删除的同区间 | ✅ 允许（部分索引带 `deleted = FALSE`） |

第三条才是真正的问题：这两条规则对同一笔 8000 元的采购订单会同时命中，而索引完全看不出冲突。**重叠必须由应用层校验**——保存前查同 `(biz_type, source, priority)` 的其它启用规则，判 `max(a.min, b.min) < min(a.max, b.max)` 即重叠（`max` 为 NULL 视作 +∞）。索引只是并发下的最后兜底，不是校验手段。

**`sys_approval_step` 规则步骤**：`rule_id` / `step_no`（1..N，N ≤ 5）/ `step_name` / `role_id`（`sys_role.id`）。唯一索引 `(rule_id, step_no) WHERE deleted = FALSE`。

**`sys_approval_link` 单据与流程实例的桥**

| 列 | 说明 |
|----|------|
| `doc_no` | 被审单据号（冗余，待办列表免回查单据表） |
| `biz_type` / `biz_id` | 关联单据 |
| `process_instance_id` | Flowable 实例 id |
| `definition_key` | 生效的流程定义 key（§5.2） |
| `rule_id` / `rule_name` | 命中规则与其**名称快照** |
| `total_steps` / `amount` | 步数与金额的快照（审批依据不能事后变） |
| `submitter_id` / `submitter_name` | 提交人（名称冗余，用户改名后仍可读） |
| `status` | `RUNNING` / `APPROVED` / `REJECTED` / `CANCELLED` |

部分唯一索引 `(tenant_id, biz_type, biz_id) WHERE status = 'RUNNING' AND deleted = FALSE`：一张单同时只能有一个在途流程。**这是 Flowable 给不了的约束**——它能保证流程实例唯一，但不知道"哪个业务单已经开始审批"；`businessKey` 上的查询在并发下两个请求会同时通过检查。落成唯一索引，第二个 `insert` 捕获 `DuplicateKeyException` 报 30002。

`rule` / `step` / `link` 的 `doc_no` 列由 `BaseEntity` 带出；`link` 用它存单据号，另两张留空。

### 4.2 不自建实例表与任务表

v1 的 `sys_approval_instance` / `sys_approval_task` 全部取消——实例、任务、历史、意见都由 Flowable 持久化：

| 需要的业务信息 | 来源 |
|----------------|------|
| 待办（谁该审） | `ACT_RU_TASK` 按 `TENANT_ID_` + `candidateGroup` |
| 当前第几步 / 共几步 | `sys_approval_link.total_steps` + 流程变量 `stepIndex` |
| 每步谁审的、什么意见、何时 | `ACT_HI_TASKINST` + `ACT_HI_COMMENT` |
| 被驳回了还是正常结束 | `ACT_HI_PROCINST.DELETE_REASON_`（正常结束为空） |
| 审批耗时 | `ACT_HI_TASKINST.START_TIME_ / END_TIME_` |

**为什么不用 `ACT_HI_COMMENT` 存业务意见**：Flowable 的 comment 挂 task，正是"这一步的意见"，语义对得上，且它随流程历史一起保留。

### 4.3 Flowable 的表交给引擎自管（原则的唯一例外）

`flowable.database-schema-update=true`，**47 张表**（39 张 `ACT_*` 流程引擎 + 8 张 `flw_*` event registry）由引擎初始化与升级，**不进 Flyway**。

`flw_*` 这一组容易被忽略：Flowable 7 把 event registry 做成独立引擎，表前缀不是 `ACT_`，且**用 Liquibase 建表**（自带 `flw_ev_databasechangelog`）。我们不用 BPMN 的消息/信号事件，这套表用不到，但 `flowable-spring-boot-starter-process` 会无条件初始化它；关不掉也不值得为它引依赖排除（一旦排除，将来要用事件就又要加回来）。记进踩坑清单即可。

理由：这些都是第三方引擎的私有 schema，不是我们的业务表，版本与 Flowable jar 强绑定。硬抄进 Flyway，等于每次升级 Flowable 都要人工比对 47 张表的 DDL 差异——这份维护成本换不来任何可追溯性（Flowable 自己的 `ACT_GE_PROPERTY.schema.version` 已记录版本）。

这条要写进 `AGENTS.md` 的原则段作为**明确例外**，并注明：**除 `ACT_` 前缀外，任何新表一律走 Flyway**。

---

## 5. 流程定义生成与部署

### 5.1 单据类型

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

发票不接入（无提交→审核语义，登记即生效，走 `issue/void`）。
无金额单据的匹配限制见 C17。

### 5.2 流程定义 key 由「步骤链签名」决定

```
sig  = sha1(roleCode1,roleCode2,...)[0..8]
key  = "APR_" + bizType + "_" + steps + "_" + sig
```

同一条规则（同样的步骤名与角色）永远映射到同一个 key，不同规则只要步骤链不同就一定是不同 key。**规则被改了，key 就变了**——在途实例继续跑旧定义，新提交走新定义，天生没有"规则改完在途单据怎么办"的问题（v1 用快照解决，这里用 key 解决，更彻底）。

### 5.3 部署：按租户，且幂等

```java
// 前置：先按 tenantId + key 查是否已部署（repositoryService.createProcessDefinitionQuery()
//       .processDefinitionKey(key).processDefinitionTenantId(tid)），有就直接用
repositoryService.createDeployment()
    .addString(key + ".bpmn20.xml", bpmn)   // §5.4 模板
    .name("审批链 " + bizType + " / " + steps + " 步")
    .tenantId(String.valueOf(tenantId))     // 实测必须：不带租户则启动时报定义不存在
    .deploy();
```

**部署与业务提交同一个事务**：部署失败不能让单据进入"已提交但无流程"的状态。

### 5.4 BPMN 模板（字符串拼装，不引 XML 库）

```xml
<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"
             xmlns:flowable="http://flowable.org/bpmn" targetNamespace="http://yichen.com/approval">
  <process id="{key}" isExecutable="true">
    <startEvent id="start"/>
    <sequenceFlow id="f0" sourceRef="start" targetRef="t1"/>
    <userTask id="t1" name="{stepName1}" flowable:candidateGroups="{roleCode1}"/>
    <sequenceFlow id="f1" sourceRef="t1" targetRef="t2"/>
    ...
    <sequenceFlow id="fN" sourceRef="tN" targetRef="end"/>
    <endEvent id="end"/>
  </process>
</definitions>
```

只用 `userTask + candidateGroups`，不设 assignee（或签：同角色任一人审即生效），不用网关、不用边界事件。

### 5.5 流程变量

`bizType`、`bizId`、`docNo`、`amount`、`submitterId`、`ruleName`、`stepIndex`（当前步号，`userTask` 完成时更新）。待办列表靠它们 + `link` 表组装，不需要回查 9 张单据表。

---

## 6. 执行

```
start(doc):
  前置：可提交状态（PR/PO/SO 的 submit 只放 DRAFT/REJECTED；入库/出库/盘点/
        调拨/状态转移是「首次点审核」直接发起，另有 DRAFT→APPROVED 老路径）
  rule ← 匹配（§5.1 金额 + source + 区间 + priority）
  rule == null → 不起流程、不建 link，单据停在 SUBMITTED 等人点「通过」   // C3 v2
  key  ← 签名；按 tenant 部署（幂等）
  insert link(RUNNING, 快照)                                // 唯一索引兜并发
  runtimeService.startProcessInstanceByKeyAndTenantId(key, bizId, tenantId, vars)

approve(taskId, comment):
  task ← 校验存在、PENDING、taskTenantId == 当前租户
  校验：当前人角色 ∈ task.candidateGroups（C5 双条件的第二半）
  校验：当前人 ≠ submitterId（C7）
  identityService.setAuthenticatedUserId(userId)            // 历史里记 ASSIGNEE_
  comment != null → taskService.addComment(taskId, pid, comment)
  taskService.complete(taskId)                              // 并发靠 Flowable 乐观锁 REV_
  if runtimeService.createProcessInstanceQuery().processInstanceId(pid).count() == 0:
      link.status = APPROVED；callback.onApproved(bizType, bizId)   // 同事务，失败整体回滚

reject(taskId, comment):
  comment 必填
  taskService.addComment(taskId, pid, "驳回：" + comment)
  runtimeService.deleteProcessInstance(pid, comment)         // 历史保留，DELETE_REASON_ 可读
  link.status = REJECTED；callback.onRejected(bizType, bizId, comment)
```

**为什么用「实例是否还存在」判断流程结束**，而不是在 BPMN 里挂 end listener：少一个要部署进每个流程定义的东西，也少一处"监听器没生效"的排查面。

**并发两个请求完成同一 task**：Flowable 抛 `FlowableOptimisticLockingException`，在引擎里统一捕获转成 30002「该审批已被他人处理」。

---

## 7. 单据侧接入（不动状态机）

### 7.1 依赖方向

`workflow` 不能依赖 `purchase/sales/inventory`，业务模块要调 `workflow.start()`。解法与 M12-K 的 `common.spi` 同构：

```
common.spi.ApprovalCallback          // bizType() / onApproved(bizType, bizId) / onRejected(bizType, bizId, comment)
common.spi.ApprovalCallbackRegistry  // 注入 List<ApprovalCallback>，按 bizType 取
workflow.ApprovalEngine              // 依赖 common，通过 registry 回调
purchase/sales/inventory             // 依赖 workflow + 实现 ApprovalCallback
```

依赖单向：业务模块 → workflow → common。

### 7.2 每个单据 service 拆两半

**三类单据两种形状**，接入时不能一刀切：

```java
// ① PR / PO / SO：有独立 submit，提交与审批是两个人干的两件事
public void submit(Long id) {
    Doc doc = requireDoc(id);
    transition(doc, "DRAFT", "REJECTED", "SUBMITTED");
    approvalEngine.start(bizType(), id, doc.getDocNo(), amountOf(doc), sourceOf(doc));  // 无规则啥也不做
}
public void approve(Long id) {
    if (approvalEngine.findRunning(bizType(), id) != null) {
        approvalEngine.approve(bizType(), id, null);   // 有在途流程：完成我这一步
    } else {
        markApproved(id);                              // 没规则：老路径，一次落地
    }
}
public void reject(Long id, String comment) {
    if (approvalEngine.findRunning(bizType(), id) != null) {
        approvalEngine.reject(bizType(), id, comment);  // 意见必填
    } else {
        markRejected(id, comment);
    }
}

// ② 入库 / 出库 / 盘点 / 调拨 / 状态转移：老链路只有 DRAFT→APPROVED 一跳，
//    「首次点审核」既可能是发起、也可能直接落地，所以按状态与在途流程分流
public void approve(Long id) {
    Doc doc = requireDoc(id);
    if (approvalEngine.findRunning(bizType(), id) != null) { approvalEngine.approve(...); return; }
    if (!"DRAFT".equals(doc.getStatus())) { markApproved(id); return; }   // 没规则，老路径
    if (!approvalEngine.start(bizType(), ...)) { markApproved(id); return; }  // 起了流程就当提交
    doc.setStatus("SUBMITTED"); docMapper.updateById(doc);               // 停在待审
}

// ③ 落地（原 approve 方法体），也是 ApprovalCallback 的实现
public void markApproved(Long id) { transition(doc, "SUBMITTED", "APPROVED"); ... }  // ②类还接受 DRAFT
public void markRejected(Long id, String comment) { ... }
```

**必须保住系统代审那条路**：M15 质量放行的 `InvStatusTransferService.approve()` 是程序自动调用，改成走流程会让自动放行静默变成待审批。所以 `approve(id)` ＝人工入口走流程、`markApproved(id)` ＝真状态落地，**M15 改调 `markApproved`**，注释写明「系统代审，不经审批流」。只改这一处调用方（测试 #22 专测）。

### 7.3 单据列表显示审批进度（不进业务表）

9 张业务表**不加任何列**。列表的「审批进度」用 `@TableField(exist=false)` 展示字段（`approvalStatus` / `approvalStep` / `approvalSteps`）+ 一次批量查 `sys_approval_link`（`biz_type + biz_id in (...)`，`CHUNK=500`）回填，与 M29 的 `fillPromises` 同一范式。

进度里的"当前第几步"查 `ACT_RU_TASK` 会多一次跨库（其实同库但另一套表）查询；简化做法：把 `stepIndex` 记在 `link.current_step`，审批完成时同步 +1。**这个字段是冗余**，但列表页要一次查 50 行单据的进度，为每行查一次 Flowable 表不可接受。

---

## 8. 接口

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/workflow/rules` | `sys:approval` | 规则列表（按 bizType/enabled 筛） |
| GET | `/api/v1/workflow/rules/{id}` | `sys:approval` | 详情（含 steps） |
| POST | `/api/v1/workflow/rules` | `sys:approval` | 新建（body 含 steps） |
| PUT | `/api/v1/workflow/rules/{id}` | `sys:approval` | 修改（整体替换 steps） |
| DELETE | `/api/v1/workflow/rules/{id}` | `sys:approval` | 逻辑删 |
| POST | `/api/v1/workflow/rules/{id}/status` | `sys:approval` | 启用/停用 |
| GET | `/api/v1/workflow/todos` | 登录即可 | 待我审批（分页，含单号/金额/提交人/第几步） |
| GET | `/api/v1/workflow/todos/count` | 登录即可 | 待办数（顶栏红点） |
| GET | `/api/v1/workflow/instances` | 登录即可 | 按 `bizType + bizId` 查审批历史（流程状态 + 每步） |
| POST | `/api/v1/workflow/tasks/{id}/approve` | 各单据 `xxx:audit` | 通过（`comment` 可选） |
| POST | `/api/v1/workflow/tasks/{id}/reject` | 各单据 `xxx:audit` | 驳回（`comment` 必填） |

**待办箱不设权限码**：它只返回"你自己所属角色正在待办"的任务，数据边界天然由角色决定；再加 `workflow:todo` 只会制造"新角色忘了勾就看不到待办"的运维事故。

**审批动作是双条件**（C5）：`xxx:audit` 权限 ∩ 当前步骤角色。`biz_type → 权限码` 用固定映射表，写死在引擎里并注释"新增单据类型要同步改两处"。

**待办查询不做 `ACT_RU_TASK JOIN sys_approval_link`**：Flowable 的表与我们的表在同一个库，但 join 会同时面对两套租户条件（Flowable 用 `TENANT_ID_`，我们用 `tenant_id`）。做法是「先按 `candidateGroupIn(我的角色 code) + taskTenantId` 查 task，再按 `processInstanceId in (...)` 批量查 link，内存合并」。

---

## 9. 前端

1. **审批规则页** `/system/approval-rules`：列表（单据类型 / 来源 / 金额区间 / 优先级 / 步数 / 状态）+ 编辑弹窗（基本信息 + 步骤表：序号、步骤名、审批角色）。
2. **待办箱** `/workflow/todos`：列表（单号、单据类型、金额、提交人、提交时间、当前第几步/共几步）+「通过」「驳回」（驳回必填意见）+ 点单号跳对应单据页（`bizType → route` 映射）。
3. **单据详情抽屉**：「审批记录」区块（`GET /workflow/instances`），显示每一步的步骤名、审批人、动作、时间、意见。
4. **顶栏待办红点**：60 秒轮询 `/workflow/todos/count`，不做推送。
5. **单据列表**：「审批」列（无规则/已通过不显示，在途显示「2/3」）。

---

## 10. 口径清单

- **C1 状态机不变**：审批不引入新单据状态，在途期间单据仍是 `SUBMITTED`。
- **C2 审批进度不进业务表**：9 张表零迁移，列表进度走展示字段 + 批量回填（`link.current_step` 冗余一份）。
- **C3 无匹配规则 = 不起流程、单据停 `SUBMITTED` 等人点「通过」**（v2 口径，v1 的「直接自动通过」已废弃）。
  理由两条：① 语义上「提交」和「审核」不该由同一个人在一步里完成——没配规则不等于「免审」，
  而是「没有审批链要走」，仍要有人点一次；② 一改就自动通过会让 200 例既有测试（断言 `submit → SUBMITTED`）
  与 MES 推送单（`createFromSystem`）全部改变行为。落地形态：`submit` 只调 `engine.start`，
  不判断返回值；没规则时引擎不建 link、不起实例，单据就停在 `SUBMITTED`；
  有 `xxx:audit` 权限的人点「通过」时走 `findRunning == null` 分支直接 `markApproved`——即接入审批前的老路径。
  **只有一跳的单据（入库/出库/盘点/调拨/状态转移）例外**：它们没有独立 submit，首次点「审核」时
  `start` 返回 false 才直接落地（否则这类单据会永远停在无人可点的 `SUBMITTED`）。
- **C4 `source` 三值**：`ALL` / `MANUAL` / `EXTERNAL`，MES 推送算 `EXTERNAL`，手工建单算 `MANUAL`。
- **C5 审批人是双条件**：`xxx:audit` 权限 ∩ 当前步骤角色。
- **C6 或签不做出会签**：同角色任一人审批即生效（`candidateGroups` 不设 assignee），并发靠 Flowable 的 `REV_` 乐观锁。
- **C7 禁止自审**（硬规则，不给开关）：提交人不能审自己提交的流程，报 10003。若某步骤只有提交人一个角色成员，该单会卡住——报错文案要说明「请联系管理员调整审批规则」，不能让用户对着一个点不动的按钮猜。
- **C8 驳回必填意见**：无意见的驳回等于没驳回。
- **C9 驳回终止整个流程**：`deleteProcessInstance(reason)`，历史保留；单据转 `REJECTED`（现有逻辑，可改可删可重提）。
- **C10 重提走新流程**：`REJECTED → SUBMITTED` 时旧 link 保持 `REJECTED` 不动，新建 link 与流程实例。历史两条都在。
- **C11 金额/步数/规则名是提交时快照**：存在 `link` 上，规则改了不影响在途；更彻底的是流程定义 key 也随步骤链变化（§5.2），连"步骤变了"都不会影响在途。
- **C12 最后一步的业务落地与审批同事务**：`onApproved` 抛异常（如销售出库库存不足 30001）→ `complete` 一起回滚，任务仍待办。**审批通过但业务没落地不算通过**。
- **C13 审批中不改单**：`SUBMITTED` 下 `update()` 已拒绝，无需新增守卫。**不做"撤回"**——撤回会把已发生的审批记录变成"没发生过"，要改走 `close`（作废）+ 重开单。
- **C14 单据作废（close）时流程一并作废**：`deleteProcessInstance("单据作废")`，link 标 `CANCELLED`。
- **C15 名称全部冗余**：`link.rule_name` / `link.submitter_name`、`ACT_HI_TASKINST.NAME_`（步骤名随 BPMN 存进去）、`ACT_HI_ACTINST.ASSIGNEE_`。用户改名、角色删除、规则重构后历史仍是当时的样子。
- **C16 规则最多 5 步、金额区间左闭右开**：超过 5 步报 10001。用限制卡住设计缺陷，不靠"相信用户会配得合理"。
- **C17 无金额单据只能配无金额门槛的规则**：出库/盘点/调拨/状态转移金额恒 0，配「≥5000 要审」永不生效；要么配 `min=0, max=NULL` 全量审，要么不配。规则页要有提示文案。
- **C18 流程定义按租户部署且幂等**：实测不带 `tenantId` 部署会导致启动时报定义不存在。
- **C19 Flowable 的表不归 Flyway**：`database-schema-update=true`，47 张（`act_` + `flw_`）由引擎自管，写进 `AGENTS.md` 作为原则的唯一例外。
- **C20 关掉 async executor**：`flowable.async-executor-activate=false`。审批链只有 `userTask`，没有定时器/异步任务，开着只是每 10 秒空转轮询 `ACT_RU_JOB`。将来要用边界定时器或异步 service task 时再打开。

---

## 11. 测试

### 11.1 用例清单（`ApprovalWorkflowTest`，预计 24 例）

| # | 用例 | 覆盖 |
|---|------|------|
| 1 | 无规则 → `submit` 后仍 `SUBMITTED`，再点通过才 `APPROVED` | C3 v2 |
| 2 | 单步规则 → 提交后单据仍 `SUBMITTED`，link `RUNNING/1` | C1 |
| 3 | 单步通过 → 单据 `APPROVED` + 历史里记审批人与时间 | 主链路 |
| 4 | 两步规则 → 第一步通过后仍 `SUBMITTED`，`current_step=2` | 逐步推进 |
| 5 | 两步 → 第二步通过才 `APPROVED` | 主链路 |
| 6 | 金额落第二档 → 命中不同步数的规则 | §5.1 |
| 7 | 金额 = `min` 命中 / = `max` 不命中 | C16 左闭右开 |
| 8 | 同 priority 同 source 区间重叠（`[0,∞)` + `[5000,∞)`）→ 保存被拒（10001，**应用层**校验，唯一索引管不了） | §4.1 |
| 9 | 不同 priority 重叠 → 保存成功，取 priority 小的 | §4.1 |
| 9b | 完全相同的两条 `[0,NULL)` → 唯一索引兜住（并发双写） | §4.1 |
| 10 | 同角色第二人审同一任务 → 30002 | C6 |
| 11 | 提交人自己审 → 10003 | C7 |
| 12 | 有 `audit` 权限但角色不符 → 10003 | C5 |
| 13 | 角色相符但无 `audit` 权限 → 10003 | C5 |
| 14 | 驳回无意见 → 10001 | C8 |
| 15 | 驳回 → 单据 `REJECTED`，历史 `DELETE_REASON_` 可读 | C9 |
| 16 | 驳回后重提 → 新 link + 新实例，旧 link 仍 `REJECTED` | C10 |
| 17 | `source=MANUAL` 的规则不拦 MES 推送单 | C4 |
| 18 | 最后一步通过但业务落地失败（出库库存不足）→ 流程与单据都回滚，任务仍待办 | C12 |
| 19 | 单据 `close` → 流程被删除、link `CANCELLED` | C14 |
| 20 | 待办箱只回「当前人角色正在待办」的任务，跨单据类型 | §8 |
| 21 | 未登录查待办 → 401 | §8 |
| 22 | M15 质量放行仍**直落**：配「状态转移单全量两级审批」后调放行接口，转移单直接 `APPROVED` | §7.2 回归 |
| 23 | 两条「无上限」规则同优先级重叠 → 应用层拦住（单靠唯一索引会因 NULL 失效） | §4.1 |
| 24 | 同一单据并发两次 `submit` → 一个成功、一个 30002（`link` 部分唯一索引） | §4.1 |

### 11.2 测试基类要处理的两件事

`PostgresIntegrationTest` 是 static 单例容器 + `@BeforeEach` TRUNCATE 所有非 KEEP 表。引入 Flowable 后：

1. **`ACT_*` / `flw_*` 表加进 KEEP 不清**：清空它们会让引擎内存里的流程定义缓存与库不一致（缓存认为已部署，库里没有），表现为"测试 A 通过、测试 B 报定义不存在"。
   **更要命的**：`flw_*` 那 8 张表由 Liquibase 建，changelog 表是 `flw_ev_databasechangelog`。如果只排除 `act_` 前缀，这张 changelog 表会被清掉而 `flw_event_deployment` 等实体表还在，第二个 Spring 上下文重放 changeset 直接报 `relation "flw_event_deployment" already exists`，**32 个测试类集体 error**。排除规则：`act_` / `flw_` / `databasechangelog` 三前缀。
2. **测试内每次用唯一流程 key**（key 后缀加随机串，或直接部署到独立租户 id）：保证用例之间不共享流程定义，避免"上一条用例部署的 key 让这条用例走了缓存"。

另外每个 `@SpringBootTest` 会初始化 Flowable 引擎，全量 201 例的耗时预计增加 60–120 秒，可接受但要预期。

---

## 12. 自审

**Q1 为什么 v1 主张自研、现在改主意**：v1 的顾虑（47 张表、多租户两套体系、日志与体积）都是真的，但它们都是**一次性成本**；而"将来要做复杂审批"是**持续收益**。实测证明这些成本都能压住（§3.3/3.4），所以选收益。

**Q2 引入 Flowable 会不会让简单的事变复杂**：会，但复杂度被关在 `workflow` 模块内。业务侧只看到 `ApprovalEngine.start/approve/reject/cancel` 四个方法，与 v1 完全一致；规则配置界面也一致。**用户不会看到 BPMN，也不会看到 ACT_ 表**。

**Q3 为什么还要自建三张表，全交给 Flowable 不行吗**：`sys_approval_rule/step` 是配置，Flowable 没有对应概念（它要 BPMN）；`sys_approval_link` 承担 Flowable 给不了的「一张单只能有一个在途流程」的唯一约束和「按单据秒查实例」。其余全交给引擎。

**Q4 `ACT_*` 不自管会不会出问题**：会有一个具体风险——`database-schema-update=true` 在表结构已存在但版本不匹配时可能改建表。生产环境应显式配 `flowable.database-schema-update=true` 只在首次用，稳定后改 `false` 并用引擎自带的 upgrade 脚本。这个取舍写进部署文档。

**Q5 日志被刷屏怎么办**：`mybatis-plus.configuration.log-impl` 从 `StdOutImpl` 改 `Slf4jImpl`，并把 `org.flowable` 包压到 WARN、`com.yichen.*.mapper` 开到 DEBUG（开发期）。这会改变现有开发时的 SQL 打印方式，需要在 `AGENTS.md` 记一笔。

**Q6 规则改完在途单据怎么办**：流程定义 key 随步骤链变化（§5.2），在途跑旧定义、新单走新定义，无需迁移。金额变了同理（快照在 `link`）。

**Q7 角色被删了怎么办**：`step.role_id` 引用角色，角色删了该步骤无人可审、单据卡死。`RoleService.delete` 加校验：被启用规则引用则拒绝并点名规则。

**Q8 待办箱会不会因 Flowable 查询太慢**：`ACT_RU_TASK` 上是 `TENANT_ID_ + ASSIGNEE_/candidate` 的索引查询，量级每人每天几十条。分页用 `listPage`。可接受。

**Q9 为什么不用 Flowable 的 `taskCandidateGroup` 之外的身份体系**：Flowable 自带 `ACT_ID_*` 用户/组表，但我们已有 `sys_user/sys_role`，同步是负担。做法是只用 `candidateGroups` 存角色 code，身份校验全在我们这边——`ACT_ID_*` 表允许为空。这条要写进实现注释，否则后来者会以为"为什么 ACT_ID_USER 是空的"。

**Q10 M15 自动放行怎么改**：`approve()` 走流程、`markApproved()` 落地，M15 改调后者。**如果漏改，质量放行会静默变成待审批**——本次最大回归风险，测试 #22 专门覆盖。

**Q11 为什么不批量审批**：批量会让"逐级把关"退化成一次点击，且部分失败的语义难解释。第一版一条一条审。

**Q12 真机验收怎么造数**：配一条「采购订单 ≥1 元两级审批」（角色用 ADMIN + WAREHOUSE）→ 建采购订单 → 提交 → 两个角色各审一次 → 核对单据状态与 `ACT_HI_*` 留痕 → 再配一条 `source=MANUAL` 的规则验证 MES 推送单不被拦。

---

## 13. 明确不做（第一版）

会签/加签/转办/委托、条件分支与并行网关、BPMN 图形化设计器、按组织上级审批（`sys_org` 无负责人字段）、超时催办与升级、代理审批、消息通知、移动端审批、批量审批、审批意见模板、撤回（C13）、按明细合计算出库/盘点/调拨的金额门槛、审批规则的条件表达式（按供应商/客户/仓库/物料类别）、Flowable 的 `ACT_ID_*` 身份同步。

---

## 14. 交付计划

| 步骤 | 内容 |
|------|------|
| 1 | ~~日志降噪~~ **已完成**：`StdOutImpl → Slf4jImpl`、关 async executor、`org.flowable` 压 WARN；测试基类排除 `act_/flw_/databasechangelog`；既有 200 例全绿，真机启动日志 97 行、`ACT_RU_JOB` 0 次 |
| 2 | ~~V41 建 3 张表 + 权限种子~~ **已完成**：3 张表 + 表达式唯一索引 + 权限 `sys:approval`(id=129) + 菜单（挂系统管理 sort 6）+ ADMIN 授权；真库迁移成功，索引行为已实测（见 §4.1） |
| 3 | ~~引擎核心~~ **已完成**：`common.spi.ApprovalCallback`/`ApprovalBizType`/`ApprovalRolePort`/`UserDisplayPort`/`ApprovalRoleUsagePort`；`workflow` 模块实体 3 张 + Mapper + `ApprovalRuleService`（CRUD、重叠校验、匹配排序）+ `ApprovalEngine`（按租户部署 BPMN、start/approve/reject/cancel、待办、历史留痕）+ 两个 Controller；`ApprovalEngineTest` 17 例全绿（见 §15） |
| 4 | ~~8 类单据接入~~ **已完成**：PR/PO/采购入库/SO/销售出库/盘点/调拨/状态转移共 8 类接审批链，M15 调用方改 `markApproved`；3 个业务模块各一个 `ApprovalCallback`；`ApprovalIntegrationTest` 14 例全绿；`SysRoleService.deleteRole` 补上规则引用校验（见 §15.2） |
| 5 | ~~前端~~ **已完成**：规则页 `/system/approval-rules`、待办箱 `/workflow/todos`、8 类单据详情抽屉统一 `ApprovalTrace`、顶栏待办红点、驳回改「弹意见输入」；21 项浏览器断言全过（见 §15.3）。**列表审批列不做**：状态列已表达「已提交=待审」，再加一列会让 11 列的台账超宽（见踩坑「新增列表列要先算总宽」） |
| 6 | ~~测试~~ **已完成**：`ApprovalEngineTest` 17 + `ApprovalIntegrationTest` 14 = 31 例（真实 PG18 + 真 Flowable），全量 **231/231** 绿 |
| 7 | ~~真机~~ **已完成**：两条 PO 规则（≥5 万两级 / ≥8 万三步）+ 冒烟账号 `test_approver`，21 项接口断言全过（见 §15.2）。MES 推送单的来源过滤在 §15.2 用例 5/6 已覆盖（单测级），真机 MES 联调留待下次 MES 侧改动一并核对 |
| 8 | ~~浏览器回归~~ **已完成**：CDP + 系统 Edge，21 项断言全过、0 JS 错误（见 §15.3） |
| 9 | ~~文档~~ **已完成**：`AGENTS.md`（M30 段落 + 踩坑 20/24/29~33）、`progress-log.md`（步骤 1~5 分段）、本文件 §15.1~15.3、`docs/images/m30-*.png` 4 张 |

**风险最高的四处**：① M15 自动放行被误拦（Q10）；② 10 个既有 `approve` 入口语义被改坏（出库扣库存、入库记账、发票联动）；③ 流程定义部署与事务的配合（部署失败要让整个提交回滚）；④ 测试基类清空 `flw_*` 与 Liquibase changelog 导致的 schema 重建失败（步骤 1 已踩到并修好）。

---

## 15. 验收记录

### 15.1 步骤 3：引擎核心（2026-12-20）

**新增文件（20 个）**

| 模块 | 文件 | 作用 |
|------|------|------|
| common | `spi/ApprovalCallback` | 单据侧落地回调（`onApproved`/`onRejected`），由业务模块实现 |
| common | `spi/ApprovalBizType` | 8 类单据类型 + 来源常量，业务与 workflow 共用，避免业务模块为了常量依赖 workflow |
| common | `spi/ApprovalRolePort` | 角色只读需求（用户角色、按 id 取、全量） |
| common | `spi/RoleRef` | 角色的最小视图（id/code/name） |
| common | `spi/UserDisplayPort` | 用户显示名（提交人/审批人姓名快照） |
| common | `spi/ApprovalRoleUsagePort` | 「这个角色还被哪些规则当审批人」，删角色前拦一道 |
| system | `service/impl/ApprovalRolePortImpl` | 用 `SysRoleMapper`/`SysUserRoleMapper` 实现角色视图 |
| system | `service/impl/UserDisplayPortImpl` | 姓名优先、退回登录名 |
| workflow | `entity/SysApprovalRule`/`SysApprovalStep`/`SysApprovalLink` | 对齐 V41 三张表 |
| workflow | `mapper/SysApprovalRuleMapper` 等 3 个 | MyBatis-Plus BaseMapper |
| workflow | `support/BpmnBuilder` | 拼极简 BPMN（start → userTask×N → end），XML 特殊字符转义 |
| workflow | `support/ApprovalCallbackRegistry` | bizType → 回调；重复注册直接启动失败 |
| workflow | `support/ApprovalSupport` | 单据类型 → 中文名 / 审批权限码 / 流程定义 key（FNV-1a 折叠步骤链） |
| workflow | `service/ApprovalRuleService` + impl | CRUD、区间重叠校验、匹配排序、步骤整体替换 |
| workflow | `service/ApprovalEngine` + impl | start/approve/reject/cancel、待办、留痕 |
| workflow | `service/impl/ApprovalRoleUsagePortImpl` | 按 roleId 反查规则 |
| workflow | `controller/ApprovalRuleController` | `/api/v1/workflow/rules`（`sys:approval`）+ `/options` |
| workflow | `controller/ApprovalController` | `/api/v1/workflow/todo`、`/{bizType}/{bizId}/state|approve|reject` |
| workflow | `dto/TodoTaskView`/`ApprovalRecordView`/`ApprovalStateView`/`ApprovalRuleRequest` | 展示与请求 DTO |

**改动**：`yichen-erp-workflow/pom.xml` 加 `yichen-erp-framework`（`TenantContext` + 传递的 `spring-boot-starter-web`）。

**实测验证（`ApprovalEngineTest`，17 例，真实 PG18 + 真 Flowable）**

| # | 用例 | 结论 |
|---|------|------|
| 1 | 无匹配规则 | 不起流程、不建 link（C3） |
| 2 | 金额左闭右开 | 49999.99 不命中、50000 命中 |
| 3 | 来源过滤 | MANUAL 规则不吃 EXTERNAL，ALL 全吃（C4） |
| 4 | 优先级 | 金额重叠时取 priority 更小的规则 |
| 5 | 起流程 | link RUNNING + 定义按租户部署 + 实例在跑（C18） |
| 6 | 重复提交 | 30002（部分唯一索引兜住，C25 踩坑） |
| 7 | 待办箱 | 只给当前步骤角色的其他人，自己提交的不出现（C7） |
| 8 | 待办箱 | 无 audit 权限的人看不到该类单据（C5 双条件） |
| 9 | 单步通过 | link APPROVED + 回调落地一次（C12） |
| 10 | 两级链 | 第一步后 currentStep=2 且不回调，第二步才回调 |
| 11 | 禁止自审 | 提交人自己点通过 10003（C7） |
| 12 | 角色不匹配 | 同公司其他人也审不了 10003 |
| 13 | 驳回 | 无意见 10001；有意见则 REJECTED + 历史 deleteReason 留原因 + 回调收到意见（C8/C9） |
| 14 | 作废 | 实例被删、link CANCELLED、不回调（C14） |
| 15 | 区间重叠 | 同 priority 被拒、改 priority 后放行（V41 唯一索引挡不住的那条） |
| 16 | 清空上限 | `updateById` 跳过 null 的坑，改 `lambdaUpdate().set` 真写 null |
| 17 | 角色被删 | 提交时明确报「角色已被删除」，而不是静默不起流程 |

**真机接口冒烟**（18080，admin）

- `GET /api/v1/workflow/todo` → `data: []`
- `GET /api/v1/workflow/rules/options` → 8 个单据类型 + 3 个来源 + 现有 3 个角色
- `POST /api/v1/workflow/rules` 建 5 万以上两级规则 → 成功；同 priority 的 8 万规则 → `10001 与同级规则…重叠`；改 priority=10 → 成功
- 上限小于下限 / 六步 → 均 `10001`
- 启动日志 78 行、health UP、doc.html 200

**两条被测出来的实现约束（已写进代码注释）**

1. **Mockito 在本机 Java 25 上不能 mock `ApprovalCallbackRegistry`**：`@MockBean` 会让整个 Spring 上下文加载失败（`Mockito cannot mock this class`，inline mock 改造 `java.lang.Object` 失败）。测试改用 `@TestConfiguration` + 真实现记录类。
2. **测试里的角色 id 不能用真机值**：Testcontainers 是空库 + Flyway 种子，只有 `ADMIN`（V2 建，`tenant_id=1`）；且 **`sys_role` 不在租户忽略清单**，插入必须写 `tenant_id=1`，否则 `selectById` 被拦截器拼条件查不到。admin 用户 id 也要从库里查（雪花，每次建库都不同）。

### 15.2 步骤 4：8 类单据接入审批链（2026-12-20）

**接入清单（8 类，发票不接）**

| bizType | Service | 形状 | 金额口径 |
|---|---|---|---|
| `PURCHASE_REQUISITION` | `PurchaseRequisitionService` | ①（独立 submit，`createFromSystem` 只 start） | `totalAmount` |
| `PURCHASE_ORDER` | `PurchaseOrderService` | ① | `totalAmount` |
| `PURCHASE_RECEIVE` | `PurchaseReceiveService` | ②（首次点审核＝发起） | 明细合计 |
| `SALES_ORDER` | `SalesOrderService` | ① | `totalAmount` |
| `SALES_DELIVERY` | `SalesDeliveryService` | ② | 明细合计 |
| `INV_CHECK` | `InvCheckService` | ② | `Σ|差异|×单价`（盘盈盘亏绝对值） |
| `INV_TRANSFER` | `InvTransferService` | ② | `Σ数量×单价` |
| `INV_STATUS_TRANSFER` | `InvStatusTransferService` | ②（M15 走 `markApproved`） | 恒 `0`（C17） |

**新增文件**：`purchase/support/PurchaseApprovalCallback`、`sales/support/SalesApprovalCallback`、`inventory/support/InventoryApprovalCallback`（各覆盖本模块多类单据，`bizTypes()` 一次声明、`switch` 分发）、`workflow/dto/ApprovalActionRequest`（`{comment}`）、`ApprovalIntegrationTest`。

**改动**：3 个业务模块 `pom.xml` 加 `yichen-erp-workflow`；`ApprovalCallback` 加 `default List<String> bizTypes()` 且 `onApproved/onRejected` 首参 `bizType`（一个模块一个回调类，否则要写 8 个几乎一样的类）；`ApprovalCallbackRegistry` 改 `ObjectProvider` 懒解析（见下方踩坑 1）；`ApprovalSupport.auditPermission` 未知类型返回 `unmapped:<bizType>`；9 个 Controller 的 `reject` 收 `@RequestBody(required=false) ApprovalActionRequest`；`OpenApiQualityReleaseService` 改调 `markApproved`。

**实测验证（`ApprovalIntegrationTest`，14 例，真实 PG18 + 真 Flowable + 真实 Service）**

| # | 用例 | 结论 |
|---|------|------|
| 1 | PO 无规则 | `submit → SUBMITTED` 且无 link；再点通过才 `APPROVED` 并落 `auditor_id`（C3 v2） |
| 2 | PO 两级规则 | 一审后仍 `SUBMITTED`、`current_step=2`；二审才 `APPROVED`，`auditor_id` = 最后一步审批人 |
| 3 | PO 驳回 | `REJECTED`，`state.rejectReason` 能读出「单价偏高，重新谈」 |
| 4 | PO 作废 | `CLOSED` + 在途实例被删 + link `CANCELLED`（C14） |
| 5 | PR（MES 推送）命中 `EXTERNAL` 规则 | `SUBMITTED` 且起流程（C4） |
| 6 | 只配 `MANUAL` 规则 | MES 推送单不起流程（来源过滤生效） |
| 7 | SO 配规则 | 审批后才 `APPROVED` |
| 8 | 销售出库配规则 | 待审期间库存 10 件不动；通过后才扣到 6 件 |
| 9 | 采购入库无规则 | 点一次审核直接过账，库存 3 件 |
| 10 | 采购入库配规则 | 待审期间无台账行（不入库）；通过后入库 3 件 |
| 11 | 库存调拨配规则 | 待审期间调出仓仍 8 件、调入仓无台账 |
| 12 | M15 质量放行 | 配了状态转移规则也 `APPROVED`、不建 link（系统代审走 `markApproved`） |
| 13 | 走流程时驳回无意见 | `10001`，单据仍 `SUBMITTED`（C8） |
| 14 | 删角色被规则拦住 | 角色被规则引用时 `10001` 且角色还在；规则删掉后可删 |

**五条被测出来的实现约束**

1. **构造注入回调列表会成环**：`engine → registry → PurchaseApprovalCallback → PurchaseOrderService → engine`，Spring 直接 `BeanCurrentlyInCreationException`，13 例全挂（上下文加载失败）。改 `ApprovalCallbackRegistry` 注入 `ObjectProvider<ApprovalCallback>`，把解析推迟到第一次 `require()`（审批到最后一步）——那时 Bean 全就绪。启动期一律不碰回调，`has()` 也走懒解析。
2. **测试用的假回调必须换专属 bizType**：真实 8 类都注册了回调，`ApprovalEngineTest` 再用 `PURCHASE_ORDER` 会「重复注册」启动失败。改成 `ApprovalBizType.TEST_APPROVAL`（**刻意不进 `ALL`**，规则页下拉不出现），对应权限码取 `ApprovalSupport.auditPermission` 的 `unmapped:TEST_APPROVAL`（任何角色都不会持有，语义正好是「未知类型谁也审不了」）。`ApprovalRuleServiceImpl.normalize` 的 bizType 白名单必须为它单独放行，否则「不支持的单据类型：TEST_APPROVAL」会把 17 例引擎用例全判死。
3. **`approve` 不能对 `DRAFT` 单直接调**：PO/SO 的 `markApproved` 只接受 `SUBMITTED`，测试造数必须 `submit` 后再 `approve`；而入库/出库/盘点/调拨/状态转移的 `markApproved` 额外接受 `DRAFT`（老链路一跳）。写测试时先把这两类形状分清，否则全是「单据状态为 DRAFT，不允许流转到 APPROVED」。
4. **两个审批测试类不能共用角色 code**：`sys_role` 在基类 KEEP 清单里（跨类不清），而「幂等插入」是按 `code` 判重的——`ApprovalEngineTest` 与 `ApprovalIntegrationTest` 都用 `TEST_WAREHOUSE` 时，先跑的那个插进去，后跑的插入被跳过、却仍拿自己写的 id 去建规则，报「第 1 步的角色不存在」。两条解法一起用：**各自用独立 code**（`TEST_WAREHOUSE` / `TEST_APPR_INT_WH`）+ **插完按 code 回查真实 id**。凡是「测试自己造 + 基类保留」的主数据，都按这个套路写。
5. **出库/入库「首次点审核」就是发起，所以发起人不能同时是审批人**：用同一个账号先点审核再审批，会被 `assertNotSubmitter` 拦成 10003（C7 起作用，不是 bug）。测试里发起用 `SUBMITTER`、审批用 `APPROVER`。

**另外两个容易踩的事实**：库存状态是 `inv_stock` 上的**列**（`quantity` 非限制 / `qc_qty` 质检 / `blocked_qty` 冻结，对标 SAP MARD），没有 `stock_status` 列，造假数据要搬列，不是 UPDATE 一个状态字段；`qc_qty` 不参与可用量，所以状态转移「QC→非限制」前后 `quantity` 从 0 变 5 才算真放行。

#### 角色删除前的引用校验（同批补齐）

`SysRoleServiceImpl.deleteRole(roleId)` 取代 controller 里的 `removeById`：`ObjectProvider<ApprovalRoleUsagePort>` 可选注入，`countRuleReference(roleId) > 0` 时抛 `10001 该角色仍是审批规则的审批人：<规则名>，请先调整规则`。**停用的规则也算引用**——停用随时会被启用，启用后同样让单据提交失败。role 逻辑删除前先清 `sys_role_permission`，避免残留绑定。workflow 模块没装时 `getIfAvailable()` 为 null，按「无引用」放行（不因为审批没装就删不了角色）。新增用例「角色仍被规则当审批人时删不掉；规则删掉后可以删」——测试用**专用临时角色**，不能借 `roleId`：本类其他用例依赖它，删掉后 `@BeforeEach` 的按 code 幂等插入会因「已逻辑删除的行存在」而跳过，后续用例的角色就悬空了。

#### 真机接口冒烟（18080，admin + `test_approver`，21 项全过）

真机已有两条 `PURCHASE_ORDER` 规则（≥5 万两级 priority=100、≥8 万三步 priority=10），冒烟账号 `test_approver` 绑定 ADMIN + WAREHOUSE 双角色，专门用来满足「非提交人 + 当前步骤角色」双条件。

| 段 | 断言 | 结论 |
|---|---|---|
| A 无规则（1 千元单） | 提交后停 `SUBMITTED`、无 link；点通过直接 `APPROVED` 且 `auditor_id` 落库 | 老链路零变化（C3 v2） |
| B 命中两级规则（6 万元单） | 提交后 `RUNNING 1/2`；提交人自审 `10003`；一级通过仍 `SUBMITTED`、`currentStep=2`；二级通过才 `APPROVED`，两步记录都带步骤名与审批人姓名 | 逐级推进 + 禁止自审 |
| C 驳回 | 无意见 `10001`；有意见 `REJECTED` 且 `state.rejectReason` 可读 | C8/C9 |
| D 作废 | `CLOSED` + 在途实例被删 + link `CANCELLED` | C14 |
| E 待办箱 | `GET /workflow/todo` 可用，回到历史遗留的 `SUBMITTED` 单（PO20261220-003） | 待办 = 「已提交未落地」 |

冒烟脚本踩到两处**接口形状**（不是缺陷，写前端时按此约定）：`GET /purchase/orders/{id}` 返回 `data.order` + `data.items`（订单嵌一层）；`GET /workflow/{bizType}/{bizId}/state` 的逐级明细字段是 **`records`**，动作值是 `APPROVED` / `REJECTED` / `PENDING` / `CANCELLED`（不带 `ACTION_` 前缀），当步未审的那条 `action=PENDING`。

### 15.3 步骤 5：前端（2026-12-20）

**新增文件（4 个）**

| 文件 | 作用 |
|------|------|
| `yichen-erp-ui/src/api/workflow.ts` | 规则 CRUD + `options`、待办、`state`、approve/reject，外加 `BIZ_ROUTES`（单据类型 → 前端路由，待办点单号跳过去） |
| `yichen-erp-ui/src/views/system/ApprovalRule.vue` | 规则页：列表（关键字/类型/状态筛选、金额区间、启停）、新建/编辑弹窗（类型+来源+金额区间+优先级+**最多 5 级步骤链**）、详情抽屉（步骤时间线）、删除 |
| `yichen-erp-ui/src/views/workflow/Todo.vue` | 待办箱：我的待办、通过（意见选填）、驳回（意见必填，弹窗内校验）、跳单据 |
| `yichen-erp-ui/src/components/ApprovalTrace.vue` | 单据详情抽屉里的审批记录（时间线 + 状态标签 + 第 N/M 步 + 驳回原因），`props: bizType / bizId`，`watch` 自动重拉 |

**改动**：`router`（2 条路由）、`layout/Index.vue`（侧栏「待办审批」+ 系统管理「审批规则」、顶栏 `el-badge` 待办红点 + 切页刷新、图标 `Stamp`）、`api/{purchase,sales}.ts` 三个 `reject*` 加 `comment` 参数、**8 个单据页**详情抽屉挂 `<ApprovalTrace>`（PO/PR/SO + 采购入库/销售出库/盘点/调拨/状态转移）、PO/PR/SO 的「驳回」改成弹意见输入（`ElMessageBox.prompt`）。

**页面截图**：`docs/images/m30-approval-rules.png`（规则页）、`m30-approval-todo.png`（待办箱）、`m30-approval-trace.png`（采购订单详情审批记录）、`m30-approval-reject.png`（驳回必填校验）。

**浏览器回归（CDP + 系统 Edge headless，`test_approver` 登录，21 项全过、0 JS 错误）**

| # | 断言 | 结论 |
|---|------|------|
| 1~2 | 待办箱列表有数据、汇总区渲染 | 通过 |
| 3 | 顶栏待办红点显示数字 | 通过 |
| 4~6 | 规则页加载真机 2 条规则、有新建按钮、金额区间文案 | 通过 |
| 7 | 规则详情抽屉显示审批步骤时间线 | 通过 |
| 8~10 | 采购订单按单号筛出 1 行、详情出现「审批记录」、作废单显示「已中断」 | 通过 |
| 11~12 | 用 admin 造一张 6 万元单并提交、新单出现在 `test_approver` 待办 | 通过 |
| 13~14 | 「通过」弹窗带意见输入、第一级通过后进入第二级仍留在待办 | 通过 |
| 15~16 | 单据详情出现「通过」+「待审批」两条记录、记录推进到第 2 步 | 通过 |
| 17~19 | 新建规则弹窗打开、保存成功并出现在列表、删除后消失 | 通过 |
| 20~21 | 驳回不填意见被拦下并提示「驳回必须填写意见」、弹窗不关闭 | 通过 |

**四条前端实现约束**

1. **`ElMessageBox.prompt` 取消会 reject，不 `catch` 就是 unhandled rejection**（控制台 `pageerror`，浏览器回归判红）。统一写 `const r = await ElMessageBox.prompt(...).catch(() => null)`，`if (!r) return`——**并且不能再用 `doAction(fn, row, '已成功')` 包装**，否则取消后照样弹「已驳回」。这类「弹框取消 = 什么都不做」的动作要独立的 `handleXxx`（`runLocked` 单独包）。
2. **驳回意见必须从前端传**：`POST /{id}/reject` 现在收 `{comment}`，走审批链时后端强制必填（`10001`）。三个 `reject*` API 都加了可选 `comment`，页面用 prompt 收集；有流程时前端不做必填校验，交给后端（一处口径）。
3. **`ApprovalTrace` 必须 `watch([bizType, bizId])` 而不是 `onMounted`**：同一个抽屉反复打开不同单据，组件不复用就永远显示第一张单的记录；`immediate: true` 让首次渲染就拉。拉取失败静默（`state = null`），详情不能因为审批记录 500 打不开。
4. **侧栏「待办审批」不放 permission**：待办箱对任何登录用户都有意义（有权限才有单），菜单用 `hasPermission(undefined) === true` 天然通过；「审批规则」挂 `sys:approval`。

**浏览器回归踩到的两处 DOM 事实**：Element Plus 的 `el-select` 下拉是**渲染在 body 下的 popper**，页面上会同时存在多个 `.el-select-dropdown`（历史的、别的字段的），按 `.el-select-dropdown__item` 全局取第一项会点到错误的选项（表现为「每一级都要选择审批角色」）——必须按 `getBoundingClientRect().height > 0` 过滤可见的那个；`el-message-box` 的校验提示在 `.el-message-box__errormsg`，不在 `.el-message`。
