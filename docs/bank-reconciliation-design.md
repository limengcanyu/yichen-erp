# M81 银行存款对账（银行流水 / 自动匹配 / 余额调节表） — 设计文档

> 目标：给「银行那一侧的账」一个落点。财务侧现在只摸得到企业自己的账——`1002 银行存款`
> 只在两个方向被用到：写（凭证分录的现金腿）和读（总账 / 现金流量表 / 资负表）。
> **银行发来的对账单没有地方录**，于是「1002 余额对不对、差的那几笔是什么」永远只能人工翻流水。

## 1. 现状与三个后果

1. **「账面银行存款对不对」不可回答**：总账说 1002 = X，银行 App 说 Y，差额里有几笔是
   银行手续费没记账、有几笔是支票未兑付、有几笔是企业漏记——系统没有任何抓手，
   财务月结交「余额调节表」时只能手写 Excel。真机 1002 已有 335 张 `POSTED` 凭证，
   任何一笔多记/漏记都只能靠人对。
2. **收付是否真到账没有交叉验证**：M37/M79/M80 让「记账」越来越自动，但**记账不等于到账**。
   一张销售出库的收款凭证做出来了，银行有没有那笔钱进来，系统不比对——
   真机 12 月「销售商品收到的现金」1,549.40 是账面数，不是银行数。
3. **未达账项（在途/未兑付）没有清单**：月末「企业已付银行未付」的支票、「银行已扣企业未记」
   的手续费，是审计与资金管理的核心信息，现在系统里连个字段都没有。

## 2. 对标

| 系统 | 做法 | 本期对齐的部分 |
|------|------|----------------|
| SAP | `FF67` 手工录入银行对账单、`FF.5` 导入电子对账单（MT940）、`FF68` 后处理（解释/清账）；对账单带期初/期末余额 | 「对账单 + 流水行 + 期末余额」的骨架、自动/手工解释、期末余额调节；**不做** MT940/CAMT.053 解析、清账规则表（`OT83`） |
| Oracle EBS | Cash Management：`Bank Statement`（头 + 行）→ `AutoReconciliation`（按金额/日期/参考号）→ 未核对清单 | 「头 + 行 + 自动核对 + 未核对清单」 |
| 用友 U8 / 金蝶 K3 | 出纳管理「银行对账」：期初未达、银行对账单录入、自动对账、余额调节表（四类未达） | 主干一一对应，产物同为「余额调节表」 |
| Odoo | `account.bank.statement` + `account.bank.statement.line` + 对账规则（`account.reconcile.model`）自动生成/勾对分录 | 「一条流水 ↔ 一条分录」的一对一勾对；**不做** 按规则自动生成分录 |

差异化取舍（面向中小离散制造）：**两张表 + 一对一勾对 + 一张调节表**。
不引入「银行账户主数据」（对账主体就是银行存款科目本身）、不做多对多清账、不做电子对账单接口。

## 3. 范围

### 3.1 做

1. **对账单登记**：按「银行存款科目 + 期间（yyyy-MM）」一张，头带 `begin_balance` / `end_balance`；
   流水行手工录入（一次可提交多行），字段含交易日期、摘要、对方户名、银行流水号、收入/支出、银行当日余额。
2. **自动匹配**：按「科目前缀 + 方向一致 + 金额相等 + 日期窗口 ±N 天」把流水行与企业侧的
   凭证现金分录**一对一**勾对；命中多条时按「日期差最小 → 摘要/单号相似 → 凭证 id」定序，取第一条。
3. **手工匹配 / 取消匹配 / 忽略行**：自动匹配不到时人工挑分录；忽略必须有原因（内部划转、
   重复导入等），忽略行不参与匹配、不参与调节表。
4. **余额调节表**：四类未达账项（企业已收银行未收 / 企业已付银行未付 / 银行已收企业未收 /
   银行已付企业未付）+ 银行对账单余额 + 企业账面余额 + `diff` + `openingDiff`，并列出两侧未达明细。
5. **确认 / 重开**：`DRAFT → CONFIRMED`（确认后禁改行、禁匹配）→ 重开需原因并留痕（对齐 `fin_period` 的 `reopen_reason` 范式）。
6. `V77` 建两张表 + 权限 197~199。

### 3.2 不做（明确）

- **文件导入**（CSV/Excel/MT940/CAMT.053）与银企直连、电子对账单接口：解析层是独立工程量，
  且各家银行格式不统一；本期只做页面手工录入（一次多行已能覆盖月均几十笔）。
