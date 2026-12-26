# 客户信用放行（M103）设计：让「这一单先发」变成一张有期限的单据

> 状态：设计自审完成（Q1–Q14），待确认后开发
> 里程碑：M103｜迁移：V90｜新增页面：`/sales/credit-release`｜测试类：`CreditReleaseTest`
> 前置：M47 客户信用额度与逾期管控（V55）、M30 审批流（Flowable 引擎 + 规则层）

## 1. 为什么必须做

M47 把「额度 + 逾期」两道闸装上了，但只装了一半：**闸门只能通过「改客户主数据」来打开**。现实里最高频的动作是「这张单我已经答应了客户，先发，下不为例」——现在要满足它，只能去客户档案把 `credit_limit` 从 10 万调到 12 万，发完再调回来。

这件事有四个后果，每一个都在真机上可验证：

1. **没有到期概念**：调上去忘了调回来，客户就永久多了 2 万额度，下次超额不再报警。
2. **没有对象概念**：调额度是客户级的，放开的是「这个客户的所有单」，而老板签的其实只是「那一张 SO20261226-011」。
3. **没有责任人**：只留 `updated_by/updated_time`（M47 §11 明确不做额度变更历史表），事后查不出「谁批的、为什么」。
4. **没有审批**：销售自己就能改额度（若他有 `base:customer` 权限），所谓管控形同虚设。

对标看，这正是主流 ERP 里与「额度维护」并列的第二个动作：SAP 的 `VKM1`（被信用冻结的销售订单，由信用管理员**逐单**释放）、Oracle Order Management 的 `Credit Check` 结果 + 人工 `Release`、用友/金蝶的「信用特批」（挂在单据上、带有效期与审批）。**它们都不是「临时提额」，而是「给某张单发一张通行证」**——本里程碑做的就是这张通行证。

**与 M47 §11「不做超额特批审批流」的关系（必须先说清，否则看起来像自己推翻自己）**：M47 拒绝的是两件事——① 再建一套「特批」审批引擎；② 客户级临时提额。本里程碑两件都不做：审批**复用 M30 已有引擎**（新增一个 `bizType`，与报销单、序列号处置单同构），对象**钉死在一张销售订单上**、带到期日、到期自动失效。M47 的结论「处理方式是调额度或驳回」在只有这两种手段时是对的；缺的第三种手段就是 `VKM1` 式的单张放行，它比调额度更窄、比驳回更能成交。

## 2. 对标与取舍

| 能力 | SAP `VKM1` | Oracle OM | 用友/金蝶 | 本项目（M103） |
|---|---|---|---|---|
| 放行对象 | 单张销售凭证（`VBUK`/`VBAP` 级） | 单张订单 | 单据级特批 | **单张销售订单**（`order_id`） |
| 生效条件 | 信用管理员释放即生效 | 人工 Release | 审批通过 | **审批通过 + 未过期** |
| 到期 | 无（跟单据生命周期） | 无 | 有（特批有效期） | **有，必填，默认 7 天，上限 30 天** |
| 放行范围 | 该单据的额度检查 | 该订单 | 该单据 | **仅豁免「额度超限」一条**，见 D2 |
| 留痕 | 变更凭证 + 释放人 | 审核记录 | 特批单 | **一张单据**（单号、理由、申请人、审批人、有效期、状态） |
| 客户级临时提额 | 有（`FD32` 改额度） | 无 | 有 | **不做**（那才是 M47 拒绝的东西） |

**刻意不对齐的部分**：金额区间放行（「允许超 5 万以内」）、放行额度池（一次批 3 张单共享 5 万）、按物料/按仓库放行、信用保险与担保、自动续期。中小企业的现实是「一单一批、批完就完」。

## 3. 业务规则（五条）

- **R1 对象**：一张放行单 = 一个客户 + **一张销售订单**。跨订单不共享；客户级临时提额不做。
- **R2 只豁免额度**：命中生效放行单时，跳过 `CREDIT_LIMIT_EXCEEDED`（额度超限）这一条；**逾期阈值仍然生效**。理由见 D2。
- **R3 有效期内才生效**：`valid_until` 必填（当天含），建单默认今天 +7 天，上限今天 +30 天。到期**读时判定**，不回写状态。
- **R4 审批通过才生效**：`DRAFT`（草稿，不生效）→ `SUBMITTED`（在审，不生效）→ `APPROVED`（生效）。`REJECTED` 与 `CLOSED` 都失效。审批中途不生效，避免「先放行后驳回」的窗口。
- **R5 一单一张**：同一订单同一时刻至多一张 `SUBMITTED`/`APPROVED` 的放行单（部分唯一索引，见 §4）。

