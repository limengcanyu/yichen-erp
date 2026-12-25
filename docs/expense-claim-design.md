# M77 期间费用报销单（费用申请 → 审批 → 记账 → 付款）

> 前置：M30 审批引擎（Flowable 执行 + 自建规则层）、M32 会计期间、M33 结转损益、M42 存货记账范式、
> M51 利润表（6 开头科目即损益）、M56 记账口径三分。
>
> 本文补的是**流程空白**而不是口径空白：财务侧现在只有「直接录凭证」，公司里最日常的
> 「员工报销差旅/办公/招待费」没有单据承载——没有提交、没有审批、没有付款闭环，
> 也无法回答「这个月管理费用里有多少是报销来的」。科目（6601/6602/6603）与现金流归类早就配好了，
> 缺的是这张单。

## 1. 现状与三个后果

真机 `yichen_erp`（2026-12-25）核实：

| 事实 | 证据 |
|------|------|
| `fin` 模块无任何费用单据 | `finance/entity/` 仅 `FinAccount/Asset/Depreciation/Impairment/Invoice/Payable/Period/Prepayment/Receivable/Settlement/Voucher/Line` |
| 6601/6602/6603 已种且已配 `cash_flow_category=OPERATING` + `cash_flow_item='支付其他与经营活动有关的现金'` | `V60__chart_of_accounts.sql:129`、真机查询 |
| 2241 其他应付款已种，`cash_flow_category=OPERATING` 但 `cash_flow_item` 为空 | 真机查询 |
| 审批引擎已接 14 类单据，全是采购/销售/库存 | `ApprovalBizType.ALL` |

三个后果：

1. **费用只能靠手工凭证**，凭证摘要里写「报销-张三-差旅」，事后无法按报销人/部门/类别统计，
   也没人能在系统里证明「这笔报销谁批的」。
2. **挂账与付款两件事混在一张凭证里**：要么直接「借 6602 贷 1002」（钱已经付了），
   要么「借 6602 贷 2241」再手工另做一张付款凭证——后者一旦忘做，2241 就长期挂账无人清理。
3. **期间费用没有单据级来源**：利润表的管理费用只能对着凭证行猜构成。

## 2. 对标

| 系统 | 做法 | 对本设计的含义 |
|------|------|----------------|
| 用友 U8/T+ | 「费用报销单」属财务会计-费用管理：填报销人/部门/费用项目/金额 → 审批 → 生成凭证（借费用科目 贷 现金/银行/其他应付款），支持「先挂账后付款」 | 单据形态与两段记账（挂账 + 付款）照此 |
| 金蝶 K3/云星空 | 「费用报销单」+「其他付款单」两张单，报销单审核生成挂账凭证，付款单核销挂账 | 我们不拆两张单，付款动作作为报销单的一个状态跃迁（范围控制） |
| Odoo | `hr.expense` → `hr.expense.sheet` 汇总 → `account.move`；员工为 `hr.employee` 主数据 | 员工主数据本期不做（见 D9），但保留 `claimant_id` |
| SAP FI | 无「报销单」业务对象，实务走 MM 服务采购或 FI 手工凭证；员工挂账用 `K` 类供应商或 2241 类过渡科目 | 「挂账用过渡科目」这一条与我们一致 |
| SAP CO | 报销可带成本中心/内部订单，形成费用归属 | 成本中心属 M59 明确不做的范围，本期不带 |

结论：**单据形态学用友，两段记账（挂账→付款）学用友/金蝶，员工主数据暂不引入（学「只存姓名」的轻量做法），
不在本期引入成本中心**。

## 3. 决策

### D1 两张表，前缀 `fin_`，都继承 `BaseEntity`

`fin_expense_claim`（单头）+ `fin_expense_claim_item`（费用明细）。
子表**必须冗余 `doc_no` / `status` / `remark`**——`BaseEntity` 有这三列，缺列会让默认查询直接 500（坑 15）。

