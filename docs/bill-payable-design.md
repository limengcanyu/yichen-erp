# M80 应付票据（开票 / 到期付款 / 退票） — 设计文档

> 目标：给「我方开承兑汇票付供应商」这条真实业务一个落点。M79 把 `1121 应收票据` 的
> 五个动作做完了，`2201 应付票据` 仍只有「客户票据背书给我方抵应付」这一条进账路径
> （M79 的 `endorse`，凭证借 2202 / 贷 1121）。**我方自己开出票、到期去银行付款**这条线
> 至今没有入口：财务只能在拿到银行回单后手工做一张凭证，而那张凭证没有票据台账——
> 到期日忘了、票号查不到、月末「应付票据」余额对不上是哪几张票。

## 1. 现状与三个后果

1. **`2201` 只有贷方来自「背书」，没有我方出票的贷方**：真实业务里应付票据的主要来源是
   「我方开票延期付款」，占应付票据余额的绝大多数。现在这块只能手工凭证，
   `BalanceSheetService` 的「应付票据」行数字与银行票据台账对不上，且**无法回答「下个月哪几张票要到期」**。
2. **「开票 → 付款」这条链断在第二步**：开票可以手工凭证糊过去，到期付款却必然动银行
   （借 2201 / 贷 1002），手工做时**没有人校验这张票是否真的存在、是否已经付过**——
   重复付款没有任何系统级拦截。
3. **供应商退票（我方到期无法兑付）没有出口**：正确做法是「`2201` 转回 `2202`，应付账款重新挂上」，
   手工做时财务常直接冲减应付，结果是**应付账款凭空少了一笔、账龄表上那笔账消失**，
   而实际上欠款还在，只是从票据变回了货款。

## 2. 对标

| 系统 | 做法 | 本期对齐的部分 |
|------|------|----------------|
| SAP | 开出汇票走特别总账标识 `V`（`FBV1`/`F-59`），付款 `F-58` 清账；退票 `F-53`/`FBWE` | 「开票即核销应付 + 借 2201」的主干、到期付款清 2201、退票转回 2202；**不做** 特别总账标识、汇票参数文件、汇票利息计算、票据组合 |
| 用友 U8 / 金蝶 K3 | 「应付票据」模块：开出票据（关联应付单核销）→ 到期付款 / 退票，两类处理单 | 三个动作 + 状态机 + 关联应付核销，语义一一对应 |
| Oracle EBS | `Notes Payable`（AP 子模块）：create → pay / protest → 重开 | 「退票重开应付」这个出口 |
| Odoo | 无原生应付票据模块 | 不参考 |

差异化取舍（面向中小离散制造）：**一张表 + 三个状态 + 三个动作接口**，不做处理单子表、
不做保证金台账、不做银行手续费自动计提、不做带息票据。

## 3. 范围

### 3.1 做

1. **开票登记（开票即记账 + 核销应付）**：登记一张我方开出的票时 `借 2202 应付账款 / 贷 2201 应付票据`，
   并**核销指定的应付单**（必须选一张同供应商、未结清、未结余额 ≥ 票面的应付）。
2. **到期付款**：`借 2201 / 贷 1002`，终态 `PAID`，现金流「购买商品、接受劳务支付的现金」。
3. **退票（我方到期无法兑付、供应商退回）**：`借 2201 / 贷 2202` + **新开一张应付**
   （`BILL_PAYABLE_DISHONOR`），终态 `DISHONORED`。
4. **台账与到期提醒**：列表按状态/供应商/到期区间筛选，`due_date < 今天` 且仍 `ISSUED` 的行标「已逾期 N 天」。
5. `V76` 建表 + 权限；`CashFlowIndirectService.AP_CODES` 加 `2201`。

### 3.2 不做（明确）

- **保证金（`1012 其他货币资金`）与银行承兑手续费**：保证金比例、手续费率是银行合约条款，
  本项目没有「银行合约/授信额度」主数据；且保证金一引进来就要「退回/抵扣」两条尾巴。
  财务可用手工凭证补记（`MANUAL` 类型凭证已支持），不影响 2201 主线。
- **带息票据、票据展期/换票**：换票＝退票 + 重开的组合，本期让财务走两次动作即可，不做专门动作。
- **部分付款、部分退票**：票面固定，一个动作一次性结清（与 M79「部分托收/部分贴现不做」对称）。
- **票据池、票据质押、票据影像/OCR**：同 M79。
- **开票接审批流**（D8）：票据只是「付款结算方式」的登记，核销本身不经审批；
  要控制谁能开票，用权限码 `fin:bill-payable:create` 分配即可。
- **与 MES 的任何联动**、银行票据池接口、`PeriodCloseCheck` 新增检查项。
- **任何反做（红冲/撤销）**：三个动作都是终态（D7），纠错走「退票重开」。
- **无来源开票**：必须关联未结应付（D2）。

### 3.3 决策清单（后文按编号引用）