建单前置条件（不满足一律 `10001`，文案要说清差什么）：订单存在且状态 ∈ {`DRAFT`,`SUBMITTED`,`APPROVED`}（已 `CLOSED` 或已发完的单没有放行意义）；客户 `credit_limit > 0`（额度 0 = 不控，无单可放）；**当前确实超额**（`敞口 + 本单新增 > 额度`，或该订单已被额度闸拦下）——不超额的单子建放行单只会污染审计；**该客户不是被逾期阈值拦下的**（放行单不豁免逾期，建了也用不上，文案直接指向「催款核销或调大逾期阈值」）；`reason` 必填且 ≥ 4 字。

## 4. 数据模型（V90，一张表 + 三条权限）

```sql
CREATE TABLE IF NOT EXISTS sal_credit_release (
    id              BIGINT PRIMARY KEY,
    doc_no          VARCHAR(32)  NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    customer_id     BIGINT       NOT NULL,
    order_id        BIGINT       NOT NULL,
    order_doc_no    VARCHAR(32)  NOT NULL,
    release_amount  DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 建单时「超出额度」的快照
    order_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 建单时订单金额快照
    exposure_amount DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 建单时客户敞口快照
    limit_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 建单时客户额度快照
    reason          VARCHAR(200) NOT NULL,
    valid_until     DATE         NOT NULL,
    approved_at     TIMESTAMP,
    closed_at       TIMESTAMP,
    close_reason    VARCHAR(200),
    remark          VARCHAR(200),
    tenant_id       BIGINT       NOT NULL,
    version         INT          NOT NULL DEFAULT 0,
    created_by      BIGINT, created_time TIMESTAMP DEFAULT now(),
    updated_by      BIGINT, updated_time TIMESTAMP DEFAULT now(),
    deleted         BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_sal_credit_release_doc_no ON sal_credit_release (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE UNIQUE INDEX IF NOT EXISTS uk_sal_credit_release_active ON sal_credit_release (tenant_id, order_id) WHERE deleted = FALSE AND status IN ('SUBMITTED','APPROVED');
CREATE INDEX IF NOT EXISTS idx_sal_credit_release_order ON sal_credit_release (tenant_id, order_id);
```

- **四个 `*_amount` 是快照不是实时值**：它们唯一的作用是让审批人看见「当时超出多少、额度多少」——审批之后敞口会继续变，实时值反而说不清「为什么批」。
- **`status` 不含 `EXPIRED`**：过期是「`valid_until < today`」的派生结果，页面显示「已过期」标签即可。若把 `EXPIRED` 落库，就必须有一个定时任务去刷，而定时任务与读时判定必然出现一天的口径差（坑 75/77 的家族）。同一理由下 `uk_..._active` 也没法把过期排除——**所以命中判定必须同时看状态和日期，不能只查索引**（见 §5②）。
- **由此产生一个必须处理的后果**：过期单仍是 `APPROVED`，会**永久占着 `uk_..._active`**，同一订单再也建不了第二张放行单。处置放在**写路径**：建单时先查该订单 `APPROVED` 且 `valid_until < today` 的单，把它自动 `CLOSED`（`close_reason='已过期，被新单替代'`），再插新单。这样既不需要定时任务，也不会让用户看到「没法建单但列表显示已过期」的死结（Q5 展开）。
- **`doc_no`** 走 `RL + yyyyMMdd + 3 位`（`RL` = Release），生成器用 `selectMaxDocNoIncludeDeleted`（坑 17：逻辑删除会让当天最大号回退、下一张直接撞唯一索引）。**刻意不用 `CR`**：M102 的收款批是 `RC`，两者只差字母顺序，肉眼、口头、模糊搜索都会串号；`RL` 与库里既有前缀（`PR/PO/SO/SD/PW/RC/HX/PZ/YS/YF`）无冲突。
- 继承 `BaseEntity` 就要有 `doc_no/status/remark` 三列（坑 15），上面 DDL 已含。

