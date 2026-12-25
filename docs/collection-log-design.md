# M85 催收记录与承诺还款（Collection Log & Promise to Pay）设计

> 里程碑：M85 ｜ 迁移：`V81__collection_log.sql` ｜ 模块：`yichen-erp-finance` / `yichen-erp-ui`
> 对标：SAP FSCM-Collection（Contact Log / Promise to Pay）、Oracle AR（Dunning & Promise）、用友「应收催收记录」、金蝶「客户催收」、Odoo `account.followup.line`

## 1. 问题

M84 之后系统能回答「张三手上还有 66 元没收、最长逾期 4 天」。但它答不出下面这三句里任何一句：

- 这笔 66 元，上周催过没有？谁催的？客户怎么说的？
- 客户答应 12 月 28 日付，到期了付了没有？
- 手上二十几笔逾期款，今天先打给谁？

现状是：催收沟通全在系统外（电话、微信、Excel、纸质台账）。后果有两个：

1. **重复催收与漏催收**——两个业务员先后打给同一个客户，或者一笔逾期三个月的款从来没人碰过，系统看不出来。
2. **承诺无凭据**——客户口头答应「下周一付」，没有任何地方记录，到期没付也没人知道。

这不是报表缺失，是**沟通留痕缺失**。M83 解决了「对账讲不清」，M84 解决了「钱归谁」，M85 解决「催过没有、答应了什么、兑现没有」。

## 2. 目标与非目标

### 2.1 目标

- 每笔应收可记多条催收记录（日期、方式、对方联系人、沟通内容、下次跟进日）。
- 催收记录可带**一次承诺**（承诺日期 + 承诺金额）。
- 承诺的「是否履行」**读取时按核销流水重放算出**，不落库、不靠定时任务。
- 一个「待跟进」清单：承诺已过期未付 / 承诺 7 天内到期 / 已逾期但从未催收。
- 应收台账能一眼看到「催过几次、最近一次承诺什么时候」。

### 2.2 非目标（明确不做）

- 不做催收函/对账单的邮件、短信、微信发送（M83 已排除，M85 不重开）。
- 不做自动催收策略（逾期 N 天自动发提醒、分级话术模板）——中小团队没人维护规则表。
- 不做客户级承诺（一个客户承诺「这个月总共付 5000」）——见 D2。
- 不做催收 KPI / 业务员考核 / 提成（M84 已排除）。
- 不做诉讼时效、坏账计提联动（坏账是资负表口径，另议）。
- 不做承诺的分期拆分（承诺 1000 分三次付）——见 D7。
- 不新增权限码、菜单、路由（见 D9）。
- 不改 `AgingService` 的 `AgingPartnerRow` / `AgingSalesmanRow` / `AgingTotal`（见 D8）。
- 不做催收记录的审批流。
- 不做附件/录音上传。
- 不做应付侧（供应商催我们，语义不同，另议）。

## 3. 设计决策

### D1 只建一张表，单据级

`fin_collection_log` 一条记录 = **一次催收沟通**，必挂一张应收（`receivable_id NOT NULL`）。

客户级催收（「这个客户这个月打过几次电话」）= 按 `customer_id` 查该客户所有单据的催收记录，**查询时聚合**。不建第二张客户级表：两张表会立刻产生「客户级承诺兑现了，单据级承诺还算不算」的二义性。

`customer_id` 冗余落库（不从 `fin_receivable` join 取），理由：客户维度查询是主用法，且应收单一旦逻辑删除，催收历史不该跟着消失到查不到。

### D2 承诺状态不落库（本设计最重要一条）

表里只存 `promise_date` + `promise_amount` 两个**事实**，`PENDING / KEPT / BROKEN` 在读取时算。

三个理由：

1. **落库就必须有定时任务扫表翻状态**，否则第二天全是脏数据。而定时任务的失败是静默的——`BROKEN` 该出没出，用户不会收到任何提示，只会觉得「这个清单不准」然后不用它。
2. **「是否履行」的真实依据是核销流水**，本来就存在、本来就能重放（`AgingService.loadSettledMap` 已经在做这件事）。再存一份状态等于两份真相，必然漂移——典型的漂移源是**核销作废**：承诺日当天收款 → 状态算成 KEPT → 三天后那笔收款作废，落库的 KEPT 不会自己退回去。
3. 与 M50 账龄、M83 对账单同一条原则：**能从流水重建的，就不要另存**（AGENTS.md 坑 63）。

