# M79 应收票据（收票 / 托收 / 贴现 / 背书 / 拒付） — 设计文档

> 目标：给「客户用票据付款」这条真实业务一个落点。M37 的收款核销只认现金/银行，
> 结算方式 `OTHER` 被当成银行存款（`ArapService.settleSubject` 的注释里自己写着
> 「票据要先有 1121 科目与结算方式主数据，本项目还没有」）。本期补齐 1121 的完整生命周期。

## 1. 现状与三个后果

科目表里 `1121 应收票据` 与 `2201 应付票据` **早就在种子里**（`V2` 起），资产负债表的
「应收票据」「应付票据」两行也早配好了（`BalanceSheetService` 第 60/79 行）。也就是说
**报表留了位置，业务没有入口**，造成三个后果：

1. **客户给承兑汇票时，财务只能记成「银行收款」**：结算方式选 `OTHER` → `settleSubject`
   返回 1002，凭证变成「借 1002 / 贷 1122」。银行账上凭空多了一笔钱、1121 永远是 0，
   月末对银行对账单时这笔永远对不上。
2. **票据到期前没有任何台账**：票号、出票人、承兑人、到期日在系统里不存在，到期忘了托收
   是这类业务最常见的损失（商业承兑到期不提示托收＝放弃追索）。
3. **贴现与背书完全没有科目通道**：贴现息（`6604 财务费用`）无处可记，背书给供应商抵货款
   只能手工做凭证，且**凭证做了、应付却没核销**——账龄表里那笔应付一直挂着，供应商对账对不上。

## 2. 对标

| 系统 | 做法 | 本期对齐的部分 |
|------|------|----------------|
| SAP | 收到票据 = 特别总账标识 `W`（`F-28` 收款时选 W），票据作为「票据收据」单独管理；到期 `FBWE` 托收/贴现 | 「收票即核销应收 + 借 1121」这个主干；**不做** 特别总账标识、票据收据（Bill of Exchange Receivable 的单独凭证类型）、票据组合（portfolio） |
| 用友 U8 / 金蝶 K3 | 「应收票据」模块：收到票据（关联应收单核销）→ 背书 / 贴现 / 托收 / 退票，四类处理单 | 四类动作 + 状态机 + 关联应收核销，语义几乎一一对应 |
| Oracle EBS | `Notes Receivable` 子模块（收票 → 汇款 → 拒付 → 重开） | 「拒付后重开应收」这个出口 |
| Odoo | 无原生票据模块（用 account.payment 的 journal 变通） | 不参考 |

差异化取舍（面向中小离散制造）：**一张表 + 五个状态 + 四个动作接口**，不做处理单子表、
不做票据池/质押、不做部分背书。

## 3. 范围

### 3.1 做

1. **收票登记（收票即记账 + 核销应收）**：一张票据一条记录，登记时 `借 1121 / 贷 1122`，
   并**核销指定的应收单**（必须选一张同客户、未结清、未结余额 ≥ 票面的应收）。
2. **到期托收**：`借 1002 / 贷 1121`，票据终态 `COLLECTED`，现金流入。
3. **贴现**：`借 1002（实收）+ 6604（贴现息）/ 贷 1121（票面）`，终态 `DISCOUNTED`。
   贴现息 = 票面 × 贴现率 × 剩余天数 / 360。
4. **背书转让（抵付应付）**：`借 2202 / 贷 1121`，**同时核销指定的应付单**，终态 `ENDORSED`。
5. **拒付 / 退票**：`借 1122 / 贷 1121` + **新开一张应收**（`BILL_DISHONOR`），终态 `DISHONORED`。
6. **台账与到期提醒**：列表按状态/客户/到期区间筛选，`due_date < 今天` 且仍 `RECEIVED` 的
   行标「已逾期 N 天」。
7. `V75` 给 `1121 / 2201` 补现金流归类（**`6604` 刻意不配**，见 §5-⑧）。

### 3.2 不做（明确）

- 应付票据（`2201` 开票、承兑、到期付款）——单列下一个里程碑 M80，本期只保证 1121 侧闭环。
- 票据池、票据质押/抵押、票据拆分与部分背书、部分贴现。
- 贴现的**筹资活动**归类（附追索权贴现在准则上可归「取得借款收到的现金」，本期统一按经营，见 §5-⑧）。
- 票据影像/附件、票号 OCR、票据主数据表（`bill_type` 用字典码，不建表）。
- 收票环节接审批流（理由：核销本身不经审批，票据等同一种收款结算方式，D8）。
- 与 MES 的任何联动、银行票据池接口、票据利息的分摊/资本化。
- 已托收/已贴现/已背书的票据的任何反做（红冲）——票据是**终态单据**，纠错只能拒付重开（D7）。

