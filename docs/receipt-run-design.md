# M102 应收收款排程与批量收款（Receipt Run）

> 对标：SAP `F-28` 收款并清账 / `FBL5N` 清账工作台、Oracle Receivables `Receipts Workbench`（一次收款多张发票）、用友/金蝶「收款单」、Odoo `account.payment.register`（inbound）。
> 前置：M45（核销作废）、M50（账龄时点重放）、M79（应收票据）、M81（银行存款对账）、M85（催收记录与承诺）、**M101（付款批，本轮的对称模板）**。

## 1. 问题

M101 把应付侧的「一次汇款 = 一张批」补齐了，应收侧仍然是**逐张核销**：`ArapController.settleReceivable` → `ArapService.doSettle`，一张应收出一次收款、一条 `fin_settlement`、一张凭证（`biz_type=RECEIPT`）。

真实场景里，客户月度对账后**一笔回款**结清 6 张销售出库单的情况比「一张一张付」常见得多（客户按对账单总额打款，不看我们的出库单号）。当前形状下：

1. **财务要录 6 次收款**，每次都填同一个到账日期、同一种收款方式、同一个客户——这是系统在要求人工复制自己的数据。
2. **银行流水对不上凭证**。6 次核销 → 6 张凭证 → `1002` 上有 6 行借方、每行一个金额；银行流水是一行 +12,800.00。M81 的按金额一对一勾对只能手工挑行。
3. **没有「这一笔收到了哪几张单」的单据载体**。客户回款单上写的是「12 月货款」，系统里 6 条核销流水彼此无关，谁也说不出这一笔钱对应哪几张出库单、合计多少。

M101 已经验证过这套形状（付款批 `PW`，整批 1 张凭证）能同时解决三个问题，收款侧完全对称——**照抄形状，不照抄代码的语义细节**（借贷方向、票据拦截、催收联动各不相同）。

## 2. 目标与非目标

**做**：一个收款排程页 + 一个收款批单据（单号 `RC`）。排程按「到期窗口 + 客户」列出未结应收（含逾期天数、未结额、最近催收与承诺状态），勾选后可逐行改本次收款额；提交后生成 `fin_receipt_run`，**执行收款**时：N 张应收各写一条 `fin_settlement`（`settle_type=RECEIVE`，带 `batch_id` + `batch_type=RECEIPT_RUN`）留痕、回写 `settled_amount`，**整批只出 1 张凭证**（借 1001|1002 合计一行 / 贷 1122 每张应收一行）。收款批可作废（红冲 1 张凭证 + 回退 N 张应收）。

**不做**：SAP 的自动对账算法（按金额/参考号模糊匹配银行流水到发票）、预收款（客户多付的钱挂在 2203 预收账款，本项目没有预收主数据，见 D7）、多币种与汇率、银企直连与到账文件、同一批次内多收款方式、跨客户合并成一张批、票据收款（走 M79）、收款手续费与银行费用自动入账、收款单 PDF / 邮件、催收承诺的自动兑现判定（M85 是读取时算的，不动它）。