判定算法见 §6。

### D3 承诺金额的上限是「催收那一刻的未结额」

`promise_amount ≤ 未结额(collect_date 时点)`。

为什么不按「原始金额」：催的本来就是剩下的部分，客户答应的是「剩下这些我 12-28 付」。按原始金额放行会让「答应付 1000 但只欠 100」这种脏数据进来，之后 BROKEN 判定永远不成立（差值最多 100）。

允许小于未结额：客户可能只承诺付一部分（「先付一半，剩下的下月」）。判定时 `fulfilled` 只看承诺的那部分有没有到账。

**上限按 `collect_date` 时点算，不按今天的未结额**：允许补录历史催收（上周的电话今天才录），若按今天的未结额校验，会出现「当时欠 100、现在只欠 20，所以当时承诺 80 被拒」的荒唐结果。取数复用 `AgingService.loadSettledMap(receivable, collect_date)`。

### D4 承诺日期 ≥ 催收日期，且不晚于今天 + 365 天

- `promise_date < collect_date` 是明显的录入错误（约定过去某天付款）。
- 上限 365 天防手误填 `2030`：一年还没付的「承诺」不是承诺，是坏账苗头，该走别的流程。

### D5 判断「能不能催」要按 `collect_date` 时点，不按今天

判据：**`collect_date` 时点未结额 ≤ 0 → `30002 该应收在催收日期当天已结清，不需要再催收`**。

以 `amount − paid(collect_date)` 为准，不用 `settled_amount` 现值（那是今天的），也不看 `status`（`status` 只作展示，与金额在小数尾差下可能不一致，坑 42）。

为什么按时点：如果按今天的未结额拦，「12 月 1 日电话催过、12 月 5 日收清、今天补录」这个完全合法的场景会被拒，而补录正是这个模块刚上线时最常见的操作。按时点判，两条都成立：当时确实还欠着（放行），今天已经收完（那就该补录而不是新催）。

**取数与 D3 是同一个**（`loadSettledMap(receivable, collect_date)`），不增加任何成本。

被拦住的情形因此只有一个：给一笔「当时就已经收完的钱」记催收——这才是选错了单。这类脏数据一旦进来，`NEVER`（从未催收）清单会把它算成「催过」，反而掩盖真实问题。

### D6 记录可改可删，但有边界

| 字段 | 新建后能否改 | 理由 |
|------|------------|------|
| `collect_date` / `method` | **不能** | 沟通发生的时间与方式是事实，改了会让「上次催收是哪天」漂移 |
| `promise_date` / `promise_amount` | **不能** | 承诺一旦做出就是对象本身；要调整就新增一条催收记录（客户改口是新的沟通） |
| `content` / `contact` / `next_follow_date` / `remark` | 能改 | 描述性字段，写错可修 |

删除：**有承诺的记录不能删**（`30002 已记录客户承诺，不能删除`），无承诺的可删（录错可改）。

这条与 AGENTS.md 坑 18（作废与删除是两个层次）同源：承诺是对外承诺过的对象，删除等于让它消失，而 `BROKEN` 清单正是靠它工作的。

### D7 不做承诺分期

「承诺 1000，分 12 月 28 日付 500、1 月 15 日付 500」不建模成一条记录两个日期，而是**记两条催收记录、各带一次承诺**。

理由：分期模型要引入「承诺明细表 + 每期兑现状态」，而每期的兑现状态又要按流水重放并归到「哪一期」——同一笔收款算哪一期没有唯一答案（先进先出？按承诺顺序？）。用两条记录表达，语义清晰且不会算错。

### D8 不动账龄行的 DTO

`AgingPartnerRow` / `AgingSalesmanRow` / `AgingTotal` 不加催收字段。

理由：
1. 这三个类被 `ArapAgingTest` 13 例、M83 对账单取数、前端账龄表三处锁住（AGENTS.md 坑 74 同源教训：KEEP 型断言一动就批量红）。
2. 语义上无解：一个客户可能挂着 3 笔承诺（3 张单），账龄行只有一个格子，「承诺日」填哪个？填最近的会让「承诺 12-28 付」和「承诺 3-05 付」混在一起。

承诺信息只在**单据级**展示（应收台账 + 待跟进清单），这正是它本来的粒度。