### 3.3 决策清单（后文按编号引用）

| # | 决策 | 理由 |
|---|------|------|
| D1 | 一张表 + 五个状态 + 四个动作接口，不做「票据处理单」子表 | 一张票生命周期里每个动作只发生一次，字段够用；子表会让「当前状态」与「最后一行」两处真相 |
| D2 | 收票必须关联一张未结应收，不做「无来源收票」 | 否则贷 1122 没有明细支撑，账龄表与 1122 余额当场不平（坑 78 的反面） |
| D3 | **允许「票面 ≤ 应收未结」（部分核销，应收转 PARTIAL）；拒绝「票面 > 未结」** | 部分核销是既有能力（`settled_amount` 累加），白拿；票据不拆、差额也不挂 2203 预收（那要先有预收台账，本期无） |
| D4 | 托收只进银行 1002，不收现金 | 承兑汇票托收必然回开户行；收现金票据是另一个物种（现票），不在本期 |
| D5 | 背书同 D3：票面 ≤ 应付未结，部分核销可以，超额拒绝 | 与收票口径一致，不给「拆票」留口子 |
| D6 | **不提供 DELETE**，登记错误用「拒付 / 退票」重开 | 收票即记账，凭证一旦生成就不能靠删单据消失；留痕优先 |
| D7 | 四个动作都是终态，任何反做（红冲/撤销）都不做 | 票据的纠错语义是「拒付重开」而不是「撤销处理」；要支持反做就得再造一套红冲凭证，收益远小于风险 |
| D8 | 收票不接审批流 | 核销本身不经审批（M37），票据只是一种收款结算方式；接审批会让「收到票→记账」多一道人为延迟 |
| D9 | `PeriodCloseCheck` 不加票据检查项 | 票据不是期间性业务；逾期是提示不是账不平，列表里标「逾期 N 天」足够 |
| D10 | 四个动作共用 `fin:bill:action` 一个权限码 | 它们都是「对已收票据执行处理」，拆四个码只给角色配置添麻烦 |
| D11 | 拒付新开的应收：`due_date` 取**原应收的 `due_date`**、`biz_date` 取 `actionDate` | finance 模块不依赖 base，读不到客户账期，无法重算到期日；继承原到期日 = 「这张票本来该收钱的那天」，账龄不因拒付而变年轻；`biz_date` 用动作日才符合「新债务在拒付日产生」 |

## 4. 数据模型（V75）

单表 `fin_bill_receivable`（票据本体即单据，动作不外挂子表）：

| 列 | 类型 | 说明 |
|----|------|------|
| `id` / `tenant_id` / `version` / 审计 / `deleted` / `remark` | 继承 `BaseEntity` | |
| `doc_no` | varchar(32) | `BR` + yyyyMMdd + 3 位（坑 17：走 `selectMaxDocNoIncludeDeleted`） |
| `customer_id` / `customer_name` | bigint / varchar(100) | 客户（冗余名称，照坑 58 的一次回填） |
| `bill_type` | varchar(20) | `BANK_ACCEPT` 银行承兑 / `COMMERCIAL_ACCEPT` 商业承兑 |
| `bill_no` | varchar(64) | 票据号，`(tenant_id, bill_no) WHERE deleted=false` 唯一（防同一张票登记两次） |
| `drawer` | varchar(100) | 出票人 |
| `acceptor` | varchar(100) | 承兑人（银承填银行名） |
| `issue_date` / `due_date` | date | 出票日 / 到期日 |
| `amount` | numeric(18,4) | 票面金额 |
| `status` | varchar(16) | `RECEIVED` / `COLLECTED` / `DISCOUNTED` / `ENDORSED` / `DISHONORED` |
| `received_date` | date | 收票日（凭证日期取它，不是录入日） |
| `source_receivable_id` / `source_receivable_no` | bigint / varchar(32) | 核销的应收单 |
| `settlement_id` | bigint | 收票写下的 `fin_settlement`（`method='BILL'`） |
| `settle_voucher_id` / `settle_voucher_no` | bigint / varchar(32) | 收票凭证（借 1121 / 贷 1122） |
| `action_date` | date | 托收/贴现/背书/拒付的动作日 |
| `action_voucher_id` / `action_voucher_no` | bigint / varchar(32) | 动作凭证（背书走核销，也回填这里） |
| `discount_rate` | numeric(8,4) | 年贴现率，百分比数值（3.5 = 3.5%） |
| `discount_days` | int | 剩余天数（落库，便于复核算法） |
| `discount_interest` | numeric(18,4) | 贴现息 |
| `net_amount` | numeric(18,4) | 实收 = 票面 − 贴现息 |
| `endorse_supplier_id` / `endorse_payable_id` / `endorse_payable_no` | | 背书抵付的应付 |
| `dishonor_reason` | varchar(200) | 拒付原因（必填） |
| `dishonor_receivable_id` / `dishonor_receivable_no` | | 拒付新开的应收 |