### D2 费用科目只能是「66 开头的期间费用」

校验条件三条同时成立：科目存在、`status='ENABLED'`、`category='EXPENSE'` **且 `code` 以 `66` 开头**。

**为什么必须加编码前缀**：`category='EXPENSE'` 里同时含 `5001 生产成本` / `5002 生产成本差异`（坑 66 的直接复现）。
只按 category 放开，用户能把报销记进「生产成本」，让在制品凭空变大、利润凭空变小。

**为什么前缀收到 `66` 而不是 `6`**（真机验收时改的）：真机科目表里 `6401 主营业务成本`、`6402 其他业务成本`、
`6403 税金及附加` 同样满足「6 开头 + EXPENSE」，报销选项卡里一打开就把它们列了出来——主营业务成本是
存货结转的对方科目、税金及附加是税负口径，两者都不是「期间费用」，允许手工报销进去会让毛利与税负同时失真。
`66` 前缀正好是会计上「期间费用」的科目段（销售/管理/研发/财务费用），语义精确。

### D3 贷方三选一，封闭枚举

| `pay_method` | 贷方科目 | 记账时点 | 单据终态 |
|--------------|----------|----------|----------|
| `UNPAID` | `2241 其他应付款` | 审核通过（挂账） | `APPROVED`，待付款 |
| `CASH` | `1001 库存现金` | 审核通过 | 直接 `PAID` |
| `BANK` | `1002 银行存款` | 审核通过 | 直接 `PAID` |

`pay_method ∈ {CASH, BANK}` 时 `cash_subject_code` 必填且必须等于对应科目（`CASH→1001`、`BANK→1002`）；
给了不匹配的科目（如 `BANK` 配 `1001`）直接 `10001`。
**不做「信用卡 / 第三方支付 / 承兑汇票」**：多一种支付方式就要多一条现金流归类与对账口径，本期封闭。

### D4 审核通过即记账，凭证日期取业务日期

- `voucher_date = claim_date`，**不是审核日**。报销 11 月的费用在 12 月批，凭证必须落 11 月，
  否则 11 月利润表少一笔、12 月多一笔（与 M39 折旧「凭证日期不能用 now」、M73 跌价「取 `as_of_date`」同一条规矩）。
- `biz_type = 'EXPENSE_CLAIM'`、`biz_id = 单 id`、`biz_no = doc_no`。
- 分录：明细每行一条借方（`summary` 取行的摘要），贷方一条合计。
- 期间已关账由 `FinanceService.post` → `FinPeriodService.requireOpen` 挡住（30004），**它不在 `PERIOD_CLOSED_EXEMPT` 里**，不需要自己判。
- **`fin_period` 无行 = 未关账**（M32 定的口径），所以报销可以落在任何历史月份；要挡的只有「未来日期」。
  `claim_date > 今天` 在保存与提交时都拒（`10001`），否则会造出未来日期的凭证。

### D5 付款是第二次记账，`biz_type` 不同

`UNPAID` 单在 `APPROVED` 后可「付款」：`借 2241 / 贷 1001|1002`，`biz_type='EXPENSE_PAYMENT'`、
`biz_id=单 id`。因为 `uk_fin_voucher_biz (tenant_id, biz_type, biz_id)` 带 `biz_type`，
同一张单的两笔凭证互不冲突（坑 78 的同源观察）。
付款日 `paid_date` 允许与 `claim_date` 不同，必须 `claim_date <= paid_date <= 今天`。

### D6 状态机

```
DRAFT ──提交──> SUBMITTED ──审批通过──> APPROVED ──付款──> PAID
                     │                      └──(CASH/BANK 直接)──> PAID
                     └──驳回──> REJECTED ──再提交──> SUBMITTED
```