### D9 零新增权限码 / 菜单 / 路由

催收记录是应收台账的附属动作，操作人就是应收会计。接口沿用 `fin:receivable`。

好处：避开 AGENTS.md 坑 48（写死权限 id 撞号段）与坑 49（新增菜单要改三处）。M84 已验证这条路可行。

### D10 前端只动应收台账一页

1. 操作列加「催收」按钮 → 打开抽屉：该单催收记录（倒序）+ 新增表单 + 承诺摘要条。
2. 工具栏加「待跟进 N」按钮 → 弹窗列清单（三类，按紧急度排序），点行直接跳到那张单的催收抽屉。
3. 账龄页、对账单页、销售订单页**一行不动**。

### D11 催收人取审计字段

不新增 `collector_id`，用 `BaseEntity.created_by`，展示时回填姓名（复用 M84 的 `UserDisplayPort.load`，`ObjectProvider` 多实现保护，坑 53）。

理由：谁录的这条记录，`created_by` 就是答案，再加一列必然出现「created_by 是张三、collector_id 是李四」的矛盾。

### D12 `doc_no` 恒 NULL

催收记录不是单据，不对外、不被别的单据引用，不发号（同 `fin_arap_adjust` 的处理，V79 已开先例）。

发号还会引入 AGENTS.md 坑 17（逻辑删除让 max 回退撞唯一索引），不值得。

## 4. 迁移 `V81__collection_log.sql`

```sql
-- M85 催收记录与承诺还款
--
-- 一条记录 = 一次催收沟通，单据级（receivable_id 必填）。
-- 承诺只存 promise_date + promise_amount 两个事实，PENDING/KEPT/BROKEN 一律读取时算（D2）。
-- doc_no 恒 NULL（不是单据，不发号，同 fin_arap_adjust）。

CREATE TABLE IF NOT EXISTS fin_collection_log (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32),
    receivable_id     BIGINT        NOT NULL,
    customer_id       BIGINT        NOT NULL,
    collect_date      DATE          NOT NULL,
    method            VARCHAR(16)   NOT NULL,
    contact           VARCHAR(64),
    content           VARCHAR(500),
    promise_date      DATE,
    promise_amount    DECIMAL(18,4),
    next_follow_date  DATE,
    status            VARCHAR(16)   NOT NULL DEFAULT 'NORMAL',
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE,
    remark            VARCHAR(500)
);

-- 承诺的两个字段必须同时有值或同时为空：只有日期没金额算不出是否兑现，只有金额没日期排不出跟进
ALTER TABLE fin_collection_log
    ADD CONSTRAINT ck_collection_promise_pair
    CHECK ((promise_date IS NULL) = (promise_amount IS NULL));

ALTER TABLE fin_collection_log
    ADD CONSTRAINT ck_collection_promise_amount
    CHECK (promise_amount IS NULL OR promise_amount > 0);

ALTER TABLE fin_collection_log
    ADD CONSTRAINT ck_collection_date
    CHECK (next_follow_date IS NULL OR next_follow_date >= collect_date);

COMMENT ON COLUMN fin_collection_log.receivable_id IS
    '应收单 id（fin_receivable.id）。催收是单据级动作，不建客户级承诺（M85 D1/D2）';
COMMENT ON COLUMN fin_collection_log.promise_date IS
    '客户承诺付款日。PENDING/KEPT/BROKEN 不落库，按核销流水在读取时算（M85 D2）';
COMMENT ON COLUMN fin_collection_log.promise_amount IS
    '承诺金额，上限为催收那一刻的未结额（M85 D3）';

-- 单据维度：打开一张应收看它的催收历史
CREATE INDEX IF NOT EXISTS idx_collection_receivable
    ON fin_collection_log (tenant_id, receivable_id, collect_date DESC) WHERE deleted = FALSE;
-- 客户维度：这个客户这个月打过几次电话
CREATE INDEX IF NOT EXISTS idx_collection_customer
    ON fin_collection_log (tenant_id, customer_id, collect_date DESC) WHERE deleted = FALSE;
-- 待跟进：按承诺日扫（BROKEN / DUE_SOON）
CREATE INDEX IF NOT EXISTS idx_collection_promise
    ON fin_collection_log (tenant_id, promise_date)
    WHERE deleted = FALSE AND promise_date IS NOT NULL;
```