索引：`(tenant_id, status)`、`(tenant_id, customer_id)`、`(tenant_id, due_date)`、`uk(tenant_id, bill_no) WHERE deleted=false`。

## 5. 口径（改代码前逐条过）

### ① 收票 = 「客户付了钱」，但收到的是票据

`借 1121 应收票据 / 贷 1122 应收账款`。它在**往来侧**与「收款核销」完全同构（应收减少），
在**科目侧**借方不是现金。所以实现上**复用 `ArapService` 的核销通道**，只把结算科目换掉：

- `settleSubject` 增加 `BILL → 1121`（这是唯一一处 method→科目 映射，坑 61）；
- 新增内部入口 `settleWithBill(type, id, req, billId)`，与 M64 的 `settleWithPrepayment` 同范式：
  手工 `settle` 传 `method=BILL` 直接抛 `10001`「票据结算请在『应收票据』页面登记」，
  否则会绕过票据台账造出「有凭证没票据」的核销。
- `fin_settlement.method='BILL'` 留痕，`remark` 带票据单号，客户端「核销记录」能看到这一笔。
- **凭证摘要按结算方式分流**：`postVoucherForSettlement` 里 `method='BILL'` 时写「收票据 BR… → AR…」
  /「票据背书 BR… → AP…」，不要沿用「收款核销 / 付款核销」——否则明细账上这笔会被读成现金收款，
  财务查 1002 时找不到对应流水（摘要与科目不一致是查账最费时的一类问题）。

**必须关联应收**（D2）：不收「无来源票据」。原因：纯收票时贷方 1122 没有对应的应收单，
总账降了、账龄表没有行，M50 的账龄与 1122 余额立刻对不上（这正是坑 78 的反面）。
真要做「先收票后开票」，先开票生成应收再登记票据。

### ② 收票的校验（六条，全部要测）

| # | 校验 | 错误码 |
|---|------|--------|
| V1 | 客户存在；应收单属于该客户 | 10001 |
| V2 | 应收状态 ∈ {`OPEN`,`PARTIAL`} 且**未结余额 ≥ 票面**（票面小于未结 = 部分核销，可以；票面大于未结 = 拒，D3） | 10001 / 30002 |
| V3 | `bill_no` 非空且未重复登记 | 10001 |
| V4 | `amount > 0`；`issue_date ≤ received_date ≤ 今天`；`due_date > issue_date` | 10001 |
| V5 | `bill_type` ∈ 字典；`drawer`/`acceptor` 非空 | 10001 |
| V6 | `received_date` 所在期间未关账 | 30004（由 `FinanceService.post` 抛，同事务回滚） |

### ③ 四个动作都只允许 `RECEIVED` 出发，且都是终态

`RECEIVED → COLLECTED | DISCOUNTED | ENDORSED | DISHONORED`，**没有回头路**（D7）。
守卫统一：`if (!RECEIVED.equals(status)) throw 30002`，文案按当前状态分开写
（「已托收/已贴现/已背书/已拒付，不能再次处理」——坑 18 的文案分开规矩）。

### ④ 托收：`借 1002 / 贷 1121`

- 金额固定 = 票面，不允许部分托收。
- 校验 `action_date ≥ received_date`、`action_date ≤ 今天`（不要求 ≥ 到期日：提前托收是真实业务，
  但页面要给「未到期」提示）。
- 凭证 `biz_type=BILL_COLLECT`，`biz_id=票据 id`，`biz_no=票据 doc_no`，日期取 `action_date`。
- 只进银行（`1002`）：承兑汇票托收必然回开户行，不收现金（D4）。

### ⑤ 贴现：`借 1002（实收）+ 6604（贴现息）/ 贷 1121（票面）`

- `days = ChronoUnit.DAYS.between(action_date, due_date)`，`days ≤ 0` 抛 `10001`
  「票据已到期，不能贴现（请走托收）」。