## 3. 决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | **一个收款批 = 一个客户 + 一种收款方式 + 一个收款日** | 与 M101 D1 对称：一笔银行到账不可能跨客户。客户打款时附言里只有一个客户名，凭证贷方 1122 要按单逐行写，才说得清这笔钱抵了哪几张单 |
| D2 | **批次出 1 张凭证**（`biz_type=RECEIPT_RUN`、`biz_id=run.id`）：借 1001|1002 合计一行 / 贷 1122 每张应收一行 | 会计口径「一笔银行到账 = 一张凭证 = 一行流水」。逐张出凭证的方案会被 M81 勾对直接判死（同 M101） |
| D3 | `fin_settlement` 行**仍逐张应收生成**（`settle_type=RECEIVE`），凭证归属上移到批次 | 账龄时点重放、催收承诺判定（`promiseStatus` 读核销流水）、信用敞口（M47）全部按 settlement 行工作，一行代码不用改 |
| D4 | **`fin_settlement` 加 `batch_type`**（`PAYMENT_RUN` / `RECEIPT_RUN`），V89 回填 M101 已有行 | M101 只有 `batch_id`，靠 `settle_type` 就能推断批种；本轮进来第二种批之后，「一个字段承载两类批」会让守卫退化成靠方向猜。显式列 + 迁移回填，守卫按它分支（AGENTS 坑 201） |
| D5 | 带 `batch_type` 的核销行**禁止单独作废**，必须作废整批，文案指向对应页面 | M101 的守卫只拦 `batch_id != null` 且查付款批表，收款批进来后若直接复用会「查付款批查不到 → 报 null 单号」。按 `batch_type` 分流：付款批指「付款排程」，收款批指「收款排程」 |
| D6 | 收款批存在 DRAFT 态，`post` 才动账 | 与 M101 D5 一致：先凑批、核金额、确认到账账户，再执行 |
| D7 | **不做预收抵扣**：会计上客户多付的钱是「预收账款 2203」，本项目没有预收主数据与页面 | 抵扣会改变分录科目（贷 2203 而非 1122），把两种业务塞进一张批，摘要说不清。与 M101 D7 同一取舍（那边是 1123 预付） |
| D8 | 收款方式整批一个：`CASH` / `BANK` / `OTHER`，科目由 `ArapService.settleSubject` 决定 | 不写第二份 method→科目映射（坑 61）。`BILL` 显式拒绝并指向「应收票据」页（票据核销不能走批量，M79 语义是托收/贴现/背书/拒付） |
| D9 | 到期窗口 `dueFrom` / `dueTo`，**`dueTo` 缺省今天**、上限今天 + 90 天，`includeOverdue` 缺省 true | M101 §12 的第 1 条偏差已经证明「必填」会把首屏挡住（坑 70）：排程的默认语义就是「到今天为止已经到期的未结」 |
| D10 | 汇总额（`totalUnsettled / dueCount / overdueCount`）**跟筛选走** | 页面内自证的数字，不与总账对账（坑 64；与存货估值表刻意相反） |
| D11 | 幂等靠状态 CAS（`DRAFT → POSTED` 条件更新 + 查影响行数） | `FinanceService.post` 是「查到即返回」的幂等语义，不抛异常（坑 52） |
| D12 | 部分收款允许（行级 `amount ≤ 未结额`，`amount < 未结额` → `PARTIAL`），每行 > 0 | 实务常见（只付一部分、留尾款）。0 金额行不进凭证（坑 35/45） |
| D13 | 作废只允许 `POSTED`，红冲日期取今天，不 void 原凭证 | 与 M45 / M101 D12 同构：原凭证常落在已关账月份 |
| D14 | 新增 2 个权限码 `fin:receipt-run:view`(MENU) / `fin:receipt-run:manage`(BUTTON)，**动态取号**（当前 `max(id)=207` → 208/209） | 坑 48/56：不写死 id，逐条 INSERT |
| D15 | `VoucherBizType` 加 `RECEIPT_RUN`（「批量收款」）/ `RECEIPT_RUN_REVERSAL`（「批量收款红冲」） | 漏加会让明细账显示原始码（坑 39） |
| D16 | **不动**账龄、资负表、利润表、现金流量表、关账检查清单 | 科目与方向与逐笔收款完全一致（借 1001|1002 / 贷 1122），报表口径天然不变；加检查项会改掉一批既有测试的前置（坑 87） |
| D17 | 候选行带「最近催收 / 承诺状态」，**只读展示**，不参与金额计算 | 收款排程最需要的信息是「这张单催过几次、客户承诺哪天还」。M85 的 `promiseStatus` 是读时算的派生值，排程页直接复用它的口径，不写第二份判定 |

## 4. 口径

### 4.1 候选行（排程）