零新增表以外的结构变更、零新增权限、零新增菜单。

## 5. 接口与 DTO

### 5.1 `GET /api/v1/finance/collections` — 催收历史

权限 `fin:receivable`。参数二选一（都不传 = 空列表，不返回全库）：

- `receivableId`：某张应收的催收历史（抽屉用）
- `customerId`：某客户跨单据的催收历史（「这个客户这个月打过几次电话」，D1 的客户维度就靠它）

按 `collect_date DESC, created_time DESC` 排（同一天多条按录入顺序倒序）。

```java
record CollectionLogView(
    Long id,
    Long receivableId,
    String receivableDocNo,   // 回填，便于清单里跨单查看
    Long customerId,
    String customerName,      // 回填
    LocalDate collectDate,
    String method,
    String contact,
    String content,
    LocalDate promiseDate,
    BigDecimal promiseAmount,
    String promiseStatus,     // NONE / PENDING / KEPT / BROKEN（算出来的）
    Integer promiseDays,      // PENDING=还剩几天；BROKEN=过期几天；KEPT/NONE=null
    LocalDate nextFollowDate,
    Long collectorId,         // = created_by
    String collectorName,     // 回填
    String remark,
    LocalDateTime createdTime
)
```

### 5.2 `POST /api/v1/finance/collections` — 新增一条催收

权限 `fin:receivable`。

```java
class CollectionLogRequest {
    Long receivableId;        // 必填
    LocalDate collectDate;    // 必填
    String method;            // 必填，PHONE/VISIT/WECHAT/EMAIL/LETTER/OTHER
    String contact;
    String content;
    LocalDate promiseDate;    // 与 promiseAmount 同时有或同时无
    BigDecimal promiseAmount;
    LocalDate nextFollowDate;
    String remark;
}
```

### 5.3 `PUT /api/v1/finance/collections/{id}` — 改描述性字段

只接受 `contact` / `content` / `nextFollowDate` / `remark`，其余字段**直接忽略、不报错**：前端本来只送这四个；为「不许改」这种约束报错，只会让任何一次整对象回传都失败，而它并没有表达任何用户意图。

### 5.4 `DELETE /api/v1/finance/collections/{id}` — 删除

有承诺 → `30002`；无承诺 → 逻辑删除。

### 5.5 `GET /api/v1/finance/collections/follow-up` — 待跟进清单

权限 `fin:receivable`。参数：`dueSoonDays`（默认 7，夹在 1–30）、`keyword`（客户编码/名称）、`limit`（默认 200，上限 500）。

```java
record CollectionFollowUpRow(
    String kind,              // BROKEN / DUE_SOON / NEVER
    Long receivableId,
    String docNo,
    Long customerId,
    String customerName,
    BigDecimal amount,
    BigDecimal outstanding,   // 今天口径：amount − settled_amount
    LocalDate dueDate,
    Integer overdueDays,
    LocalDate promiseDate,    // NEVER 时为 null
    BigDecimal promiseAmount,
    Integer promiseOverdueDays,
    LocalDate lastCollectDate,// NEVER 时为 null
    Integer collectCount
)
```

返回 `{ rows, total, truncated }`：`total` 是三类合计的真实条数（工具栏「待跟进 N」用它，别用 `rows.length`——截断后就不准了）。

排序：`BROKEN(0) → DUE_SOON(1) → NEVER(2)`；组内 BROKEN/DUE_SOON 按 `promiseDate` 升序（过期最久在前），NEVER 按 `overdueDays` 降序。

**不另设「承诺摘要」接口**：抽屉里已经有 5.1 的完整列表，前端取「最新一条带承诺的记录」（§6.2）即可算出摘要条，多一个接口就多一处会漂移的口径。

**口径说明（重要）**：清单回答「今天该打给谁」，因此未结额用**今天的值**，不做 `asOf` 时点重放——与账龄表的口径刻意不同（账龄回答「某个时点欠多少」）。这一点要写进接口注释，否则后人会「统一」成时点重放，然后清单在历史日期上返回一堆今天已经收完的款。

## 6. 承诺状态算法

### 6.1 单条记录的状态

