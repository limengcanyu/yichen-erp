# M78 期间费用报销单红冲联动 — 设计文档

> 前置：M77 期间费用报销单（V73，状态机 `DRAFT → SUBMITTED → APPROVED → PAID`）、
> M45 核销作废/红冲（`docs/settlement-reversal-design.md`，本设计逐条对齐它的口径）、
> M32 会计期间关账、M51 利润表、M52 现金流量表（直接法 + 间接法）、M74 凭证业务类型字典。
>
> 本文补的是 M77 的 **D13 主动留下的取舍**：「审核通过后不可撤销——凭证有错只能走财务侧凭证作废，
> 单据仍显示已审核」。这个口子必须堵上，否则账与单会长期两张皮。

## 1. 现状与三个后果

真机 `yichen_erp`（2026-12-25）核实：

| 事实 | 证据 |
|------|------|
| 报销单只有 4 个业务状态 + 驳回，没有「红冲」 | `FinExpenseClaim.STATUS_*`：`DRAFT/SUBMITTED/APPROVED/PAID/REJECTED` |
| 凭证侧只有「作废」（POSTED → VOID），没有单据级红冲 | `FinanceService.voidVoucher`：置 `VOID`，余额不再计入，凭证从账页消失 |
| 核销已有成熟红冲范式 | `ArapService.reverseSettlement`：不 void 原凭证、另出反向凭证、红冲日期取今天、三写同事务 |
| 真机已有 4 张有效报销单（3 PAID + 1 APPROVED），都带凭证 | `fin_expense_claim` 4 行未删（另有 2 张 e2e 建删的草稿，逻辑删除）；`fin_voucher` 里 `EXPENSE_CLAIM` 4 张 + `EXPENSE_PAYMENT` 1 张 |

三个后果：

1. **审核错了只能去财务侧 `voidVoucher`**：凭证被置 `VOID` 后从账页消失，但报销单仍显示「已审核/已付款」，
   列表里那张单看起来一切正常，账上却没有它——**单据与账簿失去对应关系**，且不满足留痕要求。
2. **`voidVoucher` 要求原凭证日期所属期间开放**：11 月的报销单 12 月发现错了，11 月已关账就物理上冲不了，
   财务只能手工做一张调整凭证并去改摘要，报销侧毫无记录。
3. **没有任何「红冲」入口能把付款一起退回来**：UNPAID 单已经付过款（借 2241 / 贷 1002），
   单独 void 记账凭证会让 2241 留一个借方余额，谁也说不清那 500 块是什么。

## 2. 对标

| 系统 | 对应能力 | 本设计的取舍 |
|------|----------|--------------|
| SAP FI | `FB08` 单张冲销：必填 **冲销原因（reversal reason）**，生成一张与原凭证通过 reversal 字段关联的冲销凭证；冲销过账日期**不落在已关账期间** | 取「reason 必填 + 生成关联的反向凭证 + 日期不落已关账期间」，但冲销日期固定取今天（见 §5-②） |
| Odoo | `account.move._reverse_moves()`：生成 `reversed_entry_id` 指向原分录的反向分录，日期默认取今天 | 同 |
| 用友 / 金蝶 | 「红字冲销」生成负数金额的红字凭证；「作废」是另一件事 | **本项目用「借贷方向互换 + 正数金额」实现红冲**——`FinanceService.post` 明确拒收负金额（坑 35），方向互换与负数红字在账簿上等价 |
| Oracle EBS | AP/AR 的 Reverse 动作，可选当前开放期间 | 不做「用户选期间」，见 §5-② |

**一条重要结论**：红冲不是「撤销历史」，而是「今天记一笔反向分录」。所以原期间的数字**不会**被改写，
这是红冲法与作废法的本质区别，也是 §5-②/⑤ 所有取舍的根源。

## 3. 范围

### 3.1 做