| 列 | 口径 |
|----|----|
| `docNo` / `bizNo` | 应收单号 + 来源单据号（销售出库 `XS…`） |
| `dueDate` | `fin_receivable.due_date`（客户信用账期在建应收时已算好，M47） |
| `overdueDays` | `today − dueDate`，负数取 0；**`int` 不 `long`**（Long 会被全局 ToStringSerializer 串化，M101 §12 第 3 条） |
| `amount` / `settledAmount` / `unsettledAmount` | 应付额 / 已核销 / 未结（`amount − settled_amount`，内存里算，0 行由 Java 侧计数，坑 47） |
| `suggestedAmount` | **= 未结额**（本项目没有「部分承诺」主数据；客户承诺金额只在催收记录里，不自动带入） |
| `collectCount` / `lastCollectDate` / `promiseStatus` / `promiseDays` | 复用 `CollectionLogService` 的填充口径（M85），**只读** |

分组：按 `customer_id`，组内按 `dueDate` 升序；组头汇总该客户未结合计与张数。**不做「客户信用额度已用」展示**（M47 的敞口是另一个页面的事，塞进来会让人以为这里能改）。

### 4.2 凭证

| 场景 | 借 | 贷 |
|------|----|----|
| 执行 | `1001`/`1002`/（OTHER → `1002`）合计一行 | `1122` 每张应收一行，金额 = 本行收款额 |
| 作废红冲 | `1122` 每张应收一行 | `1001`/`1002` 合计一行 |

摘要格式：`批量收款 RC20261226-001 ← XS20261220-004`（执行）、`批量收款作废 RC20261226-001 → XS20261220-004`（红冲）、末行 `批量收款 RC20261226-001（3 笔）`。

### 4.3 状态机

```
DRAFT ──post──▶ POSTED ──void──▶ VOID
  └──delete──▶（逻辑删除，仅草稿）
```

- `POSTED` 不可改、不可删；`VOID` 不可重复作废、不可执行。
- 应收状态：`OPEN` →（全额）`SETTLED` /（部分）`PARTIAL`；作废回退到 `OPEN` / `PARTIAL`，回退额 > 总额时截 0（与 M101 同一写法定量，`revertedStatus` 的语义）。

## 5. 表结构（V89）

```sql
fin_receipt_run(
  id, tenant_id, doc_no varchar(32), customer_id bigint,
  method varchar(16), receipt_date date,
  total_amount numeric(18,4), item_count int,
  status varchar(16) default 'DRAFT',
  voucher_id bigint, voucher_no varchar(32),
  remark varchar(255),
  version, created_by, created_time, updated_by, updated_time, deleted
)  -- uk(tenant_id, doc_no)；idx(tenant_id, customer_id, receipt_date)

fin_receipt_run_item(
  id, tenant_id, run_id bigint, receivable_id bigint, receivable_doc_no varchar(32),
  due_date date, unsettled_amount numeric(18,4), amount numeric(18,4),
  doc_no, status, remark,          -- BaseEntity 的这三列必须建（坑 15）
  version, created_by, created_time, updated_by, updated_time, deleted
)  -- idx(tenant_id, run_id)

alter table fin_settlement add column batch_type varchar(16);
update fin_settlement set batch_type = 'PAYMENT_RUN' where batch_id is not null and batch_type is null;
create index idx_fin_settlement_batch_type on fin_settlement (tenant_id, batch_type, batch_id);
```

权限：`fin:receipt-run:view`（MENU `/finance/receipt-run`）、`fin:receipt-run:manage`（BUTTON），动态取号 + ADMIN 幂等授权。