```
paid(d)   = Σ fin_settlement.amount  where target_id = 应收id
                                    and settle_type = 'RECEIVE'
                                    and settle_date <= d
                                    and status <> 'REVERSED'          // 不看作废日期，见下方细节 2
paidAtCollect = paid(collect_date)      // 催收那一刻已收多少（基线）
paidAtPromise = paid(promise_date)      // 承诺日那天已收多少

fulfilled = paidAtPromise − paidAtCollect >= promise_amount

promise_status =
    promise_amount == null                  → NONE
    fulfilled                               → KEPT      // 先判兑现，承诺日当天付清立刻显示已兑现
    today <= promise_date                   → PENDING   // 承诺日当天还不算违约
    else                                    → BROKEN

promise_days = PENDING ? (promise_date − today)
             : BROKEN  ? (today − promise_date)
             : null
```

四个细节：

1. **基线必须减掉催收前的已收**。客户承诺的是「剩下这些我哪天付」，`paidAtPromise` 里本来就含着催收前已收的部分；不减基线会把「催收前已收 40、承诺 60、之后只收 30」错判成 KEPT（40+30=70 ≥ 60）。T12 锁这一条。
2. **「已收」的口径与账龄表刻意不同，别「统一」掉**（这一条是开发期实测改出来的，见 §11 偏差表）：

   | 用在 | 条件 | 为什么 |
   |------|------|--------|
   | 账龄表（`AgingService.loadSettledMap`） | `status <> 'REVERSED' OR COALESCE(reversed_date, updated_time::date) > asOf` | 问「6 月 30 日那天欠多少」：那天的收款即使 12 月才发现记错，6 月 30 日的账面上它就是收到了（坑 63） |
   | 本模块 `paid(d)` | `status <> 'REVERSED'`（**不看作废日期**） | 问「客户答应了，兑现了没有」：一笔被作废的收款**从来没算兑现过**——作废的语义就是「这笔钱当时记错了」 |

   第一版照抄了账龄的写法，T13 当场挂：承诺日（-3）收到 100、今天作废这笔核销，问 -3 时点仍算「已收」→ 状态永远停在 KEPT，钱其实没收到、客户还欠着，但违约清单再也不提它。**这正是 D2 要防的漂移，只是它从另一条缝里钻回来了。**
   改成 `status <> 'REVERSED'` 后，作废立刻让承诺退回 PENDING/BROKEN，T13 通过。落库方案两种写法都做不到。
3. **先判 `fulfilled` 再判日期**：承诺日当天付清，状态必须是 KEPT 而不是「还剩 0 天」；反之承诺日当天还没付，也不该在早上就判违约。顺序错了这两个边界都会错。
4. `BROKEN` 之后客户真付了，状态会自己变成 KEPT（`paidAtPromise` 变了）。**「曾经逾期但后来补上」在数据上是 KEPT**——这是有意的：清单要的是「现在还没兑现的」，历史逾期由催收记录本身留痕，不需要在状态里再表达一次。

### 6.2 「当前承诺」= 最新一条带承诺的记录

一张应收可以有多条带承诺的记录（客户改口、分期承诺用多条表达，见 D7）。**任何地方说「这张单的承诺」，一律指 `collect_date` 最新、同日按 `created_time` 最新的那条带承诺记录**。

历史记录的状态照常逐条算（列表里每条都显示自己的状态），但「待跟进清单」与「承诺摘要条」只看当前这一条。

漏了这条会把已经补付过的旧承诺反复顶进 BROKEN 清单，用户点进去发现「这笔早就付了」，然后不再信任这个清单。

### 6.3 待跟进清单的三类

三类都只针对**未结（`amount − settled_amount > 0`）**的应收：

| kind | 条件 | 排序 |
|------|------|------|
| `BROKEN` | 当前承诺 `status = BROKEN` | `promise_date` 升序（过期最久在前） |
| `DUE_SOON` | 当前承诺 `status = PENDING` 且 `promise_date − today <= dueSoonDays` | `promise_date` 升序 |
| `NEVER` | 无任何催收记录 **且** `dueDate < today` | `overdueDays` 降序 |

`KEPT` 不进清单（已兑现，没什么可跟的）；未到期且从未催收的也不进（还没到期，无从催起）。

**未结额用今天的值，不做 `asOf` 时点重放**：清单回答「今天该打给谁」，与账龄表（回答「某个时点欠多少」）刻意不同。这一点要写进接口注释，否则后人会「统一」成时点重放，然后清单开始返回一堆今天已经收完的款。