- `interest = amount × rate/100 × days / 360`，`setScale(4, HALF_UP)`；
  `net = amount − interest`，`net ≤ 0` 抛 `10001`。
- 三个数都落库（`discount_rate` / `discount_days` / `discount_interest` / `net_amount`），
  否则事后无法复核「这个息是怎么算出来的」——财务最常问的就是这句。
- **凭证行顺序：先借 1002（实收）、再借 6604（贴现息）、最后贷 1121（票面）**（坑 140：
  行序要照设计表排，别照循环自然顺序）；贴现息为 0 时**不加 6604 行**（坑 35：0 金额分录会被
  `FinanceService.post` 拒）。
- 凭证 `biz_type=BILL_DISCOUNT`。

### ⑥ 背书：`借 2202 / 贷 1121` + 核销应付

- 必须选一张**未结清应付**，且**未结余额 ≥ 票面**（票面小于未结 = 部分核销可以，大于 = 拒，D5）→ 复用
  `settleWithBill(PAY, payableId, ...)`，凭证自动是「借 2202 / 贷 1121」。
- 背书给谁不限制「与客户同一主体」（客户 A 的票背书给供应商 B 是常态）；但**应付的供应商必须
  是选定的背书对象**（避免「选了供应商 X 却核销了 Y 的应付」）。
- `fin_settlement` 也留一行（`method='BILL'`，`settle_type=PAY`），
  这样应付详情里的核销记录与收款侧同构；`endorse_payable_no` 落库便于反查。

### ⑦ 拒付：`借 1122 / 贷 1121` + 新开应收

- `dishonor_reason` 必填（≤200）。
- 新开一张 `fin_receivable`：`biz_type=BILL_DISHONOR`、`biz_id=票据 id`、`biz_no=票据 doc_no`、
  客户 = 原客户、`amount` = 票面、`biz_date` = `action_date`、`due_date` = `action_date` + 客户账期
  （复用 M38 的账期天数；客户查不到就 30 天，坑 65 的「查不到就放行 + 留痕」同款）。
- **不回滚原应收**（它已经核销掉了，回滚会让已核销记录消失）：拒付是「应收重新产生」，
  不是「撤销结算」。这也是账龄表能讲清楚「这笔钱什么时候又欠回来的」的前提。
- 凭证 `biz_type=BILL_DISHONOR`；新应收**不再出凭证**（货已经在原来那张应收里记过账了，
  这里只是把 1121 换成 1122，凭证只有一张）。
- 拒付后票据终态；财务若确认收不回来，走既有的坏账/核销作废路径（本期不做坏账）。

### ⑧ 现金流与间接法（两处必须 + 一处预防 + 一条口径实测）

**先看 `CashFlowService` 的实际算法（M79 前先读它，别凭想象）**：只对「与现金方向相反的对方行」
分摊——流入看**贷方**非现金行、流出看**借方**非现金行（`allocateVouchers` 第 198–223 行）。
所以：

- **托收**（借 1002 500 / 贷 1121 500）：流入 500，摊到 1121 → 必须配 item，否则整笔落 `unmapped`。
- **贴现**（借 1002 495 + 借 6604 5 / 贷 1121 500）：流入 495，`denom = 非现金贷方 = 500`，
  `targets` 只有 1121 → **495 全归 1121，6604 的 5 不参与分摊**。
  也就是说贴现的现金流是「销售商品收到 **495**」（净额法），贴现息体现在净额里而不是单列一行。
  三节合计与现金余额仍守恒。这是既有算法的结果，**本期不改**，但要写进已知取舍并在测试里锁死
  （T18 断言 495，不是 500 + (−5)），防止后人「顺手改成毛额」把现金流打平。
- **背书**（借 2202 / 贷 1121）：凭证里没有现金科目 → 整张跳过，不进现金流（正确）。
- **拒付**（借 1122 / 贷 1121）：同样无现金科目，不进现金流（正确）。

必须做的两处：

1. **`1121` 补 `cash_flow_item = '销售商品、提供劳务收到的现金'`** —— 托收与贴现都靠它归类。
2. **`CashFlowIndirectService.AR_CODES` 加 `1121`** —— 经营性应收项目的减少/增加必须含票据存量，
   否则「一张票收进来、还没托收」的期间，间接法 `diff` 必然不为 0（坑 72/73 的判据：
   diff ≠ 0 就是账没分类清楚，这里是「新科目没进清单」）。

预防性一处：

3. `2201` 本期无人使用（应付票据在 M80），也顺手补 `cash_flow_item = '购买商品、接受劳务支付的现金'`，
   避免 M80 上线时又忘一次。