## 6. 接口

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/finance/receipt-run/candidates` | view | `dueFrom` / `dueTo`（缺省今天）/ `customerId` / `includeOverdue` |
| GET | `/api/v1/finance/receipt-run` | view | 台账分页：`status` / `customerId` / `receiptFrom` / `receiptTo` / `keyword` |
| GET | `/api/v1/finance/receipt-run/{id}` | view | 详情（含明细 + 客户名） |
| POST | `/api/v1/finance/receipt-run` | manage | 建批（DRAFT） |
| POST | `/api/v1/finance/receipt-run/{id}/post` | manage | 执行（核销 + 1 张凭证 + POSTED，幂等） |
| POST | `/api/v1/finance/receipt-run/{id}/void` | manage | 作废（红冲 + 回退 + REVERSED，仅 POSTED） |
| DELETE | `/api/v1/finance/receipt-run/{id}` | manage | 删草稿 |
| GET | `/api/v1/finance/receipt-run/methods` | view | 结算方式下拉（与 `ArapService` 单一来源） |

## 7. 被否掉的方案

- **D2-alt：逐张核销出 N 张凭证**（改造 `doSettle` 循环调用）。凭证数与银行流水一对一这件事会被永久破坏，M81 的勾对再也对不上；且客户回款单上没有 N 个凭证号可写。
- **新建 `fin_receipt` 收款项替代表**：核销行、账龄重放、催收承诺判定、信用敞口全部按 `fin_settlement` 工作，另建一套等于再造一次 M78 的坑（两套账各说一套）。
- **`batch_id` 不加 `batch_type`，靠 `settle_type` 推断**：能跑，但「一个字段承载两种批」正是坑 201 的问题面（守卫必须知道去查哪张表）。显式列 + 迁移回填一次成本，后续加第三种批（如票据批量托收）时不需要再改语义。
- **预收自动抵扣**（同 M101 D7）：科目会变（2203），两种业务塞一张批。
- **收款批接审批流**（批量收款金额大，看起来该审批）：批是「已经到账了」的凭证载体，审批一个既成事实没有意义；钱到账的审核在银行流水侧（M81 对账）。

## 8. 风险与反向验证

| 风险 | 处置 | 反向验证 |
|------|------|----------|
| 作废后应收回退过头（回退额 > 原额） | 回退额截 0 + 状态按 `revertedStatus` 重算 | T14：作废后 `settled_amount = 0`、状态 `OPEN` |
| 并发两个 `post` 重复核销 | 状态 CAS + 影响行数（坑 52） | T10：`post` 两次，settlement 行数不变、凭证 1 张 |
| 中途有人单独核销了其中一张 | 执行时按**当前**未结额重校，超了抛 10001 整批回滚 | T12 |
| 关账月份执行 | `FinanceService.post` 抛 30004，整批回滚 | T11 |
| 单笔作废收款批里的核销行 | `reverseSettlement` 按 `batch_type` 拒绝并点名 RC 号 | T13 |
| 批次凭证号回填丢失 | `updateById` 必须 `setId`（坑 198） | T15：详情 `voucherNo` 非空 |
| 删草稿后单号回退撞唯一索引 | `selectMaxDocNoIncludeDeleted`（坑 17） | T19 |

## 9. 测试清单（`ReceiptRunTest`）

T1 候选只出未结、按客户分组、组内按到期日升序；T2 逾期天数与 `overdueCount`；T3 `dueTo` 超上限 10001；T4 `includeOverdue=false` 排除逾期但计数保留；T5 不传 `dueTo` 缺省今天；T6 跨客户建批拒；T7 同一应收重复拒；T8 超未结额拒；T9 0 额行拒；T10 收款日未来拒；T11 `BILL` 方式指向「应收票据」页；T12 执行：全额→SETTLED、部分→PARTIAL，settlement 行带 `batch_id` + `batch_type=RECEIPT_RUN`；T13 整批 1 张凭证且借贷相等、**借在 1002 贷在 1122**；T14 `post` 幂等（第二次返回现状、不新增凭证）；T15 关账月 30004 整批回滚；T16 中途被单独核销整批回滚；T17 batch 行禁止单独作废（点名 RC 号）；T18 作废：红冲 + 回退 + `REVERSED`；T19 作废后账龄复原；T20 草稿不能作废 / 已作废不能重复；T21 删草稿与 POSTED 拒删、删后单号不复用；T22 核销行显示批次凭证号 + 字段字典响应含 `RECEIPT_RUN` 中文名。

## 10. 迁移与权限

- `V89__receipt_run.sql`：两张新表 + `fin_settlement.batch_type` + 回填 + 索引 + 权限 208/209（动态取号，逐条 INSERT）+ ADMIN 幂等授权。
- 前端三处同批（坑 49）：路由 `/finance/receipt-run`、`views/layout/Index.vue` 手写 `menus`、`sys_permission` 权限行。

## 11. 验收口径

- `ReceiptRunTest` 全绿 + 相邻类回归（`ArapAgingTest` / `ArapStatementTest` / `SettlementReversalTest` / `SettlementVoucherTest` / `BillReceivableTest` / `CollectionLogTest` / `PaymentRunTest`）
- 真机：造应收（同一客户 2 张 + 另一客户 1 张）→ 建批（全额 + 部分）→ `post` → 核对 1 张凭证（借 1002 / 贷 1122 逐单）、settlement 行 `batch_type`、应收状态与未结额、账龄表数字；`void` → 红冲与回退；页面建批/删除自清理
- 浏览器回归 `e2e/m102-receipt-run.mjs`（≥ 20 项）

## 12. 交付记录（2026-12-26）

**实现结果**：`ReceiptRunTest` **22 例全绿**（T1–T22），相邻回归 7 类 **114 例全绿**（`PaymentRunTest` 21 / `SettlementReversalTest` 10 / `SettlementVoucherTest` 10 / `ArapStatementTest` 19 / `CollectionLogTest` 22 / `BillReceivableTest` 19 / `ArapAgingTest` 13）。前端 `vue-tsc` 0 错误、`npm run build` 通过（id 门禁 0 处）。`e2e/m102-receipt-run.mjs` **24 OK / 0 FAIL**（3 张截图入仓：候选区、台账、详情抽屉）。

**与设计的偏差（3 条，都是设计写完之后才发现的）**：

1. **`fin_settlement.batch_type` 不能省**（D4 原本写成「可选优化」）。落地时确认：M101 的 `reverseSettlement` 守卫写的是「`batchId != null` → 去查付款批表」，收款批进来后同一条分支会拿收款批 id 去查付款批，查不到就把 id 当批号念给用户。改成按 `batch_type` 分流（`RECEIPT_RUN` → 收款批表 + 指「收款排程」），V89 同时回填 M101 的 3 行历史数据；`fillVoucherInfo` 的批次凭证回填 key 也必须带 `biz_type`（两类批 `biz_id` 可能撞号）。
2. **候选行的催收概况直接借用 `CollectionLogService.fillCollectionSummary`**（D17 写的是「复用口径」）。落地时选的是「把查出来的应收列表整体交给它填派生字段再读回来」，而不是自己算——M85 的 `promiseStatus` 是**读时派生**（承诺日收到钱 = KEPT，核销作废又退回 BROKEN），自己算一份必然漂移（坑 61）。
3. **`PREPAY` 的拒绝文案改成「预收款冲抵本项目暂未开放」**：设计 D7 只说「不做预收」，没写怎么拒。真机语义上预收款是 `2203`，与 `1123` 预付不是一回事，README 里也没有预收页面，所以不能像付款侧那样指向某个页面。

**真机验收（2026-12-26，客户「华东贸易有限公司」）**：重启后 V89 应用、权限 208(`fin:receipt-run:view`, MENU) / 209(`fin:receipt-run:manage`, BUTTON) 落库、`fin_settlement.batch_type` 存在且 M101 的 3 行历史核销被回填为 `PAYMENT_RUN`。四步走通：

- `RC20261226-001` 两张应收全额 132（66 + 66）→ `PZ20261226-260` **只有 3 行**（1122 贷 66、1122 贷 66、1002 借 132），两张应收 `SETTLED`，两条 `HX20261226-004/005` 核销行带 `batch_id` + `batch_type=RECEIPT_RUN`；
- 单笔作废被拒：`30002 该核销属于收款批 RC20261226-001，不能单独作废，请在「收款排程」页作废整批`（反向验证守卫真的按币种/批种分流）；
- 作废 → `PZ20261226-261` 红冲（1122 借 66 + 66 / 1002 贷 132），两张应收回 `OPEN`（`settled_amount=0`），核销行 `REVERSED` + `reversed_date=2026-12-26`，批 `VOID`；
- `RC20261226-002` 只对 `YS20261221-002`（逾期 71 天）部分收 40 → `PZ20261226-262`（1002 借 40 / 1122 贷 40），该应收转 `PARTIAL`（余 60 仍在候选区，e2e 里能看到建议收款 ¥60.00）；页面上勾选 → 建批改 10 → 保存 → 台账多一行草稿 → 删除（脚本自清理）。