- 只有 `DRAFT` / `REJECTED` 可改可删；
- `APPROVED` 且 `pay_method=UNPAID` 才能付款；`PAID` 不可再付款（30002）；
- **审核通过后不可撤销**（见 D13）。

### D7 金额由服务端重算，明细逐行校验

`total_amount = Σ item.amount`（4 位 HALF_UP），前端传的合计只作展示，服务端不采信。
每行 `amount > 0`（`0` 金额行没意义，且会被 `FinanceService.post` 的「每条分录必须有正数金额」拒掉，坑 35）。
同一科目允许出现多行（不同事由分开写），不做去重。

### D8 审批接入是「四处同批」（坑 55）

1. `ApprovalBizType` 加常量 `EXPENSE_CLAIM` **并加进 `ALL`**（否则规则页选不到该类型）；
2. `ApprovalSupport` 加 `AUDIT_PERMISSION`（`fin:expense:audit`）与 `BIZ_TYPE_NAME`（「费用报销单」）；
3. `ExpenseApprovalCallback#bizTypes()` 声明；
4. 同一个回调的 `onApproved` / `onRejected` 分支。

`finance` 模块新增对 `yichen-erp-workflow` 的 Maven 依赖（workflow 只依赖 common+framework，不成环）。

### D9 不建员工主数据

`claimant_id BIGINT NULL`（可存 `sys_user.id`，仅为将来关联）+ `claimant_name VARCHAR(64) NOT NULL`（必填文本）+
`dept_name VARCHAR(64) NULL`（文本）。
**理由**：员工主数据会牵动组织、权限、薪资、社保一整套，属另一条业务线；报销只需要「报销人是谁、哪个部门」，
存文本足够统计。将来真做员工表时用 `claimant_id` 回填。

### D10 不做税额拆分

金额全部进费用科目，不拆「价税合计 / 进项税」。
**理由**：中小企业报销以普票与无票为主；拆税额意味着要接发票、要处理「有票无票混合」，
会把报销单变成发票模块。真要抵扣进项税走既有的采购发票校验。
文档与前端都要写明这一点，避免财务误以为能抵税。

### D11 单号 `EX + yyyyMMdd + -NNN`，查最大号含已删除

走自定义 `@Select selectMaxDocNoIncludeDeleted`（坑 17：逻辑删除会让当天最大号回退，下一张撞唯一索引）。

### D12 三个权限码，动态取号（坑 48/56）

| 权限码 | 用途 |
|--------|------|
| `fin:expense` | 查看列表/详情、新建、改、删、提交（菜单用这个） |
| `fin:expense:audit` | 审批动作（同时要求「属于当前步骤角色」） |
| `fin:expense:pay` | 付款动作 |

种子用 `(SELECT COALESCE(MAX(id),0)) + ROW_NUMBER() OVER (...)` 一次算号，一条一条 `INSERT ... VALUES`，
**不写死 id**；ADMIN 角色授权用 `NOT EXISTS (role_id, permission_id)` 幂等。

### D13 审核通过后不提供撤销（本期明确取舍）

`APPROVED` / `PAID` 的报销单不能作废、不能改。凭证若做错，只能走财务侧既有的凭证作废，
**但这会让单据仍显示 APPROVED 而账上没凭证**——这是本期已知缺陷，写进页面提示与文档 §8，
下一里程碑做「报销单作废 + 红字联动」时补。

不做的理由：作废要同时处理「凭证已跨期」「2241 已付款」「期间已关账」三种情况，
与 M45 核销作废同级别的复杂度，本期先把主链路跑通。

### D14 2241 补现金流归类（同批迁移）

`UPDATE fin_account SET cash_flow_category='OPERATING', cash_flow_item='支付其他与经营活动有关的现金'
WHERE code='2241' AND cash_flow_item IS NULL`。