## 7. 错误码

| 场景 | 码 | 文案 |
|------|----|------|
| 应收不存在 | 10004 | 应收单不存在 |
| 记录不存在 | 10004 | 催收记录不存在 |
| 必填缺失（应收/日期/方式） | 10001 | 请填写催收日期与催收方式 |
| 方式非法 | 10001 | 催收方式不正确 |
| 承诺只填一半 | 10001 | 承诺日期与承诺金额必须同时填写 |
| 承诺金额 ≤ 0 | 10001 | 承诺金额必须大于 0 |
| 承诺金额 > 未结 | 10001 | 承诺金额不能超过该单未结金额（¥X） |
| 承诺日期 < 催收日 | 10001 | 承诺日期不能早于催收日期 |
| 承诺日期 > 今天+365 | 10001 | 承诺日期不能超过一年 |
| 催收日当天已结清 | 30002 | 该应收在催收日期当天已结清，不需要再催收 |
| 删有承诺的记录 | 30002 | 该记录包含客户承诺，不能删除（可新增一条记录说明变更） |

`10001` = `ErrorCode.PARAM_ERROR`，`30002` = `ErrorCode.BIZ_STATE`（与 M84 的 `30002` 一致）。

## 8. 测试（`CollectionLogTest`，22 例：T1–T20 含 T6b/T14b；T19/T20 为真机暴露后补）

| # | 用例 | 断言要点 |
|---|------|---------|
| T1 | 无承诺记录可建 | 落库、`promiseStatus=NONE` |
| T2 | 带承诺记录可建 | `promiseStatus=PENDING`、`promiseDays>0` |
| T3 | 承诺金额 > 未结 → 10001 | 文案带未结金额 |
| T4 | 只填承诺日期 → 10001 | 「必须同时填写」 |
| T5 | 承诺日期早于催收日 → 10001 | |
| T6 | 催收日当天已结清 → 30002 | 先核销满再记：`collect_date >= 最后一笔核销日` 被拒 |
| T6b | **结清后仍可补录结清前的催收** | 12-01 催收、12-05 收清、今天补录 `collect_date=12-01` → 成功（D5 的时点判据） |
| T7 | 记录列表按日期倒序 | 建 3 条不同日期 |
| T8 | 承诺日在未来 → PENDING | `promiseDays` = 差值 |
| T9 | 承诺日前收足 → KEPT | 承诺日后查 |
| T10 | 承诺日已过未收 → BROKEN | `promiseDays` = 过期天数 |
| T11 | 部分履行仍 BROKEN | 承诺 100、只收 60 |
| T12 | **基线必须减掉催收前已收** | 应收 100，催收前已收 40（未结 60）；承诺 60；承诺日前再收 30。正确判 **BROKEN**（差值 30 < 60）；若错用「到承诺日累计 ≥ 承诺额」（40+30=70 ≥ 60）会误判 KEPT |
| T13 | **核销作废后状态回退** | 承诺日（-3）收款 100 → KEPT；今天作废该核销 → BROKEN（作废日 > 承诺日，账龄口径会算「当时已收」而退不回去） |
| T14 | 有承诺不能删；无承诺可删 | 前者 30002 |
| T15 | 待跟进清单三类齐全且有序 | BROKEN 在前、DUE_SOON 次之、NEVER 殿后 |
| T16 | 已结清应收不出现在清单 | 收满后查不到 |
| T17 | **当前承诺取最新一条** | 同一应收先一条 BROKEN 旧承诺、再一条 KEPT 新承诺 → 清单里不再出现该单；旧记录自己的状态仍是 BROKEN |

`T12` 与 `T13` 是本设计的核心用例：它们分别锁住「基线要减」和「状态必须能自己退回去」两条。任何一条写错，清单都会长期给出错误结论而没人发现。

造数沿用 `ZeroPriceDeliveryTest` 范式：固定 id + `selectById` 幂等 insert、库存靠 `inventoryService.increase`、应收直接 `finReceivableMapper.insert`（不经出库链路，催收与出库无关）。核销直接插 `FinSettlement`（`settle_type='RECEIVE'`、`settle_date`、`status='NORMAL'`）。