权限（`biz:sales`，id 全部动态取号，坑 48）：

| code | 类型 | 名称 |
|---|---|---|
| `sales:credit-release` | MENU | 信用放行（`/sales/credit-release`） |
| `sales:credit-release:manage` | BUTTON | 建单 / 改草稿 / 提交 / 撤销 |
| `sales:credit-release:audit` | BUTTON | 审批（通过 / 驳回） |

`sales:credit-release:audit` 同时要写进 `ApprovalSupport.AUDIT_PERMISSION`——审批动作的鉴权走引擎那一侧，不是 Controller 注解（坑 55 的第 ② 处）。

## 5. 六条口径（最容易被改坏的地方）

### ① 命中判定挂在 `SalesCreditService.assertAllowed` 的唯一入口上，不散到单据里

三道闸（订单 `submit`、订单 `markApproved`、出库 `markApproved`）都调同一个 `assertAllowed(customerId, amount, excludeOrderId)`。M103 给它加一个**显式参数** `releaseOrderId`（本单的来源订单），不新增方法重载、不让调用方自己判断「要不要跳过」：

```
assertAllowed(customerId, amount, excludeOrderId, releaseOrderId)
    ├─ 客户归档 → 跳过（M47 既有口径，不动）
    ├─ check(...) 得到 allowed / level
    ├─ allowed 或 level=NONE/WARN → 原路返回
    └─ allowed=false 且 releaseOrderId 有生效放行单 → 记 log 后返回（不抛）
```

三条调用点各传什么：订单 `submit` / `markApproved` 传 `order.getId()`；销售出库 `markApproved` 传 `delivery.getOrderId()`（出库单头级就有来源订单，V44 起一对一）。**出库这一处最容易写错成 `null`**——写错的表现是「订单批了、发货照样被拦」，用例 T8 锁死。

### ② 「生效」= `status='APPROVED'` **且** `valid_until >= today` **且** `deleted=false`

三个条件缺一不可，而且**必须在同一条 SQL 里**判（`selectOne` + `LambdaQueryWrapper`）。只判状态会让过期单永久生效；只判日期会让草稿单生效；依赖 `uk_..._active` 会漏掉过期（索引里没有日期列，见 §4）。命中后**只查一次**（每个单据一次，不逐行查）。

### ③ 放行单只跳过「额度」这一条，逾期照拦

`check()` 里逾期判定（`OVERDUE`）与额度判定（`BLOCK`）是两个分支。放行单命中时只对 `CREDIT_LIMIT_EXCEEDED` 生效：`level='OVERDUE'` 时**仍然抛**，文案末尾追加「（本单有放行单 RL…，但逾期不可放行）」。理由见 D2。

### ④ 不做金额二次核算，但日志要记实际超出额

命中即放行，不再比较「当前超出额是否已大于 `release_amount`」。理由：老板签的是「这张单先发」，不是「先发不超过 X 元」；若按金额卡，客户只要先收一笔别的款把敞口压低、再退一笔货把敞口抬高，放行单就会随机失效，销售无法解释。代价是敞口可能被放大，但**放行单本身有到期日与审批人**，风险边界是清楚的。日志按 `放行=RL… 客户=… 本单=… 实际超出=…` 记一条，事后可查。

### ⑤ 审批接入四处同批（坑 55）

新增 `ApprovalBizType.SALES_CREDIT_RELEASE` 并加入 `ALL`（少了它规则页选不到该类型、`ApprovalRuleServiceImpl` 保存直接拒）；`ApprovalSupport` 两处映射（`AUDIT_PERMISSION` → `sales:credit-release:audit`、`BIZ_TYPE_NAME` → 「信用放行单」）；`SalesApprovalCallback.bizTypes()` 加一项；`onApproved` / `onRejected` 两个分支。只做前两处不做后两处，审批走到最后一步抛「没有回调」，放行单永久卡在 `SUBMITTED`。

### ⑥ 状态机与撤销