- **一对多 / 多对一匹配**（合并收款、一笔付款拆多张发票）：勾对的对象是**凭证现金分录行**，
  一笔银行流水天然对一条分录；合并收款的场景在凭证层已经被拆成一行，不需要在流水层再合并。
- **跨账户划转配对**（1002-01 → 1002-02 内部划转自动配对）：两个账户各有一条流水，
  本期各自「手工匹配到同一张凭证的两条分录」即可，不做专门配对动作（明确列为不做）。
- **多币种**：本项目全部 `DECIMAL(18,4)` 本币，无外币账户。
- **自动生成手续费/利息凭证、对账差异自动生成调整凭证**：对账是**旁路校验**，
  发现差异由财务走既有手工凭证（`MANUAL`）修正，本模块一行凭证都不出。
- **修改 `PeriodCloseChecklist`**（不加「未对账」检查项）：新增加检查项会打断所有拿脏数据造前置状态的旧用例（坑 87），
  且「本月是否必须完成对账」是管理制度不是系统约束。
- **改现金流 / 总账 / 资负表 的任何取数**：本模块只读凭证行。
- **`1001 库存现金` 的对账（现金盘点）**：逻辑不同（没有银行流水，靠盘点表），另立里程碑。
- **删除已确认的对账单**、**反确认以外的任何反做**。

## 4. 数据模型（`V77__bank_reconciliation.sql`）

### 4.1 `fin_bank_statement`（对账单头）

| 列 | 类型 | 说明 |
|----|------|------|
| `doc_no` | varchar(32) | `BS` + yyyyMM + 3 位流水，按「账套内该期间最大值 +1」生成（含已删行，坑 17） |
| `account_code` | varchar(32) | 银行存款科目编码（对账主体），如 `1002` / `1002-01` |
| `account_name` | varchar(100) | 冗余科目名（finance 自己查 `fin_account` 填，不跨模块） |
| `period` | varchar(7) | `yyyy-MM`，与 `fin_period.period` 同格式 |
| `begin_balance` | numeric(18,4) NOT NULL | 银行对账单期初余额（银行给的数） |
| `end_balance` | numeric(18,4) NOT NULL | 银行对账单期末余额（银行给的数） |
| `line_count` / `in_total` / `out_total` | int / numeric(18,4) / numeric(18,4) | 派生冗余，行增删改时重算（列表页不必 join 明细） |
| `status` | varchar(16) | `DRAFT` / `CONFIRMED` |
| `confirm_by` / `confirm_time` | bigint / timestamp | 确认留痕 |
| `reopen_reason` / `reopen_time` / `reopen_by` | varchar(500) / timestamp / bigint | 重开留痕（D9） |
| 审计列 | | `id / tenant_id / version / created_* / updated_* / deleted / remark`（`BaseEntity`） |

索引：`uk_fin_bank_statement_period (tenant_id, account_code, period) WHERE deleted = FALSE`（一期一账户一张，D6）；
`uk_fin_bank_statement_doc_no (tenant_id, doc_no) WHERE deleted = FALSE`；`idx (tenant_id, period, status)`。

### 4.2 `fin_bank_statement_line`（银行流水行）

| 列 | 类型 | 说明 |
|----|------|------|
| `statement_id` | bigint NOT NULL | 所属对账单 |
| `account_code` | varchar(32) NOT NULL | 冗余自头（候选分录查询按它过滤，避免 join） |
| `seq` | int NOT NULL | 行号，对账单内从 1 递增 |
| `trade_date` | date NOT NULL | 银行交易日期，必须落在 `period` 内（D7） |
| `summary` | varchar(200) | 银行摘要 |
| `counterparty` | varchar(200) | 对方户名 |
| `ref_no` | varchar(64) | 银行流水号/回单号 |
| `in_amount` | numeric(18,4) NOT NULL DEFAULT 0 | 收入 |
| `out_amount` | numeric(18,4) NOT NULL DEFAULT 0 | 支出 |
| `balance` | numeric(18,4) | 银行当日余额（可空，仅作展示与人工核对） |
| `match_status` | varchar(16) | `UNMATCHED` / `MATCHED` / `IGNORED` |
| `matched_voucher_id` / `matched_voucher_no` | bigint / varchar(32) | 命中的凭证 |
| `matched_line_id` | bigint | 命中的 `fin_voucher_line.id`（一对一唯一键） |
| `matched_type` | varchar(8) | `AUTO` / `MANUAL` |
| `matched_at` | timestamp | 匹配时间 |
| `ignore_reason` | varchar(200) | 忽略原因（`IGNORED` 必填） |
| 审计列 | | 同上 |