**`6604` 财务费用刻意不配 item**（初稿曾打算顺手补，实现时撤掉了）：

- M53 已定过口径——财务费用是「利息收入 / 利息支出 / 手续费」混在一起的双向科目，
  配单一项目会把两个方向显成一行净额，`ChartOfAccountsTest.legacyExpenseAccountsItemBackfilled`
  就用 `assertNull(6604.item)` 锁着这条；
- 贴现也不需要它：见上，现金流只摊「与现金方向相反的对方行」，6604 借方**根本不参与分摊**，
  净额法不依赖它的 item；
- 将来若出现「只借 6604 / 贷 1002」的纯付息凭证，它落 `unmapped` 是**正确信号**（说明该笔的分摊
  口径需要单独设计），而不是靠一条 item 糊过去。

### ⑨ 与既有守卫的关系

- **`reverseSettlement` 必须拒 `method='BILL'`**：票据的核销一旦被作废，票据台账还显示 `RECEIVED`，
  但应收已经恢复，两个账本各说一套。文案：「票据核销不能在此作废，请用票据的『拒付/退票』」。
  同理 `PrepaymentService` 的作废路径（不走票据）。
- **`PeriodCloseCheck` 不加票据检查项**（D9）：票据不是期间性业务，逾期是提示不是账不平；
  列表里的「已逾期 N 天」足够。
- **`BOOKED_TRANS_TYPES` 不涉及**（那是库存流水白名单，坑 40）。
- **信用敞口（M47）自动正确**：收票 → 应收下降 → 敞口释放；拒付 → 新应收 → 敞口回升。
  不需要改 `SalesCreditService`，但要在测试里锁一条（防后人给票据加「不释放额度」的分支）。

### ⑩ 前端

新页面 `views/finance/BillReceivable.vue`（`/finance/bill-receivable`）：

- 工具栏：单号/票号/客户关键字、状态、到期区间、「只看逾期」开关。
- 表格 12 列：单号 / 收票日 / 客户 / 票据类型（tag：银承=info、商承=warning） / 票号 / 出票人 /
  到期日（逾期标红 + 「逾期 N 天」） / 票面 / 状态 / 来源应收 / 凭证 / 操作。
  **列宽按容器算**（坑 38/59，M78 刚踩过）。
- 行操作：`收票登记`（新建）→ `RECEIVED` 行给「托收 / 贴现 / 背书 / 拒付」四个动作 + 「详情」；
  终态行只给「详情」。
- 四个动作弹窗各自带必填项与红色提示（托收：动作日；贴现：动作日 + 贴现率 + 实时预览贴现息与实收；
  背书：动作日 + 供应商 + 应付单下拉（只列同供应商未结清且未结≥票面的）；拒付：动作日 + 原因必填）。
- 详情抽屉：票据要素 + 「处理记录」区块（动作日 / 动作 / 凭证 / 贴现息 / 背书应付 / 拒付新应收 / 原因）
  + 「票据不是现金：收票时银行账不变」的口径提示。
- 三处同批（坑 49）：`router/index.ts` 加路由、`views/layout/Index.vue` 的 `menus` 数组加
  「应收票据」、`sys_permission` 插权限。

## 6. 实现落点

### 6.1 后端（`yichen-erp-finance`）

| 文件 | 改动 |
|------|------|
| `entity/FinBillReceivable.java` | 新建（继承 `BaseEntity`，5 个状态常量 + `isActionable()`） |
| `mapper/FinBillReceivableMapper.java` | 新建 + `selectMaxDocNoIncludeDeleted`（坑 17）+ 到期逾期统计（可选） |
| `dto/BillReceivableView.java` / `BillReceivableRequest.java` / `BillActionRequest.java` | 新建（`BillActionRequest`: `actionDate` + `rate`/`supplierId`/`payableId`/`reason`，按动作取用） |
| `service/BillReceivableService.java` | 新建：`create` / `collect` / `discount` / `endorse` / `dishonor` / `page` / `detail` / `receivableOptions` / `payableOptions`（**无 delete**，D6） |
| `service/ArapService.java` | `settleSubject` 加 `BILL → 1121`；`settle` 拒手工 `BILL`；新增 `settleWithBill(...)`；`reverseSettlement` 拒 `BILL` |
| `constant/VoucherBizType.java` | 加 `BILL_COLLECT` / `BILL_DISCOUNT` / `BILL_DISHONOR`（背书复用 `PAYMENT`） |
| `service/CashFlowIndirectService.java` | `AR_CODES` 加 `1121` |
| `controller/BillReceivableController.java` | 新建（6 个端点） |