| # | 决策 | 理由 |
|---|------|------|
| D1 | 一张表 + 三个状态（`ISSUED` / `PAID` / `DISHONORED`）+ 三个动作接口，不做「票据处理单」子表 | 与 M79 D1 同源：一张票每个动作只发生一次，子表会让「当前状态」与「最后一行」两处真相 |
| D2 | 开票必须关联一张未结应付，不做「无来源开票」 | 否则借 2202 没有明细支撑，账龄表与 2202 余额当场不平（坑 78：开账数据要落成既有单据的未清项） |
| D3 | **允许「票面 ≤ 应付未结」（部分核销，应付转 `PARTIAL`）；拒绝「票面 > 未结」** | 与 M79 D3 完全对称：部分核销是既有能力（`settled_amount` 累加），票据不拆、差额不挂 `1123` 预付 |
| D4 | 到期付款只走银行 `1002`，不做现金付款 | 承兑汇票到期必然由开户行划款；「拿现金去付一张承兑汇票」不是真实业务 |
| D5 | **不做保证金（`1012`）与手续费（`6603`）自动记账** | 见 §3.2：缺银行合约主数据；保证金还要配套「退回/抵扣」，本期收益不成比 |
| D6 | **不提供 DELETE**，登记错误用「退票」重开 | 开票即记账，凭证一旦生成就不能靠删单据消失；与 M79 D6 一致 |
| D7 | 三个动作都是终态，不做任何反做 | 与 M79 D7 一致：票据的纠错语义是「退票重开」 |
| D8 | 开票不接审批流 | 票据是一种「延期付款的结算方式」登记，不是新交易；与 M79 D8 对称（收票不接审批） |
| D9 | `PeriodCloseCheck` 不加票据检查项 | 与 M79 D9 一致：逾期是提示不是账不平 |
| D10 | 付款与退票共用 `fin:bill-payable:action` 一个权限码 | 与 M79 D10 一致：「对已开票据执行处理」是一类动作 |
| D11 | 退票新开的应付：`due_date` 取**原应付的 `due_date`**、`biz_date` 取 `actionDate` | 与 M79 D11 对称：finance 不依赖 base，读不到供应商账期；继承原到期日 = 「这笔货款本来该付的那天」，账龄不因退票而变年轻 |
| D12 | 结算方式用**新码 `BILL_PAYABLE`**（不是复用 M79 的 `BILL`） | `settleSubject` 是「一种结算方式 ↔ 一个科目」的唯一映射（坑 61）：`BILL → 1121`、`BILL_PAYABLE → 2201`。复用 `BILL` 会让开票凭证写成「借 2202 / 贷 1121」，把应付票据记成应收票据 |
| D13 | 到期付款**不经 `fin_settlement`**，直接 `FinanceService.post` | 付款的对方科目就是 `2201` 本身，没有 `2202` 可核销——`fin_settlement` 的语义是「往来核销」，让它承载「清票据」会让应付详情里多出一笔与应付金额无关的核销记录 |
| D14 | 票号由**我方填写**，`(tenant_id, bill_no) WHERE deleted=false` 唯一 | 银承的票号由银行给、商承自编；唯一索引防同一张票登记两次（与 M79 同款） |

## 4. 数据模型（V76）

单表 `fin_bill_payable`（票据本体即单据）：

| 列 | 类型 | 说明 |
|----|------|------|
| `id` / `tenant_id` / `version` / 审计 / `deleted` / `remark` | 继承 `BaseEntity` | `doc_no` / `status` / `remark` 由 `BaseEntity` 提供，实体里不重复声明（M79 实测结论） |
| `doc_no` | varchar(32) | `BP` + yyyyMMdd + 3 位（坑 17：走 `selectMaxDocNoIncludeDeleted`） |
| `supplier_id` / `supplier_name` | bigint / varchar(100) | 供应商（冗余名称，照坑 58：`page` / `detail` / 选项三处都要回填——实现上用「保存时落名 + 空值时置 null」而非回查主数据，见 §5-①） |
| `bill_type` | varchar(20) | `BANK_ACCEPT` 银行承兑 / `COMMERCIAL_ACCEPT` 商业承兑 |
| `bill_no` | varchar(64) | 票据号（我方开出），`(tenant_id, bill_no) WHERE deleted=false` 唯一 |
| `payee` | varchar(100) | 收款人（默认 = 供应商名称，可改：集团内代收是真实业务） |
| `acceptor` | varchar(100) | 承兑人（银承填银行名，商承填我方公司名） |
| `issue_date` / `due_date` | date | 开票日 / 到期日 |
| `amount` | numeric(18,4) | 票面金额 |
| `status` | varchar(16) | `ISSUED` / `PAID` / `DISHONORED` |
| `source_payable_id` / `source_payable_no` | bigint / varchar(32) | 核销的应付单 |
| `settlement_id` | bigint | 开票写下的 `fin_settlement`（`method='BILL_PAYABLE'`） |
| `settle_voucher_id` / `settle_voucher_no` | bigint / varchar(32) | 开票凭证（借 2202 / 贷 2201） |
| `pay_date` | date | 付款日 |
| `pay_voucher_id` / `pay_voucher_no` | bigint / varchar(32) | 付款凭证（借 2201 / 贷 1002） |
| `dishonor_date` | date | 退票日 |
| `dishonor_reason` | varchar(200) | 退票原因（必填） |
| `dishonor_voucher_id` / `dishonor_voucher_no` | bigint / varchar(32) | 退票凭证（借 2201 / 贷 2202） |
| `dishonor_payable_id` / `dishonor_payable_no` | bigint / varchar(32) | 退票新开的应付 |