`DRAFT` → `SUBMITTED`（提交，起流程或停在待审）→ `APPROVED`（审批通过）/ `REJECTED`（驳回）；`DRAFT`/`SUBMITTED`/`APPROVED` 均可 `CLOSED`（撤销，理由必填——`SUBMITTED` 撤销前先取消在途流程，`APPROVED` 撤销后立即失效）；只有 `DRAFT`/`REJECTED` 可 `DELETE`（坑 18：已提交的单据必须留痕）。撤销走 `update(patch, wrapper.eq(status, 原状态))` 抢锁 + 检查影响行数（坑 52），0 行报「已被他人处理，请刷新」。

## 6. 实现落点

```
yichen-erp-admin/src/main/resources/db/migration/V90__credit_release.sql        建表 + 3 索引 + 3 权限

yichen-erp-common/.../spi/ApprovalBizType.java                    + SALES_CREDIT_RELEASE（常量 + ALL）
yichen-erp-workflow/.../support/ApprovalSupport.java              + 两个映射

yichen-erp-sales/.../entity/SalesCreditRelease.java               新增
yichen-erp-sales/.../mapper/SalesCreditReleaseMapper.java         新增（selectMaxDocNoIncludeDeleted）
yichen-erp-sales/.../dto/CreditReleaseSaveRequest.java            新增
yichen-erp-sales/.../service/CreditReleaseService.java            新增（page/detail/create/update/submit/approve/reject/close/delete/active）
yichen-erp-sales/.../controller/CreditReleaseController.java      新增（9 端点）
yichen-erp-sales/.../support/SalesApprovalCallback.java           + bizTypes 一项 + onApproved/onRejected 分支
yichen-erp-sales/.../service/SalesCreditService.java               assertAllowed 加 releaseOrderId 参数 + 命中判定
yichen-erp-sales/.../service/SalesOrderService.java               两处调用传 orderId
yichen-erp-sales/.../service/SalesDeliveryService.java            出库调用传 delivery.getOrderId()

yichen-erp-ui/src/api/sales.ts                                     + 放行单 9 个封装与类型（id 一律 string）
yichen-erp-ui/src/views/sales/CreditRelease.vue                   新增页面
yichen-erp-ui/src/views/sales/Order.vue                           信用条拦截时给「申请放行」入口（带 orderId）
yichen-erp-ui/src/router/index.ts                                  + /sales/credit-release
yichen-erp-ui/src/views/layout/Index.vue                           + 侧栏「信用放行」（坑 49：三处同批）

yichen-erp-admin/src/test/java/com/yichen/CreditReleaseTest.java  新增（16 例）
```

## 7. 接口契约

- `GET  /api/v1/sales/credit-releases?pageNum&pageSize&status&keyword`（`sales:credit-release`）→ 分页；`keyword` 匹配单号 / 订单号 / 客户名；行内带 `expired`（派生）与 `effective`（`APPROVED && !expired`）。
- `GET  /api/v1/sales/credit-releases/{id}` → 详情（含四个金额快照、审批信息、订单与客户摘要）。
- `POST /api/v1/sales/credit-releases`（manage）→ `{ orderId, validUntil, reason }`；四个金额由后端按当下快照填充，前端不许传（传了也忽略）。
- `PUT  /api/v1/sales/credit-releases/{id}`（manage）→ 只允许 `DRAFT` 改 `validUntil/reason`。
- `POST /{id}/submit`（manage）→ 起流程（无匹配规则则停在 `SUBMITTED` 等人工审核，与订单/报销同构）。
- `POST /{id}/approve` / `POST /{id}/reject?comment=`（audit，走引擎）。
- `POST /{id}/close?reason=`（manage）。
- `DELETE /{id}`（manage，仅 `DRAFT`/`REJECTED`）。
- `GET  /api/v1/sales/credit-releases/active?orderId=`（`sales:order` 亦可）→ `{ active, docNo, validUntil, releaseAmount }`，供订单页信用条显示「已有放行单 RL…（有效至 2027-01-02）」。

**权限降级**：`active` 是只读查询，跟着 `sales:order` / `sales:delivery` 走（M47 预检接口被 403 的教训，§12.3 第 2 条），不能让「查不到放行单」把开单也搞挂。

## 8. 交付步骤