**为什么必须在同一批**：`UNPAID` 单付款时是「借 2241 / 贷 1002」，`CashFlowService.classify` 读的是
**非现金行**的 `cash_flow_item`；不补这一列，每笔报销付款都会落进直接法的「未映射金额」，
用户看到的是「现金流量表有 300 没归类」，而它是我们新造的（坑 40/47 的同型教训：
新增一类现金业务必须同步现金流口径）。
副作用：2241 若另作押金/代垫且方向相反，也会归到这一行——接受这个近似，写进 §8。

## 4. 表结构（V73）

```sql
CREATE TABLE fin_expense_claim (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32)  NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    claim_date        DATE         NOT NULL,
    claimant_id       BIGINT,
    claimant_name     VARCHAR(64)  NOT NULL,
    dept_name         VARCHAR(64),
    expense_type      VARCHAR(32)  NOT NULL,
    pay_method        VARCHAR(16)  NOT NULL,
    cash_subject_code VARCHAR(16),
    total_amount      DECIMAL(18,4) NOT NULL,
    voucher_id        BIGINT,
    voucher_no        VARCHAR(32),
    pay_voucher_id    BIGINT,
    pay_voucher_no    VARCHAR(32),
    paid_date         DATE,
    version           INT          DEFAULT 0,
    created_by        BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN      DEFAULT FALSE,
    remark            VARCHAR(500)
);
CREATE UNIQUE INDEX uk_fin_expense_claim_doc ON fin_expense_claim (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_fin_expense_claim_date   ON fin_expense_claim (tenant_id, claim_date);
CREATE INDEX idx_fin_expense_claim_status ON fin_expense_claim (tenant_id, status);

CREATE TABLE fin_expense_claim_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT        NOT NULL DEFAULT 0,
    claim_id     BIGINT        NOT NULL,
    line_no      INT           NOT NULL,
    doc_no       VARCHAR(32)   NOT NULL,
    status       VARCHAR(16),
    subject_code VARCHAR(16)   NOT NULL,
    subject_name VARCHAR(64),
    amount       DECIMAL(18,4) NOT NULL,
    summary      VARCHAR(500),
    remark       VARCHAR(500),
    version      INT           DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN       DEFAULT FALSE
);
CREATE UNIQUE INDEX uk_fin_expense_claim_item ON fin_expense_claim_item (tenant_id, claim_id, line_no) WHERE deleted = FALSE;
```

`expense_type` 用封闭枚举 `TRAVEL / OFFICE / ENTERTAIN / FREIGHT / OTHER`（报表分组用，**不建主数据表**）；
前端选类别时自动带出默认科目（`TRAVEL/OFFICE/ENTERTAIN→6602`、`FREIGHT→6601`），用户可改。
DDL 风格对齐 V11（`tenant_id DEFAULT 0`、时间列 `DEFAULT CURRENT_TIMESTAMP`、`remark VARCHAR(500)`）。

> 注：V73 里 `subject_code` 的 `COMMENT` 写的是「只能 6 开头」，实际校验已按 D2 收到 `66`（见 D2 的第二段理由）。
> 迁移已在真机执行过、不回头改 checksum，以代码与本文为准。