索引：`uk(tenant_id, doc_no) WHERE deleted=false`、`uk(tenant_id, bill_no) WHERE deleted=false`、
`(tenant_id, status)`、`(tenant_id, supplier_id)`、`(tenant_id, due_date)`。

**为什么付款/退票各有一套凭证列而不是复用一组 `action_*`**：M79 用一组 `action_*` 是因为四个动作
互斥、且「有没有额外留痕」由 `discount_*` / `endorse_*` 区分；M80 只有两个终态动作，
但**退票要同时记「退票凭证 + 新开应付」两项**，共用一组列会让「这张票是付掉了还是退掉了」要靠
`status` 反推（坑 139 的判据：能落列的就别靠状态推）。两套列更直白，代价是 4 个空列。

## 5. 口径（改代码前逐条过）

### ① 开票 = 「我用票付了供应商的钱」，往来侧同「付款核销」

`借 2202 应付账款 / 贷 2201 应付票据`。与 M79 的收票完全镜像：往来侧（应付减少）与「付款核销」
同构，科目侧贷方不是现金。所以**复用 `ArapService` 的核销通道**，只把结算科目换掉：

- `ArapService` 新增 `public static final String METHOD_BILL_PAYABLE = "BILL_PAYABLE"`；
  `settleSubject` 增加 `case METHOD_BILL_PAYABLE -> SUBJECT_BILL_PAYABLE`（`2201`）。
- 复用 M79 已有的内部入口 `settleWithBill(type, id, req, billNo)`——`req.method` 传 `BILL_PAYABLE`
  时它自然产出「借 2202 / 贷 2201」。**不新开第二个方法**（多一个入口就多一处「忘了校验」）。
- **供应商归属必须自己校验**：`doSettle` 只做「金额 ≤ 未结」与状态流转，**从不校验 `supplierId`**
  （M79 的背书也是自己校验的）。开票前先 `requirePayable(id)` 比对 `ap.getSupplierId()`，
  否则「选了供应商 X、核销了 Y 的应付」能通过。
- 手工 `settle` 传 `BILL` 或 `BILL_PAYABLE` 一律 `10001`，文案分别指向「应收票据」/「应付票据」页面
  （M79 只拦了 `BILL`，本期要把判别按 method 分流，不能继续用「是不是 BILL」）。
- **凭证摘要与 bizType 必须按 method 分流**（M79 的实现只认「有没有 billNo」，
  本期加 `BILL_PAYABLE` 后若不分流，开票凭证会写成「票据背书」+ `biz_type=PAYMENT`，
  明细账上读成「客户票据背书抵应付」——这正是 M79 花力气避免的那类错账）：

| method | settle_type | 凭证 bizType | 摘要 |
|--------|-------------|--------------|------|
| `BILL` | `RECEIVE` | `RECEIPT` | 收票据 BR… → AR… |
| `BILL` | `PAY` | `PAYMENT` | 票据背书 BR… → AP… |
| `BILL_PAYABLE` | `PAY` | `BILL_ISSUE` | 开立票据 BP… → AP… |

- `fin_settlement.method='BILL_PAYABLE'` 留痕（列宽 `VARCHAR(32)`，够），`remark` 带票据单号。

### ② 开票的校验（六条，全部要测）

| # | 校验 | 错误码 |
|---|------|--------|
| V1 | `supplierId` 非空；应付单属于该供应商 | 10001 |
| V2 | 应付状态 ∈ {`OPEN`,`PARTIAL`} 且**未结余额 ≥ 票面**（小于 = 部分核销可以；大于 = 拒，D3） | 状态不在集合 → `30002`（**service 前置校验**）；金额超额 → `10001`（`doSettle` 也会拦，但前置判据要按状态说人话，坑 18） |
| V3 | `bill_no` 非空、长度 ≤64、未重复登记（前置查一次 + 唯一索引兜底） | 10001 |
| V4 | `amount > 0`；`issue_date ≤ 今天`；`due_date > issue_date` | 10001 |
| V5 | `bill_type` ∈ 字典；`acceptor` 非空；`payee` 空则取 `supplier_name` | 10001 |
| V6 | `issue_date` 所在期间未关账 | 30004（由 `FinanceService.post` 抛，同事务回滚） |

### ③ 两个终态动作：`ISSUED → PAID | DISHONORED`（开票是 `create`，不算「动作」）

守卫统一 `if (!ISSUED.equals(status)) throw 30002`，文案按当前状态分开写
（「已付款」/「已退票，不能再次处理」——坑 18 的文案分开规矩）。

**动作日口径**（与 M79 `actionDate` 同构，但起点是开票日）：