1. 新增单据状态 `REVERSED`（终态）+ 红冲动作 `POST /finance/expense-claims/{id}/reverse`（原因必填）。
2. 三种红冲形态，**一次调用全部覆盖**——张数由「这张单原本有几张凭证」决定，不是由状态决定：

   | 单据形态 | 原有凭证 | 红冲产出 |
   |----------|----------|----------|
   | UNPAID 未付款（`APPROVED`） | `EXPENSE_CLAIM` 1 张（借费用 / 贷 2241） | **1 张** `EXPENSE_CLAIM_REVERSAL`（借 2241 / 贷费用） |
   | UNPAID 已付款（`PAID`） | `EXPENSE_CLAIM` + `EXPENSE_PAYMENT` 2 张 | **2 张**：`EXPENSE_PAYMENT_REVERSAL`（借现金 / 贷 2241）+ `EXPENSE_CLAIM_REVERSAL` |
   | CASH / BANK（`PAID`，审核即付） | 只有 `EXPENSE_CLAIM` 1 张（借费用 / 贷 1001\|1002） | **1 张** `EXPENSE_CLAIM_REVERSAL`（借 1001\|1002 / 贷费用）——现金行方向在红冲里自动反转，不需要单独的付款红冲 |
- 新增两个凭证业务类型：`EXPENSE_CLAIM_REVERSAL`（费用报销红冲）、`EXPENSE_PAYMENT_REVERSAL`（报销付款红冲）。
- `V74`：单据表加 6 列留痕（红冲凭证 ×2 + 红冲日期 + 红冲原因），更新 `status` 列注释，新增权限码 `fin:expense:reverse`。
- 前端：列表「已红冲」标签 + 凭证列同时显示记账/付款/红冲；行操作「红冲」（APPROVED/PAID 才出现）→ 填原因 → 确认；
  详情抽屉显示红冲凭证与原因；顶部提示改写（不再说「不可撤销」）。

### 3.2 不做（明确）

- **不做部分红冲**：一次红冲整单金额。理由：报销单明细是「几笔费用一起报」，部分红冲会让单据余额、
  2241 明细、费用归类三处都要算残余，而中小企业实务就是整单退。
- **不做「红冲后重开」**：不提供「红冲并复制成新草稿」。要重报就新建一张单（复制明细由前端手工填）。
  理由：重开会让单号与审批链被复用，审计上分不清「改过一次」还是「报了两笔」。
- **红冲不走审批流**：由权限码 `fin:expense:reverse` 控制，与 M45 核销作废一致。
  理由：红冲是纠错动作，走审批会让「发现错了」到「改对」多出一整轮等待；留痕靠原因 + 两张凭证。
- **不重述历史期间**：不给「红冲日期选原期间」的选项（§5-②）。
- 不做红冲后恢复（`REVERSED` 是终态）、批量红冲、红冲联动 MES、报销单以外的单据红冲（后续里程碑复用本节的 SPI 思路）。

## 4. 数据模型（V74）

`fin_expense_claim` 加 6 列，全部可空（老单据天然为 null）：

```sql
ALTER TABLE fin_expense_claim
  ADD COLUMN IF NOT EXISTS reverse_voucher_id     BIGINT,
  ADD COLUMN IF NOT EXISTS reverse_voucher_no     VARCHAR(32),
  ADD COLUMN IF NOT EXISTS reverse_pay_voucher_id BIGINT,
  ADD COLUMN IF NOT EXISTS reverse_pay_voucher_no VARCHAR(32),
  ADD COLUMN IF NOT EXISTS reversed_date          DATE,
  ADD COLUMN IF NOT EXISTS reverse_reason         VARCHAR(200);
```

| 列 | 含义 |
|----|------|
| `reverse_voucher_id/no` | 费用红冲凭证（`biz_type=EXPENSE_CLAIM_REVERSAL`） |
| `reverse_pay_voucher_id/no` | 付款红冲凭证（`biz_type=EXPENSE_PAYMENT_REVERSAL`），只有 PAID 单才有 |
| `reversed_date` | 红冲日期 = 红冲当天（不是 `claim_date`，见 §5-②） |
| `reverse_reason` | 红冲原因，**必填**，最长 200 |

`status` 列注释同步加 `REVERSED 已红冲`（`COMMENT ON COLUMN` 覆盖 V73 的注释是合法的，不涉及 Flyway checksum）。

**为什么不加「红冲金额」列**：全额红冲，金额恒等于 `total_amount`，多一列就是多一个可能与明细不一致的字段。

## 5. 口径（改代码前逐条过）

### ① 红冲，不是 void

`FinanceService.voidVoucher` 会把凭证置 `VOID`，凭证从账页上消失；红冲另出反向凭证，原凭证保持 `POSTED`。
本项目已有定论（M45 §5-①），M78 照此执行：**报销单红冲一律走「另出反向凭证」**，
前端不提供跳去凭证作废的入口。