两个造数注意：① `fin_receivable` 有 `uk_fin_receivable_biz(tenant_id, biz_type, biz_id)`，每张测试应收的 `bizId` 必须唯一（坑 78 的做法：`IdWorker.getId()` 或固定递增）；② 应收 `status` 要跟着 `settledAmount` 一起维护（收满置 `SETTLED`），否则「已结清拦截」用例测的其实是未结分支。

## 9. 前端（应收台账页）

### 9.1 操作列「催收」

抽屉 `size="860px"`，三段：

1. **承诺摘要条**（有当前承诺时）：`客户承诺 12-28 付 ¥66.00 · 还剩 3 天` / `已过期 5 天未付`（黄色/红色底）。
2. **新增表单**（行内展开，不弹二级框）：催收日期（默认今天）、方式（下拉 6 项）、对方联系人、沟通内容（textarea）、承诺日期、承诺金额、下次跟进日。
3. **历史记录表**：日期 / 方式 / 联系人 / 内容（`show-overflow-tooltip`）/ 承诺 / 状态 tag / 催收人 / 操作（编辑描述、删除）。

### 9.2 工具栏「待跟进 N」

N 取 `follow-up` 返回的 `total`（不是 `rows.length`，列表会截断；进页面时拉一次）。点击开弹窗：三类分组标题 + 表格，行尾「去催收」按钮直接打开该单催收抽屉。

### 9.3 承诺状态视觉

| 状态 | tag | 颜色 |
|------|-----|------|
| PENDING | 待兑现 · 剩 N 天 | `warning`（剩 ≤ 3 天用 `danger`） |
| KEPT | 已兑现 | `success` |
| BROKEN | 已违约 · 超 N 天 | `danger` |
| NONE | — | 无 tag |

### 9.4 列宽纪律

历史记录表 9 列，定宽 8 列合计 736px + 内容列 `min-width` 130px，抽屉 `860px` 扣除 padding 后刚好放下：日期 100 / 方式 70 / 联系人 90 / 承诺日 100 / 承诺额 100 / 状态 110 / 催收人 90 / 操作 76。内容列吃掉剩余宽度并配 `show-overflow-tooltip`（AGENTS.md 坑 43/59：定宽列要按「最长值 + padding」算，`已违约 · 超 30 天` 这种文案在 110px 里会折行，超过 99 天时要缩成 `超99天`）。

## 10. 真机验收锚点

1. **表结构**：`\d fin_collection_log` 三条 CHECK 在位、三个索引在位；`doc_no` 恒 NULL。
2. **建记录**：对 `YS20261225-002`（张三 66 元）建一条带承诺的记录（承诺 3 天后付 66）→ 列表出现，状态「待兑现 · 剩 3 天」。
3. **上限拦截**：承诺 100（未结 66）→ `10001` 且文案含 `¥66.00`。
4. **已结清拦截**：找一笔已 `SETTLED` 的应收，`collect_date` 选今天记催收 → `30002`（文案「在催收日期当天已结清」）。
4b. **结清后可补录结清前**：同一笔单，`collect_date` 改成结清日之前 → 成功。这一条同时验证 D5 的时点判据与 D3 的上限按时点算（补录时未结额是当时的，不是今天的 0）。
5. **KEPT**：给该单核销 66（落承诺日之前）→ 记录状态变「已兑现」。
6. **作废回退**：作废上一步的核销（`POST /finance/settlements/{id}/reverse`，会产生红冲凭证）→ 记录状态退回「已违约」/「待兑现」。**用专门造的小额单做这一条**，别拿真机主力应收——作废会改账。
7. **待跟进清单**：`BROKEN` 段出现该单；`NEVER` 段出现若干从未催收的逾期单；已结清单不在任何段。
8. **催收人回填**：「催收人」列显示 `系统管理员`（`created_by` = admin）。

## 11. 实现落点