- `pay_date` / `dishonor_date` 不得早于 `issue_date`、不得晚于今天；
- `pay_date` **允许早于 `due_date`**（提前付款是真实业务，页面给「未到期」提示即可）；
- `dishonor_date` 允许早于到期日吗？**允许**——供应商提前提示「这张票有问题」也要能登记，
  但页面提示「未到期退票请确认已与供应商沟通」。

### ④ 到期付款：`借 2201 / 贷 1002`（不经 `fin_settlement`，D13）

- 金额固定 = 票面，不允许部分付款。
- 凭证 `biz_type=BILL_PAY`、`biz_id=票据 id`、`biz_no=票据 doc_no`、日期取 `pay_date`。
- **不做银行余额校验**：系统没有银行账户主数据，1002 有没有钱不是 ERP 能判断的。
- `FinanceService.post` 的幂等语义（坑 139）意味着**重复付款不会自己抛异常**，
  所以守卫只能靠自己：先 `if (status != ISSUED) throw 30002`，写库用 `requireUpdated`。

### ⑤ 退票：`借 2201 / 贷 2202` + 新开应付

- `dishonor_reason` 必填（≤200）。
- 新开一张 `fin_payable`，**走 `ArapService.ensurePayable`**（`biz_type + biz_id` 幂等：已存在就原样返回，
  重复调用不会建两条）：`bizType=BILL_PAYABLE_DISHONOR`、`bizId=票据 id`、`bizNo=票据 doc_no`、
  `supplierId` = 原供应商、`amount` = 票面、`bizDate` = `dishonor_date`、`invoicedAmount=0`、
  `remark` 写「票据退票自 BP…」便于反查；
  `dueDate` = **原应付的 `due_date`**（D11；原应付查不到就取 `dishonor_date + 30`，坑 65 的「查不到就兜底 + 留痕」同款）。
- **不回滚原应付**：它已经核销掉了（`SETTLED`），回滚会让已核销记录消失。退票是「欠款重新产生」，
  不是「撤销核销」——这也是账龄表能讲清「这笔货款什么时候又欠回来的」的前提。
- 新应付**不再出凭证**（货已经在原应付那张凭证里记过账，这里只是把 2201 换回 2202，凭证只有一张）。
- **退票凭据**就是上面那张「借 2201 / 贷 2202」，`biz_type=BILL_PAYABLE_DISHONOR`、`biz_id=票据 id`、
  `biz_no=票据 doc_no`、日期取 `dishonor_date`（**这一条说的是退票凭证，不是新应付的凭证**）。
- 退票后票据终态；后续要再延期付款，就从新应付重新开一张票（= 换票，D 层面不专门支持）。

### ⑥ 与既有守卫的关系

1. **`reverseSettlement` 必须拒 `method ∈ {BILL, BILL_PAYABLE}`**：票据核销一旦被作废，
   票据台账还显示 `ISSUED`，但应付已经恢复，两个账本各说一套。文案按 method 分流：
   「票据核销不能在此作废，请用『应收票据』的拒付/退票」/「…『应付票据』的退票」。
2. **`PeriodCloseCheck` 不加票据检查项**（D9）。
3. **`fin_settlement` 的 `method` 字典**：前端 `Payable.vue` 的 `METHOD` 常量加 `BILL_PAYABLE: '应付票据'`
   （坑 61：`Receivable.vue` / `Payable.vue` 各有一份字典，本期只改应付侧——应收侧的核销记录里
   不会出现 `BILL_PAYABLE`；两份字典要不要抽公共常量另立小任务，不在本期扩范围）。
4. **`BOOKED_TRANS_TYPES` 不涉及**（那是库存流水白名单，坑 40）。
5. **应付账龄（M50）自动正确**：`AgingService` 对 `fin_payable` **不按 `status` 过滤**，而是按
   `fin_settlement` 流水重放算 `outstanding = amount − settled(asOf)`（坑 63）。所以：开票写下的那行
   `settle_type=PAY / method=BILL_PAYABLE` 核销流水会让该应付 `outstanding` 归 0、退出账龄；
   退票新开的应付（`OPEN`、`biz_date=退票日`、`settled=0`）自然重新进账龄。
   不需要改 `AgingService`，但测试里要锁一条（防后人给票据加「不从账龄扣」的分支）。

### ⑦ 现金流与间接法

先按既有算法过一遍（`CashFlowService.allocateVouchers`：流入看贷方非现金行、流出看借方非现金行）：

- **开票**（借 2202 / 贷 2201）：凭证里没有现金科目 → 整张跳过，不进现金流（正确）。
- **付款**（借 2201 / 贷 1002）：流出，`targets` = `2201` 借方 → **必须配 item**，
  `2201` 的 item 在 M79 的 `V75` 里已经配好（「购买商品、接受劳务支付的现金」），本期只需验证。
- **退票**（借 2201 / 贷 2202）：同样无现金科目 → 不进现金流（正确）。

必须做的两处：