约束与索引：
- `CHECK (in_amount >= 0 AND out_amount >= 0 AND ((in_amount > 0) <> (out_amount > 0)))`
  —— **正数 + 方向**，不接受带符号金额（坑 35/44 的同一条纪律，落成库约束而不是只靠 Java 校验）。
- `uk_fin_bank_line_seq (tenant_id, statement_id, seq) WHERE deleted = FALSE`
- `uk_fin_bank_line_voucher (tenant_id, matched_line_id) WHERE matched_line_id IS NOT NULL AND deleted = FALSE`
  —— **一条分录只能被一条流水匹配**，由库兜底（并发下两个手工匹配请求同时命中同一分录时，
  后到者拿 `DuplicateKeyException` → 转 `30002 该分录已被其他流水匹配`）。
- `idx (tenant_id, account_code, trade_date)`、`idx (tenant_id, statement_id, match_status)`

### 4.3 权限（动态取号，坑 48/56）

| code | 类型 | 说明 |
|------|------|------|
| `fin:bank-recon` | MENU | parent `fin:manage`，path `/finance/bank-recon`，sort 65 |
| `fin:bank-recon:create` | BUTTON | 建单 / 改单 / 加删行 |
| `fin:bank-recon:action` | BUTTON | 自动匹配 / 手工匹配 / 取消 / 忽略 / 确认 / 重开 |

真机 `sys_permission` 现状 `MAX(id)=196`（M80 用到 196），本期落 **197~199**；脚本仍按
`(SELECT COALESCE(MAX(id),0)+1 FROM sys_permission)` 逐条动态取，并在 ADMIN 授权处用 `NOT EXISTS` 幂等。

## 5. 业务口径

### 5.1 对账主体（D1）

`fin_account` 中 `category = 'ASSET' AND status = 'ENABLED' AND (code = ? OR code LIKE ? || '%')` 视为该账户。
下拉只出 `code LIKE '1002%'` 的科目（真机目前只有 `1002` 本身；明细化后 `1002-01 工行基本户`
天然可用，不改代码）。`1012 其他货币资金` 不出现在下拉里（它在现金流里算现金等价物，但不是银行账户对账对象）。

### 5.2 自动匹配（D2/D3/D5/D16）

对一张 `DRAFT` 对账单执行 `POST /finance/bank-recon/statements/{id}/auto-match?windowDays=3`：

```
候选分录 = fin_voucher_line l JOIN fin_voucher v
           WHERE v.status = 'POSTED'
             AND l.subject_code  ∈ 账户前缀集合
             AND v.voucher_date BETWEEN l.trade_date - N AND l.trade_date + N
             AND l.id NOT IN (已被任何流水匹配的 matched_line_id)
             AND 方向一致：流水 in_amount > 0 → l.debit_amount = 流水金额
                            流水 out_amount > 0 → l.credit_amount = 流水金额
             AND |金额差| < 0.01（坑 42：按界面精度取容差）
           ORDER BY 日期差 ASC, 摘要相似 DESC, v.id ASC, l.line_no ASC
```

- `N` 默认 3，允许 0~30（`windowDays=0` 表示只认当天，用于验证「窗口外不匹配」）。
- 命中多条时按「日期差最小 → 有参考号/单号互相包含 → 凭证 id 升序」定序取第一条，
  并把「同额候选 > 1」的行计入返回的 `ambiguous` 数（不阻断，但页面提示人工复核）。
- 幂等：`MATCHED` / `IGNORED` 行跳过；重复调用只处理剩余 `UNMATCHED`。
- 落库失败（唯一索引冲突，说明并发被别人抢先）→ 该行计 `conflict` 并继续下一行，**不整单回滚**。
- 返回 `{total, matched, ambiguous, conflict, skipped, unmatched}`，前端据此提示。

### 5.3 手工匹配 / 取消 / 忽略

- 候选接口 `GET /statements/{id}/lines/{lineId}/candidates?windowDays=3`：返回窗口内**未匹配**的现金分录
  （凭证号、日期、摘要、业务单号、借方/贷方），供页面按方向过滤展示。
- 手工匹配 `POST /statements/{id}/lines/{lineId}/match {voucherLineId}`：校验分录属于本账户前缀、
  是 `POSTED`、未匹配、金额与方向一致（**手工也不放宽金额**，D10），然后置 `MATCHED/MANUAL`。
- 取消 `POST .../unmatch`：清 6 列 + 回 `UNMATCHED`；`CONFIRMED` 下禁用。
- 忽略 `POST .../ignore {reason}`：原因必填 ≤200；`IGNORED` 行不可匹配（先取消忽略）。