### ② 红冲凭证日期取「今天」，不取 `claim_date`

两条理由，与 M45 §5-② 相同：

1. 原凭证日期（`claim_date`）所在期间**可能已关账**，取原日期会被 `FinanceService.post` 的
   `periodService.requireOpen` 直接拒（`30004`）——红冲就无法落地；
2. 红冲是「今天记一笔反向分录」，不是「修改历史」。

**跨月纠错的标准做法**（写进页面提示，避免用户以为红冲能改上月）：

```
11 月的报销单 12 月发现错了 →
  12 月红冲（12 月费用 −500）→ 12 月重新报一张（claim_date 填 12 月，费用 +500）
结果：11 月保持 500，12 月净 0，账实一致。
```

若确实要重述 11 月（审计调整），本系统不提供，属于「反关账 + 手工调整凭证」的范畴。

### ③ 红冲凭证的科目与方向

用**正数金额 + 借贷互换**（不用负数，`post` 拒收负金额）：

| 原凭证 | 红冲凭证 |
|--------|----------|
| 费用：借 6602 300 / 借 6602 200 / 贷 2241 500 | 借 2241 500 / 贷 6602 300 / 贷 6602 200 |
| 付款：借 2241 500 / 贷 1002 500 | 借 1002 500 / 贷 2241 500 |
| CASH/BANK 单：借 6603 80 / 贷 1001 80 | 借 1001 80 / 贷 6603 80 |

**费用红冲必须按原明细逐行反向**（而不是合并成一行）：原明细摘要（「北京出差机票」「北京出差住宿」）
要原样带回，明细账按摘要追查时才对得上。行数与原凭证一致，只是借方/贷方对调。

摘要：`报销红冲-<报销人>-<类别>`、`报销付款红冲-<报销人>`；remark 写明原凭证号（`红冲原凭证 PZ…-001`）。

### ④ 顺序：先付款、后费用（只有「UNPAID 已付款」才走两步）

净额与顺序无关（都是相加），但固定顺序让 remark 与日志可读：

1. **有 `EXPENSE_PAYMENT` 凭证时**（只有 UNPAID 已付款的单才有）→ 红冲付款（借 1001|1002 / 贷 2241）；
2. 红冲费用（借 2241 / 贷 各项费用科目）。

CASH/BANK 单只有一张凭证，第 1 步直接跳过——**不能用「状态 PAID 就出两张」来判断**，
那会给 CASH/BANK 单凭空造一张没有原凭证的付款红冲（借 1001 / 贷 2241），把 2241 打成借方余额。
判据是 `pay_voucher_id != null`（原付款凭证是否存在），不是 `status == PAID`。

两张凭证与状态更新在**同一个 `@Transactional`** 里，任一失败整笔回滚。

### ⑤ 守卫（按顺序，每条都要有测试）

| # | 守卫 | 错误码 / 文案 |
|---|------|---------------|
| G1 | 单据存在 | `10004` 报销单不存在 |
| G2 | 状态 ∈ {APPROVED, PAID} | `30002` 单据状态为 XXX，只有已审核/已付款的报销单可以红冲 |
| G3 | 原因非空、≤200 字 | `10001` 红冲原因必填（谁批准、凭什么） |
| G4 | 原记账凭证存在且仍 `POSTED` | `30002` 原记账凭证已作废或未记账，无法红冲 |
| G5 | 付款凭证（若有）仍 `POSTED` | `30002` 原付款凭证已作废，无法红冲 |
| G6 | 今天所属期间开放 | `30004`（由 `financeService.post` 抛，不重复实现） |

G2 是**幂等的唯一有效锁**：`FinanceService.post` 对同一 `(biz_type, biz_id)` 是「查到既有就直接返回」的
幂等语义（坑 52），第二次红冲不会撞索引、也不会报错，只会静默返回旧凭证。所以必须靠状态先拦。
G4/G5 的存在意义：凭证若已被财务侧手工作废，账上已经没有它，再红冲就是双重否定（M45 §5-⑤ 同款）。

### ⑥ 三个写操作同事务