1. `CashFlowIndirectService.AP_CODES` **加 `2201`** —— 经营性应付项目的增加/减少必须含票据存量，
   否则「开票了还没付款」的期间，间接法 `diff` 必然不为 0（坑 72/73：diff ≠ 0 就是账没分类清楚，
   这里是「新科目没进清单」）。这是 M79 给 `AR_CODES` 加 `1121` 的镜像。
2. `6603 研发费用` **不要**拿来记手续费（见 D5，本期不做手续费）：若财务手工记「借 6603 / 贷 1002」，
   现金流会落 `unmapped` —— 那是**正确信号**（提示该笔分摊口径需单独设计），不要顺手给 6603 配 item（坑 141）。

### ⑧ 前端

新页面 `views/finance/BillPayable.vue`（`/finance/bill-payables`）：

- 工具栏：单号/票号/供应商关键字、状态、到期区间、「只看逾期」开关、`开票登记` 按钮。
- 表格 10 列：单号 / 开票日 / 供应商 / 类型（tag：银承=info、商承=warning） / 票号 / 到期日
  （逾期红字 + 「逾期 N 天」） / 票面 / 状态 / 凭证 / 操作。**列宽按容器算**（坑 38/59/91）。
- 行操作：`ISSUED` 行给「处理」下拉（`到期付款` / `退票`）+「详情」；终态行只给「详情」。
- 开票登记弹窗：供应商 → 类型 / 票号 / 收款人 / 承兑人 / 开票日 / 到期日 / 票面 / 核销应付（依赖供应商）/
  备注；底部口径提示「保存后立即生成『借 2202 应付账款 / 贷 2201 应付票据』凭证并核销所选应付；
  票面不得超过应付未结金额」。
- 付款弹窗：票据单号、票面、付款日 + 「借 2201 应付票据 / 贷 1002 银行存款」提示 + 未到期提示。
- 退票弹窗：退票日 + 原因（必填）+ 「借 2201 / 贷 2202，并新开一张应付」提示。
- 详情抽屉：票据要素 + 「处理记录」区块（处理方式 / 日期 / 凭证 / 退票原因 / 新开应付）+ 「三个动作都是终态」提示。
- 三处同批（坑 49）：`router/index.ts` 路由、`views/layout/Index.vue` 的 `menus`、`sys_permission` 三条权限。

## 6. 实现落点

### 6.1 后端（`yichen-erp-finance`）

| 文件 | 改动 |
|------|------|
| `entity/FinBillPayable.java` | 新建（继承 `BaseEntity`，3 个状态常量 + 2 个类型常量 + `isActionable()`） |
| `mapper/FinBillPayableMapper.java` | 新建 + `selectMaxDocNoIncludeDeleted(prefix)`（坑 17） |
| `dto/BillPayableSaveRequest.java` | 新建（`supplierId` / `supplierName` / `billType` / `billNo` / `payee` / `acceptor` / `issueDate` / `dueDate` / `amount` / `payableId` / `remark`） |
| `dto/BillPayableActionRequest.java` | 新建（`actionDate` / `reason`，两个动作共用） |
| `service/BillPayableService.java` | 新建：`create` / `pay` / `dishonor` / `page` / `detail` / `payableOptions`（**无 delete**，D6）。`payableOptions` 与 `BillReceivableService.payableOptions` 逻辑相同（`OPEN/PARTIAL` + `LIMIT 100`），两处各 6 行**不抽公共方法**（避免两个 service 互相依赖），但口径必须一致 |
| `controller/BillPayableController.java` | 新建（6 个端点） |
| `service/ArapService.java` | 加 `SUBJECT_BILL_PAYABLE="2201"` + `METHOD_BILL_PAYABLE="BILL_PAYABLE"`；`settleSubject` 加分支；`settle` 手工拦截按 method 分流（`BILL` → 应收票据页，`BILL_PAYABLE` → 应付票据页）；`postVoucherForSettlement` 的摘要与 `bizType` 按 method 三档分流（§5-① 表）；`reverseSettlement` 守卫扩到 `{BILL, BILL_PAYABLE}` |
| `constant/VoucherBizType.java` | 加 `BILL_ISSUE("票据开立")` / `BILL_PAY("票据付款")` / `BILL_PAYABLE_DISHONOR("票据退票")` |
| `service/CashFlowIndirectService.java` | `AP_CODES` 加 `2201` |

**注意 `postVoucherForSettlement` 的签名**：M79 加了第 4 参 `billNo`，本期的三档分流**从 `s.getMethod()` 取值**，
不再加参数（少一个参数就少一处「三个调用点漏传」的风险，坑 139 同族）。

### 6.2 前端（`yichen-erp-ui`）

`views/finance/BillPayable.vue`（新建）、`api/finance.ts`（类型 + 6 个函数）、
`utils/voucher.ts`（FALLBACK 加 3 条中文名）、`router/index.ts`、`views/layout/Index.vue`、
`views/finance/Payable.vue`（`METHOD` 字典加 `BILL_PAYABLE: '应付票据'`）。

**供应商下拉复用 `@/api/base` 的 `supplierApi`**（`pageNum:1, pageSize:200`，与 M79 的客户下拉同写法）——
finance 模块不依赖 base，`supplierName` 由前端带上来落库（M79 的 `customerName` 同款）。