### 5.4 余额调节表（D4/D11）

`GET /finance/bank-recon/reconciliation?accountCode=&asOf=&statementId=`。
`statementId` 省略时取「该账户 `period <= asOf 所在月` 的最后一张 `CONFIRMED` 对账单」。

**锚点是「对账单的期末日」，不是用户的 `asOf`**（这一点必须先定死，否则 `bankEnd` 是 12-31、
`t1` 是 12-15，两个数字对不上还说不清）：

```
t0 = 该账户最早（按 period）CONFIRMED 对账单的 period 首日
t1 = 选中对账单 period 的最后一天
bankEnd        = 选中对账单的 end_balance
A'（企业已记、银行未记）= POSTED 凭证行（subject 前缀、voucher_date ∈ [t0, t1]、未被任何流水匹配）
S'（银行已记、企业未记）= 流水行（trade_date ∈ [t0, t1]、match_status = 'UNMATCHED'）
  bookReceiptNotBank = Σ A'.debit_amount      企业已收、银行未收
  bookPaymentNotBank = Σ A'.credit_amount     企业已付、银行未付
  bankReceiptNotBook = Σ S'.in_amount         银行已收、企业未收
  bankPaymentNotBook = Σ S'.out_amount        银行已付、企业未付
adjustedBank = bankEnd + bookReceiptNotBank - bookPaymentNotBank + bankPaymentNotBook - bankReceiptNotBook
bookBalance  = Σ(借 - 贷) over 账户前缀、voucher_date <= t1   ← 企业账面余额（全量，不截 t0）
openingDiff  = bookBalance(<= t0 - 1 天) - 首张对账单的 begin_balance   ← 正数 = 企业账期初比银行多
diff         = adjustedBank - bookBalance + openingDiff   ← 扣掉期初差之后的差，期望 0
balanced     = |diff| < 0.01
```

**`diff` 的推导（实现时照着对，别凭直觉写符号）**：

```
V  = 期间内企业账面净额 = M_net + (A'.借 - A'.贷)            M_net = 已匹配分录净额
S  = 期间内银行流水净额 = M_net + (S'.in - S'.out)
bookBalance(t1) = bookBalance(t0-1) + V
adjustedBank    = bankEnd + (A'.借 - A'.贷) + (S'.out - S'.in)
                = bankEnd + (A'.借 - A'.贷) - (S'.in - S'.out)
若对账单自洽（end = begin + S）：
adjustedBank - bookBalance(t1)
  = begin + S + (A'.借-A'.贷) - (S'.in-S'.out) - bookBalance(t0-1) - M_net - (A'.借-A'.贷)
  = begin - bookBalance(t0-1) = -openingDiff
∴ diff = adjustedBank - bookBalance + openingDiff = 0
```

注意 `diff` 里**加了** `openingDiff`（不是减），符号写反会让「期初差 10 元」的账套恒报 −20。

**为什么 `diff` 不强制为 0**：它只可能来自四种情况，这正是本报表的诊断价值（坑 73 精神，不抹平）：
① 首张对账单的 `begin_balance` 与企业账面期初不一致 → 已由 `openingDiff` 单独成行吸收；
② 对账单期间内**漏录/多录流水**；③ 某笔凭证**记错科目**（记到了 1002 之外）；④ 重复匹配/漏匹配。
页面把 `openingDiff` 单独成行，`balanced` 只看「扣掉期初差之后是否吻合」，并把上述原因写进提示条
（黄色提示，不是红条报警——与 M52 间接法 `diff ≠ 0` 同一处理范式）。

**两个已知会让 `diff` 不为 0 但不代表账错的正常情形**，页面必须能解释：

- `balanceMismatch = |end_balance - (begin_balance + in_total - out_total)| >= 0.01`：银行对账单本身
  「期初 + 流水合计 ≠ 期末」（常见的银行手续费/利息未单独列行、或用户漏录一行），此时 `diff` 会带上这块差额。
- 选中对账单**不是最新一期**（用户补录上月）：`A'` 只算到该期期末，之后的凭证行自然不进——这是正确的。

**边界**：`A'` / `S'` 都只统计 `[t0, t1]`，否则首张对账单之前的全部凭证行都会被算成「企业已收银行未收」，
调节表永久不平（坑 76：守卫/统计范围必须按业务对象限定）。`asOf` 不得晚于今天；
该账户无 `CONFIRMED` 对账单时返回 `10001 该账户还没有已确认的银行对账单`。

### 5.5 状态机与守卫