`post(付款红冲) → post(费用红冲) → updateById(单据)`，最后一步写状态与 6 个留痕列。
`requireUpdated` 检查 `updateById` 返回 0 行（坑 52：本项目更新 0 行不抛异常）。
任一失败整笔回滚——不允许「凭证红冲了、单据还显示已付款」。

### ⑦ 对既有报表的影响

| 报表 / 视图 | 红冲后 |
|-------------|--------|
| 利润表 | 红冲凭证记在**本期**，本期费用减少（金额为负），原期间不变 |
| 科目余额表 / 明细账 | 自动生效（读 `fin_voucher_line`，`POSTED` 才算） |
| 现金流量表（直接法） | 2241 已配 `支付其他与经营活动有关的现金`（V73），红冲行自动计入；同期间一正一反**净 0**；跨期间本期为正数（现金回流，见下方说明） |
| 现金流量表（间接法） | 走同一批凭证行，`diff` 仍应 0 |
| 审批留痕 | `sys_approval_link` 不动，详情抽屉照常显示原审批链 |
| 凭证列表 biz_type 中文名 | 新增 `EXPENSE_CLAIM_REVERSAL`「费用报销红冲」、`EXPENSE_PAYMENT_REVERSAL`「报销付款红冲」（`VoucherBizType` 唯一来源，坑 74 那类「漏登记」在这里表现为显示原始码） |

**跨期间红冲时「支付其他…」会显示正数**——这是对的，不做取反。`CashFlowService` C1 的
`cashNet = Σ借 − Σ贷 over 现金分录` 已经包含了方向：原凭证现金在贷方（流出，负数），
红冲凭证现金在借方（流入，正数），两者相加自然归零。12 月费用、1 月红冲时，1 月该项就是 **+500**，
含义是「本期现金回流 500」，与 M45 的核销冲销完全同款（那边会让「购买商品支付的现金」变正）。
不要为了「支付类项目不该是正数」去特判——特判会把 `diff` 打歪。

### ⑧ 前后端口径必须同时改

M77 页面顶部提示写着「审核通过即记账，审核后不可撤销——凭证有错只能走财务侧凭证作废」。
M78 落地后**这句话必须改**，否则页面自己说的和按钮能做的事互相矛盾（M77 真机验收踩过一次同类：
后端收到 66 前缀、前端还写「6 开头」）。

## 6. 实现落点

### 6.1 后端（`yichen-erp-finance`）

| 文件 | 改动 |
|------|------|
| `entity/FinExpenseClaim.java` | 加 `STATUS_REVERSED` 常量 + 6 个字段 + `isReversible()` |
| `constant/VoucherBizType.java` | 加 `EXPENSE_CLAIM_REVERSAL("费用报销红冲")`、`EXPENSE_PAYMENT_REVERSAL("报销付款红冲")` |
| `service/ExpenseClaimService.java` | 新增 `reverse(Long id, String reason)`（约 60 行：守卫 → 付款红冲 → 费用红冲 → 状态）+ `postReversal(...)` / `reverseLinesOf(FinVoucher, String)` / `requirePosted(Long, String)`；注入 `FinVoucherMapper` + `FinVoucherLineMapper`（G4/G5 要查原凭证状态、反向分录要读原行，见 §10 偏差） |
| `controller/ExpenseClaimController.java` | 新增 `POST /{id}/reverse`（`@PreAuthorize("hasAuthority('fin:expense:reverse')")`） |
| `dto/ExpenseClaimReverseRequest.java` | 新建（`reason`） |
| `dto/ExpenseClaimView.java` | `of()` 带出 6 个新字段（坑 58：展示字段的每个出口都要过一遍——list / detail / 红冲回包） |

### 6.2 前端（`yichen-erp-ui`）

| 文件 | 改动 |
|------|------|
| `views/finance/Expense.vue` | 状态字典加 `REVERSED`（`danger` 标签「已红冲」）；状态筛选加一项；行操作加「红冲」（`APPROVED/PAID` 且无红冲凭证时显示）；红冲弹窗（textarea 必填 + 红色说明「会生成反向凭证，原期间数字不变」）；凭证列改为「记账 / 付款 / 红冲」三段显示；详情抽屉加红冲区块；顶部提示改写 |
| `api/finance.ts` | 加 `reverseExpenseClaim(id, reason)` + `ExpenseClaimView` 新字段类型 |
| `utils/voucher.ts` | FALLBACK 加两条中文名（后端字典为主，前端兜底） |