### 6.3 迁移 `V76__bill_payable.sql`

- 建表 + 全列 `COMMENT` + 2 唯一索引 + 3 普通索引（照 §4）；
- **不**再动 `2201` 的现金流 item（`V75` 已配）；**不**动 `6603`（D5 / 坑 141）；
- 3 条权限：`fin:bill-payable`（MENU，parent = `fin:manage`，path `/finance/bill-payables`，sort 64）/
  `fin:bill-payable:create` / `fin:bill-payable:action`，**逐一 `INSERT` + 动态取号**（坑 48/56），
  ADMIN 用 `MAX(id)+ROW_NUMBER()` 幂等授权。

### 6.4 测试 `BillPayableTest`（21 例）

| # | 用例 | 断言要点 |
|---|------|----------|
| T1 | 开票成功 | 票据 `ISSUED`；凭证 `借 2202 / 贷 2201`；`fin_settlement.method=BILL_PAYABLE`；凭证 `biz_type=BILL_ISSUE`；摘要含「开立票据」 |
| T2 | 应付全额核销 | 应付 `SETTLED`，`settled_amount = amount` |
| T3 | 部分核销（票面 < 未结） | 应付 `PARTIAL`；剩余 = 未结 − 票面 |
| T4 | 票面 > 未结 | `10001`，票据未落库、无凭证 |
| T5 | 应付不属于该供应商 | `10001` |
| T6 | 应付已结清（`SETTLED`） | `30002` |
| T7 | 票号重复登记 | `10001`（前置校验），库里仍只有 1 张 |
| T8 | `due_date ≤ issue_date` / `amount ≤ 0` / `issue_date` 晚于今天 | `10001` |
| T9 | 到期付款 | 票据 `PAID`、`pay_date` 落库、凭证 `借 2201 / 贷 1002`、`biz_type=BILL_PAY` |
| T10 | 提前付款（`pay_date < due_date`） | 允许，`PAID` |
| T11 | 重复付款 | 第二次 `30002`，凭证数不变 |
| T12 | 付款日早于开票日 / 晚于今天 | `10001` |
| T13 | 退票 | `DISHONORED`；凭证 `借 2201 / 贷 2202`；新应付 `OPEN`、`biz_type=BILL_PAYABLE_DISHONOR` |
| T14 | 退票后原应付仍 `SETTLED` | 不回滚（金额与状态都不变） |
| T15 | 新应付的 `due_date` 沿原应付、`biz_date` = 退票日 | D11 |
| T16 | 退票原因空 / 201 字 | `10001` |
| T17 | 动作互斥 | `PAID` 后再 `pay`/`dishonor` 均 `30002`；`DISHONORED` 后再 `pay` 同 |
| T18 | 手工 `settle` 传 `BILL_PAYABLE` | `10001`「请在『应付票据』页面登记」 |

**相邻回归（必跑）**：`ArapAging,BalanceSheet,CashFlow,CashFlowIndirect,BillReceivable,Ledger,SettlementReversal,SettlementVoucher,ChartOfAccounts,PurchaseReturn`。
理由：动了 `ArapService` 的凭证分流（`BillReceivable` 必跑）、动了 `AP_CODES`（`CashFlowIndirect`）、
动了 2201/2202 相关报表（`BalanceSheet` / `ArapAging`）、动了扫描全部 bizType 的字典（`Ledger`）。

**现金流与报表三例**（T19–T21，与上表同批）：

| # | 用例 | 断言要点 |
|---|------|----------|
| T19 | 现金流：付款 300 | 「购买商品、接受劳务支付的现金」+300；开票与退票不进现金流 |
| T20 | 间接法 `diff = 0`（开票未付款的期间） | `AP_CODES` 含 2201 后成立；`unmapped` 为空 |
| T21 | 逾期筛选 | `ISSUED` 且 `due_date < today` 命中；`PAID` 不命中；`onlyOverdue` 与 `dueFrom/dueTo` 可叠加 |

### 6.5 真机验收（9 步）

1. 重打 jar → 重启 18080 → 确认 Flyway 到 **v76**；
2. `psql \d fin_bill_payable` 核对列与 6 个索引；`SELECT` 核对 3 条权限（真机 id 预计 **194–196**）与 ADMIN 授权；
3. 造一张未结应付（沿用真机既有 `YF…` 单）；
4. 开票 `BP2026122X-001`（票面 = 应付未结的一部分）→ 核对付：票据 `ISSUED`、凭证 `借 2202 / 贷 2201`、
   应付转 `PARTIAL`、`fin_settlement.method=BILL_PAYABLE`、凭证 bizType 中文显示「票据开立」；