1. V90 迁移 → 编译 → 重启 → 真机确认表、三索引、三条权限落地（`SELECT MAX(id) FROM sys_permission` 动态取号）。
2. `common` + `workflow` 的 3 处映射（坑 55 的 ①②）。
3. `CreditReleaseService` + `Controller` + 回调分支（③④）+ `SalesCreditService` 命中判定 + 三处调用点传参。
4. `CreditReleaseTest` 16 例全绿 + 相邻回归（`CreditLimitTest` / `SalesOrderTest` / `SalesDeliveryTest` / `ApprovalRuleTest` 至少四类）。
5. 前端页面 + 订单页入口 + 路由 + 菜单三处。
6. 真机：造一张超额订单 → 提交被 `30005` 拦 → 建放行单 → 审批 → 再提交通过 → 出库通过 → 把 `valid_until` 改成昨天 → 出库拦截复现。
7. 浏览器回归 `e2e/m103-credit-release.mjs`（≥ 20 项，含一条反向：无放行单时按钮置灰）。
8. 文档同步（`AGENTS.md` 进度段 + 新坑、`docs/progress-log.md`、`e2e/README.md`）→ 提交推送 → 查 CI。

## 9. 自审 Q1–Q14

**Q1 为什么不做「客户级临时提额」，那个更通用？**
因为它就是 M47 拒绝的东西：无对象、无差别放开、到期后谁负责说不清。而且它与 `credit_limit` 一个语义两种写法，页面会出现「额度 10 万，但实际可用 12 万」这种自己都解释不了的状态。

**Q2 为什么只豁免额度、不豁免逾期？**
逾期是「客户已经欠钱不还」，放行的性质是继续垫资，与「这单生意值得做」不是同一个决策。真需要逾期发货，M47 已有明确路径（调 `credit_overdue_days`，那是配置动作，会被审计看到）。若放行单也能豁免逾期，它就成了「绕过催收的万能钥匙」。

**Q3 为什么有效期默认 7 天、上限 30 天？**
7 天覆盖「本周内把货发掉」的绝大多数场景；30 天上限对应一个账期，超过一个账期的「先发」本质上是重新授信，应该走改额度。上限写死在服务端，前端只做提示。

**Q4 过期为什么不落库成 `EXPIRED`？**
落了就要定时任务刷，而读时判定同时存在，必然出现「DB 说生效、判定说过期」的口径差（坑 75/77 的家族）。派生一个布尔最省事，且永远与判定一致。

**Q5 一单一张怎么保证？先查后插不够吗？**
不够（坑 25）。两个销售同时给同一订单建单，先查后插会双双通过。用部分唯一索引 `(tenant_id, order_id) WHERE status IN ('SUBMITTED','APPROVED')` 兜底，捕获 `DuplicateKeyException` 后转成 `10001「该订单已有在途或生效的放行单 RL…」`。注意 `DRAFT` 不进索引——草稿是私人草稿，不该互相挡。

**Q5 附：「一单一张」与「过期」的冲突怎么解？**
过期单仍是 `APPROVED`，躺在这个索引里，会让同一订单**永远建不了第二张**。解法不是把 `EXPIRED` 落库（那要定时任务，见 Q4），而是**建单时先自动关闭该订单已过期的那张**（`APPROVED` + `valid_until < today` → `CLOSED`，`close_reason='已过期，被新单替代'`），再插新单；关闭用 `update(patch, wrapper.eq(status,'APPROVED').lt(validUntil, today))` 抢锁，0 行也不报错（并发下别人已关掉，正好继续）。症状对照：**若用户报「已过期却建不了新单」，先看这句自动关闭有没有实现**。

**Q6 订单已经在 `APPROVED`、还没发货，还能建放行单吗？**
能，这正是主场景（订单审批时被额度拦下的情况更常见于出库）。所以建单前置状态含 `APPROVED`。

**Q7 放行单批下来之前，销售能不能先改订单金额变小一点绕过？**
可以，而且这是**合法**的：金额变小后可能不再超额，自然就不需要放行单。放行单不因此失效（它按订单绑定），只是没被用到。不需要为「订单金额变了放行单还算不算」再设计一套失效规则（够用即可）。

**Q8 订单被驳回/关闭后，放行单怎么办？**
不联动。放行单读的是「订单存在且未完成」的当下状态，订单关了以后放行单永远命中不到（没有单据再走这三道闸）。页面列表仍能查到它，状态显示 `APPROVED`/「已过期」，这比自动置 `CLOSED` 更诚实——它确实批过。