**列宽（坑 38/43/59）**：凭证列现在最多要放「PZ-001 / PZ-004 / 红冲 PZ-006」三段，
给 `min-width: 175` + `show-overflow-tooltip`（实测 210 会超总宽，见 §10 偏差）；不加新列，只在该列内做三段拼接，
避免总宽超过可用宽度把「操作」列挤出去。

### 6.3 测试（`ExpenseClaimReversalTest`，预计 14 例）

| # | 用例 | 断言要点 |
|---|------|----------|
| T1 | APPROVED（UNPAID 未付款）红冲 | 1 张 `EXPENSE_CLAIM_REVERSAL`；借 2241 500 / 贷 6602 300 + 200；单据 `REVERSED` + 留痕 4 列 |
| T2 | PAID（UNPAID 已付款）红冲 | **2 张**红冲凭证；2241 借 1,000 / 贷 1,000 净 0；1002 借 500（现金回流） |
| T3 | BANK 单（审核即付）红冲 | **1 张**；借 1002 150 / 贷 6601 150；**不得出现 2241 行**（该单从未挂账） |
| T4 | CASH 单红冲 | **1 张**；借 1001 80 / 贷 6603 80；同样不得出现 2241 行 |
| T5 | DRAFT / SUBMITTED / REJECTED 红冲 | 全部 `30002`，且不产生任何凭证 |
| T6 | 重复红冲 | `30002`「已红冲」，凭证数不变（幂等守卫，见 §5-⑤ G2） |
| T7 | 原因空 / 超 200 字 | `10001` |
| T8 | 今天期间已关账 | `30004`；**单据状态仍 APPROVED、凭证一张都没多**（顺序：先记账后改状态 + 同事务） |
| T9 | 原记账凭证被 `voidVoucher` 后红冲 | `30002`「原记账凭证已作废」 |
| T10 | 原付款凭证被 `voidVoucher` 后红冲 | `30002`「原付款凭证已作废」 |
| T11 | 红冲后不能再付款 / 编辑 / 删除 / 提交 | 四个动作各 `30002` |
| T12 | 现金流：BANK 300 + 同期间红冲 | 直接法「支付其他与经营活动有关的现金」= 0，`unmapped` 空，`balanced` |
| T13 | 跨期间：上月费用、本月红冲 | 上月利润表金额不变、本月为负；直接法上月 −X、本月 +X |
| T14 | 同一单连续两次 `reverse` | 第二次 `30002`，凭证数不变（两次调用顺序执行即覆盖并发语义；`requireUpdated` 的 0 行分支只做代码守卫，不单造并发用例——`updateById` 的 0 行在单线程里造不出来） |

### 6.4 浏览器回归（`e2e/m78-expense-reversal.mjs`，实际 27 项）

**造数必须在脚本内自己完成**（不能依赖真机某张单「还没红冲」——红冲是终态，跑一次就没了）：

1. 脚本用 `fetch` 直调接口拿两个 token：`admin`（页面登录用）与 `test_approver/admin123`
   （真机确有 `EXPENSE_CLAIM` 审批规则「费用报销单审批（M77 验收）」，用 admin 提交会被 C7 拦，必须换人）；
2. `test_approver` 建单（UNPAID 77.70 / 6602 / claim_date=今天）→ 提交；若真机已无规则，`submit` 会一跳进 APPROVED，
   脚本按「最终拿到 APPROVED 即可」断言，两种都通过；
3. `admin` 审批（有 RUNNING 时）→ 单据 APPROVED；
4. 回 UI（admin 已登录）刷新列表，按单号定位这一行 → 点「红冲」→ **原因空着点确认必须被拦**（前端必填）；
5. 填原因 → 确认 → 该行变「已红冲」、凭证列出现红冲凭证号、**「红冲」与「付款」按钮都消失**；
6. 详情抽屉：红冲区块显示红冲日期 / 原因 / 红冲凭证号；
7. 既有已红冲单（001 PAID、005 APPROVED）断言：标签「已红冲」、凭证列三段（记账 / 付款 / 红冲）、无操作按钮；
8. 顶部提示文案已改（全文不含「审核后不可撤销」）；
9. 现金流量表页：该月「支付其他与经营活动有关的现金」与 psql 核对一致；
10. 全程无 `pageerror`、无 `code !== 0` 的接口响应。