| 动作 | 前置 | 失败码 |
|------|------|--------|
| 建单 | 账户存在且为 1002 前缀、期间 `yyyy-MM`、同账户同期间未有单（唯一索引兜底） | `10001` / 唯一冲突转 `30002` |
| 改单（头） | `DRAFT` | `30002 已确认的对账单不能修改` |
| 加/改/删行 | `DRAFT`；`trade_date` 落在期间内；金额方向合法 | `30002` / `10001` |
| 自动/手工匹配、取消、忽略 | `DRAFT` | `30002` |
| 确认 | `DRAFT`；至少 1 行流水（空对账单无意义） | `10001` |
| 重开 | `CONFIRMED`；原因必填 ≤200 | `10001` |
| 删除 | `DRAFT`（逻辑删除） | `30002` |
| 改 `account_code` / `period` | **一律拒绝**——错就删单重建 | `10001` |
| 加行 | 单张对账单流水 **≤ 200 行**（防止误导入巨大表跑死匹配） | `10001` |
| 自动匹配 | 先查 `requireUpdated` 拿乐观锁，逐行独立事务外循环，冲突只计数 | — |

`in_total / out_total / line_count` 每次行变更后重算；`end_balance` 与 `begin_balance + (in_total - out_total)`
不符时返回派生标记 `balanceMismatch = true`（**只提示不拦**：银行对账单因手续费等原因可能与流水合计有差，
硬拦会让财务没法录真实数据）。

### 5.6 精度与金额纪律

全部金额 `BigDecimal` + `DECIMAL(18,4)`；比较用 `0.01` 容差（坑 42）；流水金额**只存正数**，
方向由 `in_amount / out_amount` 哪个非零决定（库约束兜底）；凭证分录方向由 `debit_amount / credit_amount` 决定。

## 6. 关键决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | 对账主体 = 银行存款科目，**不建银行账户主数据表** | 科目本身可命名 `1002-01 工商银行基本户`；建账户表会多一套编号并与现金流/总账口径分叉。历史上本仓已否决多个「无真实需要的主数据表」 |
| D2 | 对账单**按月一张**（`account_code + period` 唯一） | 银行对账单天然按月；一期一张才能给「期末余额」这个锚点，调节表离不开它 |
| D3 | 勾对对象是**凭证现金分录行**，不是结算单/应付单 | 电子账里唯一不可变、且与银行金额一一对应的是分录；结算单在 M80 明确「付款不经 `fin_settlement`」，挂它会漏掉一半现金腿 |
| D4 | 调节表**按 t0 截断**未达账项、`bookBalance` 用全量 | 首张对账单之前的历史凭证若也进「未达」，调节表永久不平（坑 76） |
| D5 | **一对一**匹配，一条分录只能被一条流水匹配（库级部分唯一索引） | 多对一/一对多需要分摊算法与「部分匹配金额」字段，规模翻倍；中小离散制造一笔流水对一笔分录占绝大多数 |
| D6 | 同账户同期间**只允许一张**对账单 | 两张同期对账单会有两个 `end_balance`，调节表就说不清用哪个 |
| D7 | `trade_date` 必须落在期间内 | 跨期流水应录到它所属的对账单里，否则 `t0/t1` 截断后调节表算不进这笔 |
| D8 | 忽略行**必须填原因**、且不参与调节表 | 忽略是「这笔不需要对」，属于责任动作（与 M68 冻结/解冻必填原因同范式） |
| D9 | 支持**重开**（`CONFIRMED → DRAFT`，必填原因并留痕） | 银行流水录错是常态；不给重开就只能删单重建，反而丢留痕。对齐 `fin_period` 的 `reopen_reason` 范式 |
| D10 | 手工匹配**不放宽金额校验** | 金额不等却能被人工配上，调节表立刻失去意义；金额不等就是「未达」或「凭证记错」，应改凭证 |
| D11 | `diff` 不抹平、`openingDiff` 单独成行 | 让报表保留诊断价值（坑 73）；期初差异是真实存在且常见的情形，合并进 `diff` 会让人以为期间有问题 |
| D12 | 匹配窗口默认 ±3 天、可传 0~30 | 银行入账常比企业记账晚 1~2 天；窗口可调用于自查 |
| D13 | 本模块**不出任何凭证**、不改任何既有取数 | 对账是旁路校验；差异修正走既有手工凭证 |
| D14 | 幂等且**不整单回滚**的自动匹配 | 一条冲突不该让已匹配的几十条白干；用唯一索引兜底 + 计数回报 |
| D15 | 不接审批流 | 对账单是银行凭证的转录，不是内部决策；权限码控制谁可操作 |
| D16 | 无 `DELETE` 硬删接口（只做逻辑删除，且限 `DRAFT`） | 已确认的对账单必须在台账留痕（坑 18） |