5. 到期付款 `BP…-001` → 凭证 `借 2201 / 贷 1002`、状态 `PAID`、2201 该票归零；
6. 第二张票走退票 → 凭证 `借 2201 / 贷 2202`、新应付 `OPEN`、`2201` 余额回落、原应付仍 `SETTLED`；
7. 守卫：重复付款 `30002`、`reverseSettlement` 打 `BILL_PAYABLE` 核销 `30002`、票号重复 `10001`；
8. 报表交叉：`SELECT SUM(借)−SUM(贷) FROM fin_voucher_line WHERE subject_code='2201'` 与台账
   「`ISSUED` 票面合计」相等；现金流量表「购买商品支付的现金」含付款额、`unmapped` 空、间接法 `diff 0`；
9. 浏览器回归 → 文档同步 → 提交 → 查 CI。

### 6.6 浏览器回归 `e2e/m80-bill-payable.mjs`（约 26 项）

侧栏入口（**先展开「财务管理」**，坑 142）、10 列表头、既有票据的状态与凭证号、商业承兑中文、
终态行只剩「详情」、状态下拉 3 项、付款详情、退票详情（原因 + 新开应付）、开票弹窗未选供应商被拦、
`page.request` 造一张新票、处理下拉两项、付款弹窗口径（2201/1002）、退票原因空被拦、现金流量表
「购买商品」变化、`unmapped` 空、间接法 `diff 0`、全程无 pageerror / 接口 `code≠0`。
**金额断言按 ±0.01 容差**（坑 142）。