**Q9 审批人能不能是申请人？**
不能，由引擎的既有守卫拦（C7）。所以建单人与审批人必须是两个账号，这也是真机验收要准备两个账号的原因。

**Q10 命中放行单后，`WARN` 还提示吗？**
提示。`WARN` 本来就是「放行 + 黄条」，与放行单不冲突；前端信用条在 `active=true` 时额外显示一行「本单持有放行单 RL…」，让销售知道为什么这次没被拦。

**Q11 出库单是跨订单的吗？**
不是。M44 起 `sales_delivery.order_id` 是头级一对一来源订单，所以出库只看一个订单。**若将来允许一单多订单，这里必须改成「所有来源订单都有生效放行单才放行」**——已写进 §5①，改的时候别只传第一个 orderId。

**Q12 放行单要不要进 MRP / ATP？**
不进。它只影响信用闸，不影响供给与需求口径（M47 §11「MES 零改动」的延伸）。

**Q13 会不会有人用放行单代替调额度、把系统当审批邮筒？**
会有一部分，这是任何「例外通道」的宿命。可控的三道闸：① 建单要求「当前确实超额」（不超额直接拒）；② 有效期上限 30 天；③ 一单一张。真正要防的是「客户整体授信不足」，那属于调额度的场景，审计上看放行单条数就能发现（同一客户 30 天内 5 张放行单 = 该调额度了）。**不做自动告警**，本期只保证数据可查。

**Q14 与开放平台 / MES 的关系？**
无关。信用放行是纯销售侧的人工决策，不开放推送、不产生事件；MES 的 MRP 不认它。

## 10. 被否方案

| 方案 | 否掉的理由 |
|---|---|
| 客户级「临时额度 + 到期日」字段 | 无对象（放开该客户所有单）、与 `credit_limit` 语义重叠、到期后仍要人维护 |
| 放行金额区间（允许超 X 元以内） | 需求里没有「区间」这种场景，只有「这单」；区间会引出「剩余额度池」→ 配置化 |
| 放行额度池（一次批 N 张单共享金额） | 中小企业没有信用管理员的编制，池子的核销与对账成本远超收益 |
| 在订单上直接加 `credit_released` 布尔 | 无审批、无到期、无理由，等于把 M47 的闸改成开关 |
| 复用 `sys_role_permission` 做「谁可以超限」 | 那是权限，不是额度；有权限的人可以无限超限，风险敞口没有上限 |
| 自动扫描过期并置状态 | 见 Q4 |
| 放行单也豁免逾期 | 见 Q2 |
| 给放行单做 PDF / 打印 | 本期无需求；审批留痕在系统内 |

## 11. 风险与反向验证

| 风险 | 反向验证方式（必须真的红） |
|---|---|
| 出库调用点把 `releaseOrderId` 传成 `null` | 临时改成 `null` 跑 T8 → 应报 `30005`；还原后绿 |
| 命中判定只看 `status` 不看日期 | 把 `valid_until` 改成昨天跑 T9 → 应报 `30005`；还原后绿 |
| 命中判定被写成「豁免全部校验」 | 造逾期客户 + 生效放行单跑 T11 → 应报 `30005`（文案含「逾期不可放行」）；还原后绿 |
| 部分唯一索引漏了 `deleted` 条件 | 删掉一张 `APPROVED` 再建同订单放行单 → 若报唯一冲突说明索引写错（应为可建） |
| 回调分支只写 `onApproved` 不写 `onRejected` | 驳回一张单跑 T4 → 状态必须 `REJECTED` 且订单仍被拦 |

## 12. 测试计划（`CreditReleaseTest`，实交付 15 例）

> 与计划的两处偏差：第 **5** 例改成「草稿可并存、**提交时才拒**」（部分唯一索引只覆盖 `SUBMITTED/APPROVED`，草稿本来就不占位——与「草稿不占额度」同一套口径，第一版写成「建单即拒」跑出来就是 bug 报告）；第 **14** 例并入第 **6** 例（都是「在审的放行单不生效」，同一个断言行）。