## 7. 交付与验收

### 7.1 后端清单

- `V77__bank_reconciliation.sql`：两张表 + 4 个索引 + 1 个 CHECK + 3 条权限（动态取号 + ADMIN 幂等授权）
- `entity/FinBankStatement.java`、`entity/FinBankStatementLine.java`
- `mapper/FinBankStatementMapper.java`（含 `selectMaxDocNoIncludeDeleted`，坑 17）、`mapper/FinBankStatementLineMapper.java`
  （含候选分录、匹配池、调节表四类未达、余额四条 `@Select`；`<` `<=` `<>` 一律写实体，坑 81）
- `dto/BankStatementSaveRequest.java`、`BankStatementLineRequest.java`、`BankMatchRequest.java`、`BankReconciliationView.java`
- `service/BankReconciliationService.java`（建/改/删/行维护/autoMatch/manualMatch/unmatch/ignore/confirm/reopen/reconciliation）
- `controller/BankReconciliationController.java`（`/api/v1/finance/bank-recon/**`）

### 7.2 前端清单

- `views/finance/BankRecon.vue`：账户 + 期间筛选、对账单列表（状态/余额/笔数/收支合计/余额不平标记）、
  新建抽屉（头 + 多行流水表格录入）、流水明细表（匹配状态 tag、命中凭证号、操作：匹配/取消/忽略）、
  匹配抽屉（候选分录列表，按方向过滤）、调节表抽屉（四类未达 + 双余额 + diff + 明细两张表）、确认/重开
- `api/finance.ts` 加 `BankStatement*` 类型与 10 个函数
- `router/index.ts` 加 `/finance/bank-recon`；`views/layout/Index.vue` 侧栏加「银行对账」（坑 49 三处）

### 7.3 测试清单（`BankReconciliationTest`，23 例）

T1 建单成功 + `doc_no` 形如 `BS202612...`；T2 同账户同期间重复建单 `30002`；T3 `period` 格式非法 `10001`；
T4 账户不是 1002 前缀 `10001`；T5 流水行 `trade_date` 越界 `10001`；T6 收入支出同时非零/都为零 `10001`；
T7 自动匹配命中（金额+方向+窗口）；T8 金额不等不匹配；T9 方向相反不匹配；T10 `windowDays=0` 窗口外不匹配；
T11 同额两条分录 → 取日期最近，另一条仍 `UNMATCHED` + `ambiguous=1`；T12 一条分录被两条流水配 → 第二条 `conflict`；
T13 手工匹配成功 `MANUAL`；T14 手工匹配非本账户分录 `10001`；T15 手工匹配已匹配分录 `10001`；
T16 取消匹配回 `UNMATCHED` 且该分录重新可用；T17 忽略需原因 + 忽略行不进调节表；
T18 `CONFIRMED` 后改行/匹配/删行均 `30002`；T19 重开需原因 + 回 `DRAFT` + 留痕；
T20 调节表：期初一致、全部匹配时 `diff = 0` 且 `balanced`；T21 调节表：期初不一致时 `openingDiff ≠ 0`、`diff` 仍为 0、`balanced` 真
（**这条锁死 §5.4 的符号**：期初差 10 元必须得到 `openingDiff=+10, diff=0`，写成 `-2×openingDiff` 就红）；
T22 调节表：多一条未导入流水 → `bankReceiptNotBook` 命中、`diff = -金额`、`balanced` 假；
T23 `DRAFT` 凭证的分录不进 `A'`（用 JdbcTemplate 插一张 DRAFT 凭证造数，`FinanceService.post` 只产 POSTED）+ 单张对账单超 200 行被 `10001` 拦。

必跑相邻回归：`LedgerTest`、`CashFlowTest`、`CashFlowIndirectTest`、`BalanceSheetTest`、`ChartOfAccountsTest`、
`ArapAgingTest`、`BillPayableTest`、`BillReceivableTest`、`SettlementVoucherTest`、`PeriodCloseChecklistTest`。

### 7.4 真机造数（9 步）

1. 重启后端（Flyway v76 → v77），确认两表 / 4 索引 / 权限 197~199 已建。
2. 查 `1002` 当前账面余额（`reports/general-ledger?subjectCode=1002` 的 `closingBalance`），作为 `begin_balance`。
3. 建 `2026-12` 对账单，录 3 条流水：① 收入 = 某张销售收款凭证的现金借方额、日期同它；
   ② 支出 = 某张采购付款凭证的现金贷方额、日期同它；③ 支出一笔银行已扣企业未记的手续费（如 3.50）。