## 5. 接口

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/finance/expense-claims` | `fin:expense` | 分页（status / expenseType / 关键字 / 日期区间 / onlySubmitted） |
| GET | `/api/v1/finance/expense-claims/{id}` | `fin:expense` | 详情（头 + 明细 + 凭证号） |
| GET | `/api/v1/finance/expense-claims/options` | `fin:expense` | 费用科目下拉（6 开头 + 启用）+ 类别字典 + 现金科目 |
| POST | `/api/v1/finance/expense-claims` | `fin:expense` | 新建（DRAFT） |
| PUT | `/api/v1/finance/expense-claims/{id}` | `fin:expense` | 改（仅 DRAFT/REJECTED） |
| DELETE | `/api/v1/finance/expense-claims/{id}` | `fin:expense` | 删（仅 DRAFT/REJECTED） |
| POST | `/api/v1/finance/expense-claims/{id}/submit` | `fin:expense` | 提交审批 |
| POST | `/api/v1/finance/expense-claims/{id}/approve` | `fin:expense:audit` | 通过（有流程走流程，无流程直接落地） |
| POST | `/api/v1/finance/expense-claims/{id}/reject` | `fin:expense:audit` | 驳回（带意见） |
| POST | `/api/v1/finance/expense-claims/{id}/pay` | `fin:expense:pay` | 付款（body：paidDate + cashSubjectCode） |

## 6. 前端

`yichen-erp-ui/src/views/finance/Expense.vue`（财务管理 → 费用报销）：

1. 工具栏：状态、类别、日期区间、关键字、只看待审批（`status=SUBMITTED`，不依赖待办箱）、新建；
2. 列表 10 列：单号 / 报销日期 / 报销人 / 部门 / 类别 / 支付方式 / 金额 / 状态 / 凭证号 / 操作；
3. 新建/编辑抽屉：头（报销人、部门、日期、类别、支付方式、现金科目）+ 明细表（科目、金额、摘要，可增删行）+ 合计（服务端重算，前端只展示）；
4. 操作列按状态给按钮：提交 / 审核（抽屉里）/ 驳回 / 付款 / 删除 / 查看；
5. 页面提示写明 D10（不拆税额）与 D13（审核后不可撤销）。

侧栏「财务管理」下加一项（坑 49 的第三处：手写 `menus` 数组），路由 `finance/expense`，权限 `fin:expense`。

## 7. 测试（16 例，`ExpenseClaimTest`）

| # | 用例 | 断言要点 |
|---|------|----------|
| T1 | 建单 | 单号 `EX20261xxx-001`、状态 DRAFT、`totalAmount = Σ行` |
| T2 | 空明细 | `10001`，不落库 |
| T3 | 金额 0 / 负数 | `10001`（坑 35：0 金额分录会被凭证拒绝，要在入口挡） |
| T4 | 科目 `5001 生产成本` | `10001`，且提示里点明「只能是 6 开头费用科目」（D2 / 坑 66） |
| T5 | 科目 `1405 库存商品` / 停用科目 | `10001` |
| T6 | `BANK` 配 `1001` | `10001`（D3） |
| T7 | 提交 | 状态 SUBMITTED；无规则时 `start` 返回 `false` 且单据停在 SUBMITTED 等人工审（与请购单同语义） |
| T8 | 审核通过 `UNPAID` | 凭证 `借 6602/6601 … 贷 2241`、`voucher_date = claim_date`、状态 APPROVED、`voucherNo` 回填 |
| T9 | 审核通过 `BANK` | 凭证 `借 6602 贷 1002`、状态直接 PAID、`paidDate = claim_date`、无 `payVoucherNo` |
| T10 | 付款 | `借 2241 贷 1002`、状态 PAID、`payVoucherNo` 回填、`biz_type=EXPENSE_PAYMENT` |
| T11 | 重复付款 | `30002`，且不产生第二张凭证 |
| T12 | 驳回 → 再提交 | REJECTED → SUBMITTED；驳回意见落到 `remark` |
| T13 | 删除守卫 | SUBMITTED/APPROVED/PAID 删 → `30002`；DRAFT/REJECTED 可删 |
| T14 | 跨期：`claim_date` 所在期间已关账 | 首次审核时 `30004`，单据仍 SUBMITTED、无凭证（回调事务整体回滚，Q4） |
| T15 | 现金流归类（D14） | BANK 报销 300 后直接法「支付其他与经营活动有关的现金」含 300；UNPAID 付款后同理且 `unmappedAmount` 不增加 |
| T16 | 多科目多行 | 借 6601 100 + 6602 200 / 贷 1002 300，凭证 3 行、借贷平衡 |

## 8. 自审 Q&A

**Q1 为什么不复用「发票」或「付款单」？**
发票是税务凭证（有税率、有进项抵扣、有查验），报销是内部审批流；两者生命周期与字段都不同。
付款在核销体系里是「结算单（`fin_settlement`）」，它挂的是应收/应付**业务往来**，
而报销的付款对象是「自己的员工」——没有客户/供应商主数据可挂。硬套会让核销表出现假往来单位。

**Q2 挂 2241 会不会让往来账/账龄表出问题？**
不会：账龄表与信用敞口只读 `fin_receivable` / `fin_payable`，而报销挂的是 2241 科目余额，
不进这两张表。代价是「报销没付款」这件事只能靠报销单的 `APPROVED` 列表看，账面 2241 余额对不上明细——本期接受。

**Q3 为什么不做「预支/借款冲销」？**
预支要引入「员工借款余额」这个账（`1221 其他应收款` 明细到人）与核销逻辑，
属另一条业务线（与 M54 期初往来同级别）。本期报销只处理「事后报销」。

**Q4 审核通过即记账，会不会「审批通过但凭证失败」导致半截？**
`ExpenseApprovalCallback.onApproved` 与记账在同一事务里（`ApprovalEngine` 要求回调抛异常让流程回滚），
凭证失败 → 单据状态回滚到 SUBMITTED。这一点由 T14（关账抛 30004 后单据不前进）锁死。

**Q5 为什么不用 `FinanceService.subjectBalance` 之类的余额校验？**
不需要：报销不改变任何余额约束。唯一要校验的是科目存在与类别（D2）。

**Q6 单号为什么不用 `nextDocNo`？**
项目里单号是各单据自己生成（`PR`/`PO`/`SD`…），且必须查「含已删除」的最大号（坑 17）。
新增一个通用 `nextDocNo` 会造成两套实现，本期按既有惯例写 `selectMaxDocNoIncludeDeleted`。

**Q7 `expense_type` 要不要做主数据表？**
不要。5 个封闭枚举够用，建表就要配界面、配权限、配迁移，属过度设计。
报表按枚举分组即可；将来真要自定义费用项目，再把枚举升级成表。

**Q8 与利润表 / 结转损益的关系？**
报销记的是 6 开头科目，利润表（`ProfitStatementService`）自动含进去（它按 code 6 开头判损益，坑 66）。
结转损益按 `category IN ('INCOME','EXPENSE')` 且排除 5 开头——6 开头会被正常结转，无需改动。

**Q9 与间接法现金流量表的关系？**
间接法只调「非付现项目」与「营运资本」，报销的费用已经在净利润里、付款走 1001/1002 不进调节表，
所以**不需要改** `CashFlowIndirectService`。2241 已在它的应付类清单里，`UNPAID` 的挂账变动会被
「经营性应付项目增加」自动吸收——这正是我们要的行为。

**Q10 为什么不给 `PeriodCloseCheck` 加检查项（如「有未付款报销单」）？**
未付款报销是正常业务状态（月结报销、月底统一打款），不是异常；加成 WARN 会让检查项长期黄着，
与 M58 设计里「检查项只报真问题」冲突。要看去报销单列表筛选 `APPROVED`。

## 9. 明确不做

1. 税额拆分、进项税抵扣、增值税专票；
2. 员工主数据表、部门表、成本中心/项目辅助核算；
3. 预支/借款与冲销、多人分摊一张单、按比例分摊；
4. 审核通过后的作废/红冲联动（D13，下一里程碑）；
5. 发票影像/附件上传（`remark` 里写文字）；
6. 支付批次、银企直连、批量打款文件；
7. 报销标准限额校验（差旅标准表）、超标预警；
8. 多币种、汇率；
9. 报销单与采购发票/应付的自动对冲；
10. Excel 导入导出、图表、定时推送、MES 侧任何改动。

## 10. 交付记录

（开发完成后填：迁移 V73、后端文件清单、前端文件、测试结果、真机数字、回归脚本）