**为什么允许脚本留一张 REVERSED 单**：`REVERSED` 是终态、不能删（删除守卫只放 `DRAFT/REJECTED`），
而「红冲动作」必须真的执行一次才验证得了。这些单是验收数据（M77 也留了 4 张），
断言按单号/关键字定位，不依赖固定行数，所以累积不影响后续回归。

### 6.5 真机验收（8 步）

1. 重打 jar → 重启 18080 → 日志确认 `Migrating schema to version 74`；
2. `psql` 核对 6 列存在、`status` 注释含 `REVERSED`、权限码 `fin:expense:reverse` 已授权 ADMIN；
3. 用 M77 留下的 `EX20261225-005`（APPROVED 120）红冲 → 核对 1 张红冲凭证 + 单据 `REVERSED`；
4. 用 `EX20261225-001`（PAID 500）红冲 → 核对 2 张红冲凭证 + 2241 净 0 + 1002 回流 500；
5. 现金流量表 2026-12：报销相关经营流出从 −730 回落到 **−230**（红冲 001 的 500 通过付款红冲回流；
   005 未付款、不进现金流；剩下的正是 002 的 150 + 003 的 80）；
6. 重复红冲 005 → `30002`；
7. 起一张新单走红冲 → 期间关账场景（把 12 月关掉再试）→ `30004` 且状态不变，随后反关账；
8. 浏览器回归 `e2e/m78-expense-reversal.mjs`（列表标签、红冲弹窗必填、详情红冲区块、现金流页面数字）。

## 7. 迁移与权限（V74）

```sql
-- 1) 6 列留痕
-- 2) status / reverse_reason 注释
-- 3) COMMENT ON COLUMN fin_expense_claim.status  →  加 REVERSED 已红冲
-- 4) 权限：fin:expense:reverse（BUTTON，parent = fin:expense），动态取号（坑 48/56）
-- 5) ADMIN 授权（幂等，MAX(id) + ROW_NUMBER）
```

只加 1 个 BUTTON 权限，**不加 MENU**——所以不必改 `router` 与 `layouts/Index.vue` 的手写菜单（坑 49 三处改动的第三处不适用）。

## 8. 接口契约

```
POST /api/v1/finance/expense-claims/{id}/reverse
Authorization: Bearer <token>   （需要 fin:expense:reverse）
Body: { "reason": "金额录错，重报" }
→ Result<ExpenseClaimView>（含 status=REVERSED、reverseVoucherNo、reversePayVoucherNo、reversedDate、reverseReason）

错误：
  10004 报销单不存在
  30002 状态不允许 / 已红冲 / 原凭证已作废
  10001 原因必填
  30004 本期期间已关账（来自 FinanceService.post）
```

## 9. 自审

**已确认正确的点**

1. 与时序无关的净额：UNPAID 全链（挂账 500 → 付款 500 → 付款红冲 500 → 费用红冲 500）2241 借 1,000 贷 1,000 净 0，
   1002 借 500 贷 500 净 0；CASH/BANK 单（一张凭证 + 一张红冲）现金科目同样借贷各一次。
2. `EXPENSE_CLAIM_REVERSAL` / `EXPENSE_PAYMENT_REVERSAL` 与既有 `biz_type` 无冲突（`VoucherBizType` 与真机
   `fin_voucher` 里都没有这两个码）；`biz_id` 用报销单 id，一张单最多各一张，与 `uk_fin_voucher_biz` 相容。
3. 红冲凭证金额恒为正（方向互换），不会触发 `post` 的「每条分录必须有正数金额」（坑 35）。
4. 0 金额不可能出现：明细金额入口就校验 `> 0`（M77 T3），合计因此必为正。
5. `REVERSED` 不进「只看待审批」、不进待付款，也不会被 `approve` / `pay` 命中（各自都有状态守卫）。
6. 不加 MENU 权限 → 不改路由与手写菜单，坑 49 的第三处不适用。

**自审改掉的四处**

1. **原设计想加「红冲金额」列** → 删。全额红冲，金额恒等 `total_amount`，多一列就多一个可能与明细不一致的字段（与 M77 的「服务端重算不采信前端」同理）。
2. **原设计想「红冲日期优先取 claim_date，已关账退今天」** → 改成固定取今天。理由：同一操作两种落点会让用户无法预期，
   而且与 M45 的既有口径分叉（坑 62：同一件事不要两套口径）；跨月纠错的标准做法（本月红冲 + 本月重报）已写进页面提示。