4. 自动匹配 → ①② 命中、③ 留 `UNMATCHED`；核对 `matched` 数与分录 id。
5. 取消 ② 的匹配 → 回 `UNMATCHED` → 手工匹配回同一分录（验证 `MANUAL` 与候选接口）。
6. 忽略 ③（填原因）→ 调节表里它消失；取消忽略 → 重新回到 `bankPaymentNotBook`。
7. 打开调节表：核对 `bankEnd / adjustedBank / bookBalance / diff / openingDiff / balanced`，
   以及两张明细表的行数与合计是否等于四类金额。
8. 确认对账单 → 再改行 / 再自动匹配 / 删单 全部被 `30002` 拦住；重开填原因 → 恢复 `DRAFT`。
9. 记下全部数字（`end_balance` 与 `begin + in − out` 的差、`diff`、`openingDiff`）作为回归断言基线。

### 7.5 浏览器回归（`e2e/m81-bank-recon.mjs`，约 30 项）

侧栏入口（先展开「财务管理」，坑 133/142）、对账单列表表头与行数、新建抽屉必填校验、
多行录入合计实时、自动匹配结果提示、流水行匹配状态与凭证号、候选抽屉只列同方向未匹配分录、
取消匹配后按钮复原、忽略必须填原因、调节表四类数字与 `diff`/`balanced`、确认后按钮全禁用、
重开填原因恢复、余额不平标记、金额断言一律「正则取数 + ±0.01 容差」（坑 142），
余额类断言与 `general-ledger` 互校而非写死（脚本可重复执行）。

### 7.6 文档同步

`AGENTS.md` §7 M81 段 + 新坑；`docs/progress-log.md` M81 章；`e2e/README.md` 登记 `m81`；
本文件 §10 勾选 + §10.1 偏差表。

## 8. 影响面

**零**。新增两张表、一个页面、一组接口；不修改 `ArapService` / `FinanceService` / `CashFlow*` /
`BalanceSheetService` / `LedgerService` / `PeriodCloseChecklistService` 任何一行。
唯一「共享」的是读取 `fin_voucher_line`（只读）。

## 9. 自审清单

1. 所有金额 `BigDecimal` / `DECIMAL(18,4)`，比较容差 `0.01` ✓
2. 两张表继承 `BaseEntity`（含 `tenant_id / version / deleted / 审计列`），DDL 列出每一列（坑 15）✓
3. 唯一索引都是 `WHERE deleted = FALSE` 部分索引，逻辑删除后可用 ✓
4. 单号生成走「含已删行」的自定义 `@Select`（坑 17）✓
5. 权限不写死 id、逐条动态取号（坑 48/56），ADMIN 授权 `NOT EXISTS` 幂等 ✓
6. 新增菜单三处同改：权限行 + 路由 + 手写侧栏 `menus`（坑 49）✓
7. `@Select` 里 `<` `<=` `<>` 写实体（坑 81）✓
8. 并发敏感写路径检查 `updateById` 返回行数（坑 52）✓ —— 匹配/取消/确认/重开都走 `requireUpdated`
9. `update(null, wrapper)` 显式补 `updated_time/updated_by`（坑 37）✓
10. 统计范围按业务对象限定（`t0/t1`、账户前缀），不数全库（坑 76）✓
11. 「过滤只影响展示、汇总一律全量」还是反过来，已在 §5.4 明确：调节表数字**与银行对账单对账**，
    因此跟着账户 + `asOf` 走，不跟页面筛选（坑 41/64 的判据）✓
12. 0 金额行不产生无意义记录：流水行由 CHECK 强制单侧为正；匹配不做 0 金额匹配（`|金额| < 0.01` 视为不可匹配）✓
13. 不新增 `PeriodCloseCheck` 检查项、不改任何既有取数（坑 87 规避）✓
14. 前端金额断言不写死绝对值、余额与总账互校（坑 142 + M80 教训）✓
15. 前端函数命名先 `grep` 避免与既有同名（坑 144）✓
16. 列表定宽列总和按容器宽度算（坑 38/59）——流水明细 9 列定宽合计控制在 1,150px 内，超长摘要/户名用 `show-overflow-tooltip` ✓
17. 已确认单据的「删除」与「重开」分层（坑 18）：`delete` 限 `DRAFT`，`reopen` 限 `CONFIRMED` ✓
18. 测试造数不能依赖别的类留下的数据；`fin_account` 在 `KEEP_TABLES` 里，本类只读不写科目（坑 28/74）✓
19. 未匹配判定用 `NOT EXISTS (SELECT 1 FROM fin_bank_statement_line ...)`，不用 `NOT IN`（子查询可能带 NULL，坑 83 同源）✓
20. 调节表的 `t0/t1`、`bookBalance` 全量/截断两种口径已在 §5.4 写死；`diff` 的符号有逐步推导，不靠直觉 ✓