| 层 | 文件 |
|----|------|
| 迁移 | `yichen-erp-admin/src/main/resources/db/migration/V81__collection_log.sql` |
| 实体/枚举 | `yichen-erp-finance/.../entity/FinCollectionLog.java`、`entity/CollectionMethod.java`（PHONE/VISIT/WECHAT/EMAIL/LETTER/OTHER，带 `label()`） |
| Mapper | `yichen-erp-finance/.../mapper/FinCollectionLogMapper.java`（两个 `@Select`：按应收/客户查、按承诺日扫） |
| DTO | `dto/{CollectionLogView,CollectionLogRequest,CollectionUpdateRequest,CollectionFollowUpRow,CollectionFollowUpResult}.java` |
| Service | `service/CollectionLogService.java`（单类，含 `promiseStatus()` / `promiseDays()` / `currentPromise()` / `followUp()` / `fillCollectionSummary()`） |
| Controller | `controller/ArapController.java` 追加 5 个方法（复用 `fin:receivable`） |
| 前端 | `yichen-erp-ui/src/api/finance.ts`（5 个封装 + interface）、`views/finance/Receivable.vue`（催收抽屉 + 待跟进弹窗） |
| 测试 | `yichen-erp-admin/src/test/java/com/yichen/CollectionLogTest.java`（22 例） |
| 回归 | `e2e/m85-collection-log.mjs` + 截图 |
| 文档 | 本文件 §11、`docs/progress-log.md`、`AGENTS.md`、`e2e/README.md` |

不新建 Service 接口之外的抽象：催收只服务应收台账一页，没必要抽 SPI。

## 12. 交付记录（2026-12-25 交付）

| 阶段 | 结果 |
|------|------|
| 设计文档 | 自审两轮，改掉 5 处（D5 时点判定、§5.3 与错误码矛盾、T12 自我否定、「当前承诺取哪一条」、§5.1 缺 `customerId`），推送 `b3b7c77` |
| 迁移 | `V81__collection_log.sql`：1 表 + 3 CHECK + 3 部分索引；真机 Flyway v80 → v81 一次成功 |
| 后端 | 5 接口；`paid()` 只看 `status <> 'REVERSED'`（不看作废日期，与坑 63 刻意相反） |
| 测试 | `CollectionLogTest` **22 例全绿**（20 + 真机暴露后补 T19/T20） |
| 真机验收 | **27 项全 PASS**（`/tmp/m85-verify.py` 21 项 + `/tmp/m85-verify2.py` 19 项，含重复覆盖） |
| 浏览器回归 | `e2e/m85-collection-log.mjs` **30 OK / 0 FAIL**，5 张截图 |
| 文档 | 本文件 §12、`docs/progress-log.md`、`AGENTS.md` 坑 156–158、`e2e/README.md` |

### 12.1 实现偏差与订正（4 处）

1. **`promiseDays` 少了第二个出口**（真机抓到，最重要）：只有 `CollectionLogView` 算，`FinReceivable` 列表回填漏了 → 台账「催收」列全退化成「今天到期」/「超 0 天」。补字段 + 抽 `promiseDays(status, promiseDate, today)` 单一算法给两处共用，加 T19（两出口值必须相等）/ T20（NONE 必须是 null 不是 0）。
2. **`paid()` 口径改一次**：原照抄 `AgingService` 的 `status <> 'REVERSED' OR reversed_date > asOf`，T13 挂后才明确「被作废的收款从来没算兑现过」，改为只看 `status`。
3. **T6b 断言写错**：原以为「承诺日 -4 早于收款日 -3」应 KEPT，实际承诺日早于收款日必然 BROKEN——改成 `promiseDate = TODAY-2` 再断言 KEPT。
4. **前端四处列宽 + 一处未捕获 rejection**：台账 12 列 1640 > 容器 1510 导致新增的「催收」列被 `fixed="right"` 挤出可视区；历史表/待跟进表的日期、单号、客户、操作列按最长值重排；`saveCollection` 补 `catch` 收住 `Promise.reject(body)`。

### 12.2 已知缺口（留给后续，不属本里程碑）

| 缺口 | 现状 | 补的时候注意 |
|------|------|--------------|
| 催收提醒（到期未跟进的推送/待办） | 只有「待跟进」清单，要人主动点 | 接待办/消息中心时，`next_follow_date` 是现成的触发点 |
| 客户级承诺 | 不支持，承诺必须挂到具体单据 | 若要做，先回答「客户级承诺兑现了、单据级承诺算什么」 |
| 诉讼时效 / 坏账计提联动 | 不做 | 时效要从「最后一次有效催收日」倒推——本表的 `collect_date` 正好是依据 |
| 催收 KPI / 提成 | 不做 | 按 `created_by` + `collect_date` 聚合即可，不需要新表 |
| 承诺分期 | 不支持，用多条记录表达（D7） | 真要做分期就得把「承诺」独立成实体，不能挂在 log 上 |