3. **原设计把「原凭证必须 POSTED」只写了一条** → 拆成 G4（记账凭证）+ G5（付款凭证）两条守卫，
   并各配一个用例（T9/T10）。只查记账凭证会让「付款凭证被手工作废」的单悄悄红冲出一张 2241 借方余额。
4. **原设计写「PAID 单一律出 2 张红冲凭证」→ 错**。CASH/BANK 单在审核时就付现了，只有一张凭证，
   按状态判断会给它凭空造一张「借 1001 / 贷 2241」的付款红冲，把 2241 打成借方余额。
   已改成按 **`pay_voucher_id != null`** 判断（§3.1 的三种形态表 + §5-④ + T3/T4 的「不得出现 2241 行」断言）。

**已知取舍（写在这里，避免后面当成 bug）**

- **红冲不改写原期间**（§5-②）：想调整上月数字只能反关账走审计调整路径。
- **红冲原因只做自由文本**，不做原因代码表（对标 SAP 的 reversal reason 代码表留待需要统计时再加，属于「配置化」范畴，M77/M78 都不追）。
- **红冲不做审批**：权限码控制 + 双凭证留痕。
- **`REVERSED` 后 `paidDate` 保留**：它是「这笔钱当时确实付过」的事实，与「后来退回来了」是两件事（同 M51 的「累计量 vs 冲减量」思路，坑 51）。
- **跨期间红冲会让「支付其他与经营活动有关的现金」出现正数**（§5-⑦）：含义是现金回流，不特判。

## 10. 交付记录（2026-12-25 完成）

- [x] V74 迁移（6 列 + 状态注释 + `fin:expense:reverse` 权限，落库 id=190）
- [x] 后端 `reverse` 与两个红冲凭证方法
- [x] `ExpenseClaimReversalTest` 14 例（全绿；与既有 ExpenseClaim / Ledger / ChartOfAccounts 合计 63 例全绿）
- [x] 前端红冲入口与文案
- [x] 真机 8 步验收（§6.5）
- [x] `e2e/m78-expense-reversal.mjs`（27 项全绿 / 0 页面错误，5 张截图）
- [x] `AGENTS.md` §7 M78 段 + 坑 139/140
- [x] `docs/progress-log.md`、`e2e/README.md`

**实现与设计的偏差（以代码为准）**

| 设计原文 | 实际实现 | 原因 |
|----------|----------|------|
| `requirePostedVoucher(bizType, bizId, label)`（按业务键查凭证） | `requirePosted(Long voucherId, String label)` + `reverseLinesOf(FinVoucher, String)`，注入 `FinVoucherMapper` + `FinVoucherLineMapper` | 单据上已存 `voucherId/payVoucherId`，直接按 id 查比再拼 `(biz_type, biz_id)` 更短且不会漏已作废的单；反向分录还要读原凭证行，必须多注一个 line mapper |
| 红冲张数按 `status`（PAID 走两步） | 按 `pay_voucher_id != null`（§5-④ 已改为如此） | `CASH/BANK` 的 `status` 也是 PAID，但没有独立付款凭证（坑 139） |
| 凭证列 `min-width: 210` | 175，且其余 9 列重算（单号 145 / 日期 105 / 报销人 90 / 部门 90 / 类别 100 / 支付 112 / 金额 105 / 状态 88 / 操作 320） | 210 时总宽 1430px 超容器，凭证列被 `fixed="right"` 盖住、「挂账待付款」「业务招待费」各折一行（坑 38/59 第 N 次） |
| 反向行序按「遍历原行」 | 显式「先输出反向借方行、再输出反向贷方行」 | 与原凭证「先借后贷」同序，否则按 `line_no` 断言的测试全错（坑 140） |
| 预计 22 项回归 | 27 项 | 补了「已红冲行只剩详情按钮」「挂账单付款红冲凭证=无」「无未映射告警」等 |

**真机数据留痕**（验收数据，不可删）：`EX20261225-001`（PAID 500 → 红冲 2 张 PZ-007/008）、`EX20261225-005`（APPROVED 120 → 红冲 1 张 PZ-006）、`EX20261225-007/008`（回归造数 → 各 1 张）。