## 10. 交付记录（2026-12-25 交付）

- [x] `V77__bank_reconciliation.sql`（两张表 + 7 个索引 + 1 条 CHECK + 权限 197~199 动态取号 + ADMIN 幂等授权）
- [x] 两张表实体 / 两个 mapper（6 条取数 SQL：`selectMaxDocNoIncludeDeleted`、`selectMaxSeq`、`selectCandidateLines`、`selectBookUnmatched`、`selectBankUnmatched`、`selectBookBalance`）
- [x] `BankReconciliationService` + `Controller`（18 端点——4 GET + 14 写，权限三档；`autoMatch` 逐行独立事务）
- [x] `BankReconciliationTest` 23 例（T1~T23）**全绿**
- [x] 前端 `BankRecon.vue` + 三处注册（路由 `/finance/bank-recon`、`api/finance.ts`、侧栏 `menus`）
- [x] 真机 9 步验收（§7.4，`BS202612-001`）
- [x] `e2e/m81-bank-recon.mjs`（**33 OK / 0 FAIL**）
- [x] `AGENTS.md` §7 M81 段 + 坑 145~147
- [x] `docs/progress-log.md`、`e2e/README.md`

### 10.1 实现偏差（5 处，均为开发期新增或明确化）

| # | 设计怎么写 | 实际怎么做 | 为什么 |
|---|-----------|-----------|--------|
| 1 | 流水行表只列业务列 | `fin_bank_statement_line` 多一列 `doc_no`（恒 NULL） | 行实体继承 `BaseEntity`，MyBatis-Plus 的默认 SELECT 会带上 `doc_no`，缺列直接 `column "doc_no" does not exist`（坑 15 第 N 次）。补列比让行实体脱离 `BaseEntity` 更省事，列注释已写明「语义上不使用」 |
| 2 | 未写 | **已匹配的流水行不能改金额与交易日期**（`updateLine` 抛 30002） | 改了金额/日期，已建立的勾对关系就名不副实；而要重配必须先取消匹配。守卫放在改之前，避免「先写坏再回滚」 |
| 3 | 未写 | `detail()` 统一回填 `balanceMismatch` | 该字段是 `@TableField(exist=false)`，只有 `page()` 填过；列表显示「平」、建单返回 `null`、详情页对真正不平的单也显示「平」（坑 58 同款）。改为在 `detail()` 这个唯一构造点回填，列表/详情/建单/改行四个出口一次对齐 |
| 4 | 重开原因 ≤500 | 超 500 字显式抛 10001（不再静默截断） | 原实现 `trimTo(reason, 500)` 会把 501 字静默截成 500 存库，用户看不出自己写超了；真机点验时 501 字重开成功才暴露 |
| 5 | 忽略 = 不进匹配与调节表 | 同上，但**补充语义**：忽略一笔「企业其实已记账」的流水会让调节表差这笔金额 | 真机实测：忽略 0.50 结息后 `diff=0.50 / balanced=false`。这是正确行为——`IGNORED` 只该用于「企业永远不会记账」的流水（银行结息、内部划转、手续费），页面提示与文档 §6.5 已按此措辞 |

真机验收基线（`BS202612-001`，2026-12，账户 1002）：

| 项 | 值 |
|---|---|
| 期初 / 期末 | 2,000.00 / 2,059.00（期初 + 收 100.50 − 支 41.50 = 2,059，自平） |
| 流水 | 6 笔：5 笔与 12 月现金凭证勾对成功（全部 `AUTO`，同额多条 `ambiguous=5`）；1 笔「结息 0.50」银行已收企业未收 |
| 企业账面余额 | 3,033.10（与 `1002` 总账 2026-12 期末一致，回归脚本互校） |
| 调节表 | 期初差 0、调整后银行 3,033.10、差异 0.00、`balanced=true`；企业侧未达 25 条（12 月大量现金腿尚未勾对，属对账工作量而非缺陷） |
| 状态流转 | DRAFT →（忽略结息）CONFIRMED（diff 0.50 不平）→ 重开（带原因）→ 取消忽略 → 再 CONFIRMED（diff 0.00 平） |