### 6.2 前端（`yichen-erp-ui`）

`views/finance/BillReceivable.vue`（新建）、`api/finance.ts`（类型 + 6 个函数）、
`utils/voucher.ts`（FALLBACK 加 3 条中文名）、`router/index.ts`、`views/layout/Index.vue`、
`views/finance/Receivable.vue`（核销记录弹窗的 method 字典加「票据」）。

### 6.3 测试（`BillReceivableTest`，预计 19 例）

| # | 用例 | 断言 |
|---|------|------|
| T1 | 收票全额核销 | 凭证 借 1121 / 贷 1122；应收 `SETTLED`；`fin_settlement` `method=BILL`；票据 `RECEIVED` |
| T2 | 应收未结 < 票面 | `10001`，无凭证、票据不落库 |
| T3 | 应收已 `SETTLED` | `30002` |
| T4 | 客户不匹配 / 客户不存在 | `10001` |
| T5 | `bill_no` 重复登记 | `10001` |
| T6 | 日期非法（`due_date ≤ issue_date`、`received_date` 未来） | `10001` |
| T7 | 收票期间关账 | `30004`，票据与应收都不变（同事务） |
| T8 | 托收 | 借 1002 / 贷 1121，`COLLECTED`，现金流「销售商品收到」+票面 |
| T9 | 托收后再托收 | `30002` |
| T10 | 贴现（30 天 / 3.6%） | `days=30`、`interest=amount×0.036×30/360`、`net` 正确；凭证三行借 1002 净额 + 借 6604 + 贷 1121 |
| T11 | 贴现息为 0（rate=0） | 只有两行（无 6604 行，坑 35） |
| T12 | 已到期票据贴现 | `10001`「已到期，请走托收」 |
| T13 | 背书抵付应付 | 借 2202 / 贷 1121；应付 `SETTLED`；`fin_settlement(PAY, BILL)`；`ENDORSED` |
| T14 | 背书：应付未结 < 票面 | `10001`（不拆票） |
| T15 | 背书：应付供应商 ≠ 选定供应商 | `10001` |
| T16 | 拒付 | 借 1122 / 贷 1121；新应收 `BILL_DISHONOR` 金额/客户/账期正确；`DISHONORED`；原应收仍 `SETTLED` |
| T17 | 拒付原因空 | `10001` |
| T18 | 现金流的连带 | 托收进「销售商品收到」= 票面；**贴现进「销售商品收到」= 实收（净额法，不是 500 与 −5 两行）**；间接法 `diff=0`（1121 已入 `AR_CODES`）；「未映射」为空 |
| T19 | `reverseSettlement` 打票据核销 | `30002`「请用拒付/退票」 |

外加必跑相邻回归：`ArapAgingTest`（票据不影响账龄口径）、`CashFlowTest`、`CashFlowIndirectTest`、
`BalanceSheetTest`、`LedgerTest`、`ChartOfAccountsTest`。

### 6.4 浏览器回归（`e2e/m79-bill-receivable.mjs`，预计 24 项）

脚本内造数（`page.request` 直调 18080）：建客户 → 销售出库造应收 → 登记票据 → 四个动作各走一遍
（托收一张、贴现一张、背书一张、拒付一张，共 4 张票，余额与状态各不同）。断言：

1. 侧栏「应收票据」入口、页面标题与口径提示；
2. 列表 12 列列头、4 张票的状态 tag 与凭证号；
3. 逾期票标红 + 「逾期 N 天」；
4. 新建弹窗：未选应收时「应收单」下拉为空提示；
5. 贴现弹窗：填 3.6% 后实时预览贴现息与实收与后端算式一致；
6. 拒付原因空被前端拦；
7. 终态行只剩「详情」；
8. 详情抽屉「处理记录」显示动作、日期、凭证号、贴现息/背书应付/拒付新应收；
9. 现金流量表页「销售商品、提供劳务收到的现金」增加额 = 托收 + 贴现实收；
10. 全程无 `pageerror`、无 `code !== 0`。

### 6.5 真机验收（9 步）

1. 重打 jar → 重启 → Flyway 到 v75；
2. `psql` 核对表结构、唯一索引、3 个科目 item、权限码与 ADMIN 授权；
3. 建一张应收（或用既有未结应收）→ 登记票据 → 核对 1121 / 1122 与核销记录；
4. 托收 → 核对 1002 与现金流；
5. 贴现（3.6% / 30 天）→ 核对三行凭证与现金流拆分；
6. 背书 → 核对 2202 与应付状态；
7. 拒付 → 核对新应收与账龄表出现新行；
8. 重复动作全部 `30002`；`reverseSettlement` 打票据核销 → `30002`；
9. 浏览器回归脚本。