## 7. 接口契约

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/finance/bill-payables` | `fin:bill-payable` | 分页（`pageNum/pageSize/status/keyword/supplierId/dueFrom/dueTo/onlyOverdue`） |
| GET | `/api/v1/finance/bill-payables/{id}` | `fin:bill-payable` | 详情 |
| GET | `/api/v1/finance/bill-payables/payable-options?supplierId=` | `fin:bill-payable` | 可核销应付下拉（`OPEN/PARTIAL`，LIMIT 100） |
| POST | `/api/v1/finance/bill-payables` | `fin:bill-payable:create` | 开票登记 |
| POST | `/api/v1/finance/bill-payables/{id}/pay` | `fin:bill-payable:action` | 到期付款 |
| POST | `/api/v1/finance/bill-payables/{id}/dishonor` | `fin:bill-payable:action` | 退票 |

统一 `Result<T>`；单号 `BP + yyyyMMdd + 3 位`。

## 8. 不做与已知取舍（再次点名，避免实现时被「顺手补上」）

1. 保证金（`1012`）与手续费（`6603`）不自动记账（D5）。若后续要做，必须同批引入
   「保证金比例/退回」与「手续费率」两个口径，且 `1012` 要不要配 item 需单独判断——**别在本期顺手配**（坑 141）。
2. 付款不做银行余额校验（无账户主数据）。
3. 退票不生成红冲凭证、不撤销原核销（D7 + §5-⑤）。
4. 不提供 DELETE（D6）。
5. `PeriodCloseCheck` 不加票据项（D9）。
6. 开票不接审批流（D8）。

## 9. 自审（写完逐条复核，供评审用）

| # | 复核项 | 结论 |
|---|--------|------|
| 1 | 三个动作是否都有「终态 + 文案分开」的守卫 | 是（§5-③） |
| 2 | 复用的 `settleWithBill` 在 `method=BILL_PAYABLE` 下产出的凭证是否是「借 2202 / 贷 2201」 | 是：`postVoucherForSettlement` 的 PAY 分支是「借 `SUBJECT_AP` / 贷 `cashSubject`」，`settleSubject(BILL_PAYABLE)=2201`（D12） |
| 3 | 开票凭证的 `biz_type` 会不会误写成 `PAYMENT` | 会，若不改分流。故 §5-① 明确按 method 三档分流，T1 断言 `BILL_ISSUE` |
| 4 | M79 的 `BILL` 链路会不会被本期改动影响 | 三档分流里 `BILL` 两档与现状完全一致（RECEIVE→`RECEIPT`、PAY→`PAYMENT`），摘要文案不变；相邻回归含 `BillReceivableTest` |
| 5 | 手工 `settle` 的拦截是否覆盖两个 method | 是（§5-① 第三条），T18 验 `BILL_PAYABLE`，M79 的 T14 仍验 `BILL` |
| 6 | `reverseSettlement` 是否两个 method 都拒 | 是（§5-⑥-1），真机验收第 7 步验 |
| 7 | 付款为什么不走 `fin_settlement` | D13：没有 `2202` 可核销；走核销会让应付详情出现与应付无关的核销行 |
| 8 | 退票的新应付会不会与原应付撞唯一索引 | `fin_payable` 的唯一键是 `uk_fin_payable_biz (tenant_id, biz_type, biz_id) WHERE deleted=FALSE`（`V12` 建），退票用 `BILL_PAYABLE_DISHONOR` + 票据 id，与原应付的 `biz_type`（如 `PURCHASE_RECEIVE`）+ 入库单 id 不同，不撞 |
| 9 | 退票新应付的 `due_date` 从哪来 | D11：原应付 `due_date`；原应付查不到（理论上不会，因开票时已核销过它）兜底 `退票日 + 30` |
| 10 | 现金流三张凭证各归哪 | 开票不进、付款进「购买商品支付」、退票不进（§5-⑦），T19 锁 |
| 11 | 间接法为什么要加 `2201` | §5-⑦：经营性应付含票据存量，否则开票未付款期间 `diff ≠ 0`；T20 锁 |
| 12 | 有没有顺手改 `6603` / `1012` 的 item | 没有（D5 + 坑 141），本文档 §8-1 明确禁止 |
| 13 | 权限是否动态取号、ADMIN 是否幂等授权 | §6.3 要求（坑 48/56） |
| 14 | 前端是否三处同批 + 字典是否补 | §5-⑥-3 + §6.2（坑 49/61） |
| 15 | 测试是否覆盖「部分核销」「超额」「重复动作」「期间关账」 | T3/T4/T11/T17 + `FinanceService.post` 抛 30004（与 M79 T6 同款，本轮不单列，靠 `ArapService` 既有用例兜） |
| 16 | 与 M79 的命名是否容易混 | method 用 `BILL_PAYABLE`（值），凭证 bizType 用 `BILL_ISSUE/BILL_PAY/BILL_PAYABLE_DISHONOR`，两者**不同域**（`fin_settlement.method` vs `fin_voucher.biz_type`），文档与代码注释都要写明 |
| 17 | 是否新增了「靠状态推凭证」的地方 | 没有：付款/退票各有独立凭证列（§4 末段说明），符合坑 139 |
| 18 | 「开票日 ≤ 今天」是否过严 | 与 M79 `received_date ≤ 今天` 一致；补录历史票据仍可（填历史开票日），只是不能填未来 |

## 10. 交付记录（2026-12-25 完成）

- [x] `V76__bill_payable.sql`（真机 Flyway v75 → v76 已应用）
- [x] `BillPayableService` 三个动作（create / pay / dishonor）+ `BillPayableController` 6 端点
- [x] `ArapService` 的 `BILL_PAYABLE` 通道（含按 method 三档分流、两处拦截）
- [x] `BillPayableTest` 21 例（+ 相邻 10 类 128 例全绿）
- [x] 现金流 + 间接法 `AP_CODES` 加 `2201`
- [x] 前端 `BillPayable.vue` + 三处注册 + `Payable.vue`/`Receivable.vue` 字典
- [x] 真机 9 步验收（§6.5，见下表）
- [x] `e2e/m80-bill-payable.mjs`（36 OK / 0 FAIL）
- [x] `AGENTS.md` §7 M80 段 + 新坑 143/144
- [x] `docs/progress-log.md`、`e2e/README.md`

真机验收基线（2026-12-25，yichen-postgres 库）：

| 单据 | 供应商 | 票面 | 类型 | 结果 |
|------|--------|------|------|------|
| `BP20261225-001` | 分析测试供应商 | 12.80 | 银承 | 开票 PZ-027（借 2202 / 贷 2201）→ 付款 PZ-030（借 2201 / 贷 1002） |
| `BP20261225-002` | 分析测试供应商 | 60.00 | 商承 | 开票 PZ-028 → 退票 PZ-031（借 2201 / 贷 2202），新应付 `YF20261225-001` |
| `BP20261225-003` | 分析测试供应商 | 108.00 | 银承 | 开票 PZ-029，留在「已开票」作列表与状态筛选基线 |

核对结果：2201 总账 借 72.80 / 贷 180.80 / 期末 108 贷；资负表「应付票据」108 且 `balanced=true`；
现金流量表「购买商品、接受劳务支付的现金」含付款 12.80、`unmapped` 空、间接法 `diff=0`；
超额开票（999999 对 160）被 `10001` 拦住且不留票据；账龄里退票新应付按退票日入 0–30 桶。

### 10.1 实现与设计的 5 处偏差（以代码为准）

| # | 设计原稿 | 实际实现 | 原因 |
|---|----------|----------|------|
| 1 | 列表 10 列（含「开票日」） | 9 列，开票日放详情抽屉 | 9 列定宽合计已 1,142px，再加 110px 的「开票日」会横向滚动（坑 43/59）；开票日本就是低频信息 |
| 2 | 请求体只有 `supplierId` | 加冗余 `supplierName`（下拉带上来，列表/详情回落 `supplierMap`） | finance 不依赖 base 模块，列表要显示供应商名又不能跨模块查主数据（与 M79 同款） |
| 3 | 前端下拉函数按端点命名 | 取名 `listBillPayableSourceOptions` | 不能与 M79 的「背书抵付应付下拉」同名 `listBillPayableOptions`——同名 import 会互相覆盖（坑 144） |
| 4 | 摘要里带银行票号 | 摘要只带 BP 单号与源应付单号，银行票号挂台账（keyword 可搜） | 首版把「开立票据 BP，票号 X」塞进 `SettleRequest.remark`，而它会被 `doSettle` 二次拼成「… / 票据 BP / YF…」，凭证摘要出现两段重复（坑 143） |
| 5 | 「已收票据」字典只改 `Payable.vue` | `Receivable.vue` 同时补 `BILL_PAYABLE` | 两页共用同一份 METHOD 字典，只改一处会让另一页显示原始码（坑 61） |