| # | 用例 | 断言 |
|---|---|---|
| 1 | 超额订单建单 | 成功，`doc_no` 形如 `RL…001`，四个金额快照与当下敞口/额度一致 |
| 2 | 未超额建单 | `10001`「当前未超额，无需放行」 |
| 3 | 额度 0（不控）建单 | `10001` |
| 4 | 被逾期阈值拦下时建单 | `10001`，文案指向「逾期不可放行」 |
| 5 | 同订单重复建单 | 第二张 `10001`，文案含已有单号 |
| 6 | 提交起流程 | 状态 `SUBMITTED`，`sys_approval_link` 有在途 |
| 7 | 审批通过 | `APPROVED` + `approved_at` 非空 |
| 8 | 驳回 | `REJECTED`，订单再提交仍 `30005` |
| 9 | 订单提交命中放行 | 超额订单 `submit` 通过、状态 `SUBMITTED`，日志有「放行=RL…」 |
| 10 | 出库命中放行 | 订单已批、额度不足时出库 `markApproved` 通过（`releaseOrderId` 正确传递） |
| 11 | 过期失效 | `valid_until` 改为昨天 → 订单提交 `30005` |
| 12 | 过期后重建 | 同订单再建单成功，旧单自动 `CLOSED`（`close_reason` 含「已过期」） |
| 13 | 逾期不豁免 | 客户逾期超阈值 + 生效放行单 → 仍 `30005`，文案含「逾期不可放行」 |
| 14 | 在审不生效 | `SUBMITTED` 状态下订单提交仍 `30005` |
| 15 | 撤销生效单 | `close` 后订单提交 `30005`；`CLOSED` 不可再 `submit` |
| 16 | 删除规则与契约 | `DRAFT` 可删、`SUBMITTED`/`APPROVED` 删 → `30002`；有效期超 30 天 / 缺理由 / 订单不存在 → `10001`；`active` 无生效单时 `active=false` |

造数沿用 M47 习惯：`@BeforeEach` 幂等建客户（独立 code）、`InventoryService.increaseTx` 铺货、`ensureReceivable` 直接造应收；审批用两个账号（发起 / 审批），符合坑 31 的「发起人不能当审批人」。

## 13. 明确不做

- 客户级临时额度、放行金额区间 / 额度池、按物料或仓库放行。
- 逾期豁免、自动续期、自动扫描过期、同客户多单合并放行。
- 额度变更历史表（M47 §11 的结论不变；放行单本身就是「例外」的留痕，常规调额度仍只记 `updated_by/time`）。
- 放行单 PDF / 打印 / 邮件、开放平台接口、MES 联动。
- 信用闸的强一致并发控制（不锁客户行，M47 §5⑧ 不变）。

## 14. 交付记录（M103 实现，2026-12-26）

**迁移 `V90__credit_release.sql`**：`sal_credit_release`（`doc_no/status/customer_id/order_id/order_doc_no/release_amount/order_amount/exposure_amount/limit_amount/reason/valid_until/approved_at/closed_at/close_reason/remark` + BaseEntity 列），四个金额列是**建单时的快照**——审批之后客户额度或应收再变，也不回写这行，否则「当时凭这张单为什么能发」就说不清（本项目的凭证、账龄都是同一原则）。三个索引：`uk_sal_credit_release_doc_no`、`uk_sal_credit_release_active`（**部分唯一**，`deleted=false AND status IN ('SUBMITTED','APPROVED')`）、`idx_sal_credit_release_order/customer`；权限 210/211/212 动态取号 + ADMIN 授权。

**四处同批（坑 55）**：`ApprovalBizType.SALES_CREDIT_RELEASE` + `ALL`、`ApprovalSupport` 两映射（`sales:credit-release:audit` / 「信用放行单」）、`SalesApprovalCallback#bizTypes()`、`onApproved/onRejected` 两分支（通过 → `markApproved`，驳回 → `markRejected` 并写 `close_reason`）。

**命中判定在 `SalesCreditService`**：`assertAllowed` 加第 4 参 `releaseOrderId`（3 参版委托传 null，既有调用点不用改）。额度超限时先查 `findEffective(orderId)`（`APPROVED` + `valid_until >= today` + 未删），命中就把这条拦截**降级为日志**继续放行；逾期分支在它之前返回，**放行单不参与逾期判定**（R2 的落地）。服务用 `ObjectProvider<CreditReleaseService>` 懒解析，避免「引擎 → 回调 → 放行服务 → 信用服务 → 放行服务」的构造环（坑 29）。两处调用点：订单 `submit/approve` 传 `order.getId()`，出库 `approve` 传 `delivery.getOrderId()`。