## 7. 迁移与权限（V75）

```sql
CREATE TABLE fin_bill_receivable (...);
CREATE UNIQUE INDEX uk_fin_bill_receivable_bill_no ON fin_bill_receivable(tenant_id, bill_no) WHERE deleted = false;
UPDATE fin_account SET cash_flow_item = '销售商品、提供劳务收到的现金' WHERE code = '1121';
UPDATE fin_account SET cash_flow_item = '购买商品、接受劳务支付的现金' WHERE code = '2201';
-- 6604 财务费用不配 item（M53 口径 + 净额法不需要，见 §5-⑧）
-- 权限：fin:bill（MENU，parent=fin）、fin:bill:create、fin:bill:action（BUTTON）
-- 动态取号（坑 48/56：一行一条 INSERT ... VALUES，取号用 (SELECT COALESCE(MAX(id),0) FROM sys_permission) + n）
```

权限码 3 个：`fin:bill`（菜单/查询）、`fin:bill:create`（收票登记）、`fin:bill:action`（托收/贴现/背书/拒付）。
四种动作共用一个「处理」权限——它们都是「对已收票据执行处理」，不需要四个权限码（D10）。

## 8. 接口契约

```
GET    /api/v1/finance/bill-receivables            fin:bill         分页（status/customerId/dueFrom/dueTo/overdue/keyword）
GET    /api/v1/finance/bill-receivables/{id}       fin:bill         详情（含核销与动作留痕）
GET    /api/v1/finance/bill-receivables/receivable-options?customerId=  fin:bill  可核销应收下拉（同客户、OPEN/PARTIAL）
GET    /api/v1/finance/bill-receivables/payable-options?supplierId=     fin:bill  可背书应付下拉（同供应商、未结 > 0）
POST   /api/v1/finance/bill-receivables            fin:bill:create  收票登记 {customerId, billType, billNo, drawer, acceptor,
                                                                    issueDate, dueDate, amount, receivedDate, receivableId, remark}
POST   /api/v1/finance/bill-receivables/{id}/collect   fin:bill:action  {actionDate}
POST   /api/v1/finance/bill-receivables/{id}/discount  fin:bill:action  {actionDate, rate}
POST   /api/v1/finance/bill-receivables/{id}/endorse   fin:bill:action  {actionDate, supplierId, payableId}
POST   /api/v1/finance/bill-receivables/{id}/dishonor  fin:bill:action  {actionDate, reason}
```

**没有 DELETE**（D6）：收票即记账，凭证生成后单据不能消失。

## 9. 自审

**已确认（口径站得住）**

1. **收票复用 `ArapService` 核销通道**而不是自己拼凭证：超额校验、状态推进、乐观锁、
   `fin_settlement` 留痕、期间关账回滚全都白拿，且不会出现「第二份 method→科目 映射」（坑 61）。
2. **票据必须关联应收**：不关联就会出现「总账降了 1122、账龄表没行」，M50 的账龄与 1122 余额
   当场不平（坑 78 的反面）。
3. **贴现行序与 0 息分支**写死：先借 1002、再借 6604、最后贷 1121；息为 0 不出 6604 行。
4. **拒付不开反向凭证撤销原核销**，而是新开应收：撤销会让已核销记录消失、账龄无法解释
   「钱什么时候又欠回来的」。
5. **`reverseSettlement` 拒 `BILL`**：否则票据台账与应收两套账各说一套。
6. **现金流两连带**（1121 的 item + 间接法 `AR_CODES`）与主功能同批，否则页面立刻出现
   `unmapped` 与 `diff != 0`（坑 40/72 同族）。

**写文档时改掉的五处**

1. 原打算「贴现在准则上归筹资、本期按经营」只在 §3.2 一句带过 → 补进 §5-⑧ 的正文，
   并说明「净额法：销售商品收到 495，贴现息体现在净额里」，避免以后有人以为「5 元没进报表」是漏算。
2. 原打算给四个动作各一个权限码 → 合成 `fin:bill:action`（D10），四个码会给角色配置添麻烦，
   而它们本就是同一类操作。
3. 原打算允许「无来源收票（贷 2203 预收）」→ 删掉：预收冲应收会绕开账龄，且要先建预收台账，
   范围翻倍而真实场景极少（D2）。
4. 原打算提供 `DELETE`（「未处理即可删」）→ **整个删掉**：收票即记账，`create` 成功就会有凭证，
   这条接口在任何正常路径下都只会拒绝，属死代码（D6）。
5. 原写「票面必须等于未结金额（票据不能部分核销）」→ 反过来才对：**票面小于未结可以（部分核销），
   大于未结才拒**（D3/D5）。核销部分金额是既有能力，白拿；真正要守的是「票据不拆、差额不挂预收」。

**已知取舍（记下来，别当 bug）**

- 附追索权贴现按经营活动归类（准则允许归筹资，中小简化）。
- **贴现的现金流是净额法**：「销售商品收到 495」而不是「收到 500 + 支付 5」，因为既有算法只摊
  与现金方向相反的对方行（§5-⑧）；三节合计与现金余额仍守恒，只是贴现息不单列成一个项目。
- 不校验「承兑人是否为本行白名单」、不做承兑人信用评级。
- 到期日不强制「≥ 今天」：允许登记已到期票据（补录历史），但贴现会拦。
- 托收没有「已送银行待回款」的中间态（`PRESENTED`）：中小场景到账才算，中间态靠备注。
- 背书不校验票据与应付的币种/税率一致性（本期无多币种）。
- 一张票只能处理一次；若托收被银行退票，走「拒付」而不是「托收失败重试」。

## 10. 交付记录（开发完成后补）

- [x] V75 迁移（`fin_bill_receivable` + 6 索引 + 1121/2201 现金流归类 + 3 条权限，真机已到 v75）
- [x] `BillReceivableService` 五个动作（收票/托收/贴现/背书/拒付）
- [x] `ArapService` 的 BILL 通道（含两处拦截：手工 BILL 核销、票据核销不得走 `reverseSettlement`）
- [x] `BillReceivableTest` 19 例（一次全绿）
- [x] 现金流两连带 + 间接法 `AR_CODES`（1121 已进）
- [x] 前端页面与三处注册（路由 / 手写侧栏 / 权限码）
- [x] 真机 9 步验收（§6.5）：4 张票四动作 + 凭证分录 + 1121 余额 0 + 现金流 1,549.40 + 间接法 diff 0
- [x] `e2e/m79-bill-receivable.mjs`（32 项全绿 / 0 页面错误）
- [x] `AGENTS.md` §7 M79 段 + 坑 141
- [x] `docs/progress-log.md`、`e2e/README.md`

### 10.1 实现与设计的 6 处偏差（以代码为准）

| # | 设计原稿 | 实际实现 | 原因 |
|---|----------|----------|------|
| 1 | 财务菜单父节点写 `fin` | 用真机实测的 `fin:manage`（id=30） | 设计时凭记忆写父节点 code，落库时靠 `SELECT` 纠正 |
| 2 | 收票请求体只有 `customerId` | 加冗余字段 `customerName`（前端下拉带上来，为空时回落到 `customerMap`/`customerId`） | finance 模块不依赖 base，列表要显示客户名又不能跨模块查主数据 |
| 3 | `FinBillReceivable` 自己声明 `docNo`/`status`/`remark` | 三者由 `BaseEntity` 提供，实体里不重复声明 | `BaseEntity` 已含 `doc_no`/`remark`；重复声明会导致 MyBatis-Plus 映射列错位 |
| 4 | 收票后动作日期「不晚于今天」即可 | 追加「不早于收票日」 | 动作日早于收票日会产生「票还没收到就贴现了」的凭证顺序，无法自证 |
| 5 | 贴现息直接 `amount × rate × days / 360` | 同公式，但 `signum() == 0` 时不加 6604 分录 | 坑 35：凭证每条分录必须有且仅有一个正数金额 |
| 6 | V75 给 `6604 财务费用` 配现金流 item「支付其他与经营活动有关的现金」 | **撤回该 UPDATE，改为注释说明刻意不配** | ① M53 已定口径「6604 是利息收/支/手续费双向科目，配单一 item 会把两个方向显成一行净额」并由 `ChartOfAccountsTest.legacyExpenseAccountsItemBackfilled` 的 `assertNull` 锁住（V75 首版直接把这例打红）；② 贴现**不需要**它——`CashFlowService.allocateVouchers` 只摊「与现金方向相反的对方行」，贴现凭证的 6604 借方根本不参与分摊，净额法自动成立（借 1002 299.4 + 借 6604 0.6 / 贷 1121 300 → 归 299.4 到销售商品收到） |