**三处实现上的偏差（都已在测试里锁死）**：

1. **「一单一张」的占位发生在提交时点，不是建单时点**。部分唯一索引的谓词只含 `SUBMITTED/APPROVED`，所以两张草稿可以并存——这与「草稿不占额度」是一致的（否则用户为同一张订单试填两次就会撞库）。于是重复申请要拦在 `submit`：先 `assertNoRunningRelease` 给友好提示（点名已有单号），再用 `catch (DuplicateKeyException)` 兜并发（先查后插在并发下挡不住，坑 25）。第一版没有这一步，症状是「提交第二张直接 10005 系统内部错误」。
2. **过期不落 `EXPIRED` 状态，由建单路径关旧单**。`valid_until < today` 只在读取时判（`effective=false`），因此库里会留下「`APPROVED` 但已过期」的行——它仍然占着部分唯一索引。解法是 `create()` 里先 `closeExpiredOfOrder(orderId)` 把它改成 `CLOSED` + `close_reason='已过期，被新单替代'`：写路径解决，不引入定时任务，用户也不需要「先撤销再申请」。
3. **建单要求「此刻确实超额」，用的是 `creditService.check()` 而不是自己算**。`counted = (order.status == APPROVED)`：已审核订单的余量已经在敞口里，`add=0`；草稿/在审订单要把它自己加进去（`add=orderAmount`）。`releaseAmount = 敞口 + add − 额度`，即「这张单要豁免多少」。

**测试**：`CreditReleaseTest` **15 例全绿**（造数沿用 M47：独立 id/code、`inventoryService.increase` 铺货、`ensureReceivable` 造应收；审批用两个账号，坑 31）。相邻回归 6 类 **69 例全绿**：`CreditLimitTest` 15 / `SalesReturnTest` 17 / `SalesPromiseAttainmentTest` 14 / `ReopenOrderIntegrationTest` 4 / `ZeroPriceDeliveryTest` 2 / `ApprovalEngineTest`(workflow) 17。

**真机验收（V90 已应用，权限 210/211/212，ADMIN 3 条授权，部分唯一索引 `uk_sal_credit_release_active` 在库）**：客户 `CUS-RL` 额度 100 → 订单 `SO20261226-001` 160 提交 → `30005` 点名「超出 60」→ 建 `RL20261226-001`（放行 60 / 敞口 0 / 额度 100）→ 提交 → 审批 → `active=true` → 订单提交通过 → 审批 → 出库 `SD20261226-001` 审核通过（库存 170 → 10、应收 `YS20261226-001` 160 生成）；把 `valid_until` 改成昨天 → 新订单提交仍 `30005`（**过期靠读时判定，状态还是 APPROVED**）；同一订单重建 `RL20261226-002` 成功 → `RL20261226-001` 被自动 `CLOSED`；`RL-002` 撤销后订单提交回到 `30005`；新建 `RL-003` 提交后再建 `RL-004` 提交 → `10001` 点名 `RL20261226-003`；`RL-004` 草稿删除成功（`deleted=t`）。

**浏览器回归**：`e2e/m103-credit-release.mjs` **20 OK / 0 FAIL / 0 errors**（截图 `m103-01-ledger.png` / `m103-02-detail.png` / `m103-03-apply-from-order.png`）。

**这一轮抓到的真缺陷（脚本逼出来的）**：`e2e` 里「订单页点『申请放行』跳过去」三连红——URL 里 `orderId` 被清空。根因不在放行页，而在 `composables/useListQuery.ts`：它 `watch(route.query)` 时只比较「query 指纹」，**不判断当前是不是自己那一页**；订单页跳走之后 query 一变，它就把**订单页的筛选条件** `router.push({ query })` 写回（`push` 不带 path = 相对当前路由），于是目标页的参数被覆盖。修法是给同步器绑定 `ownerPath`：`syncQuery()` 与 `watchUrl()` 都在 `route.path !== ownerPath` 时直接返回，且 `push` 显式带 `path`（坑 203）。
