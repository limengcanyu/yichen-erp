# M64 委外加工费的预付款（预付单 + 冲抵）

> 状态：设计待确认（2026-12-24）。目标：把「钱先付了、单还没到」这个环节补上，让委外加工费的资金链
> （预付 → 收料生成应付 → 开票 → 冲抵/核销 → 结清）完整，同时**不给 M62/M63 刚讲清的四个数再添第五个**。

## 1. 问题

M62 把「已付」做成应付核销流水重放，M63 把「已开票」做实。但两者都建立在**已经有一张应付单**这个前提上，
而委外加工的现实是：

1. **先付钱后收料**：铸件/热处理这类委外，供应商普遍要求「先付 30%~50% 定金才排产」，此时一张应付单都没有，
   现有 `fin_settlement` 的 `target_id NOT NULL` + 「核销额 ≤ 应付未结额」两条硬约束**在物理上无法登记这笔钱**；
2. **不登记会怎样**：付了 5000 定金，账上 1123 预付账款没有余额、银行存款少了 5000 却找不出对手方；
   等收货生成 10000 应付后，用户只能「当作没付过」再付一遍，或者手工在应付上核销 5000 而凭证记成「借 2202 贷 1002」
   ——现金凭空多出一笔 5000 的流出，1123 永远平不了；
3. **对账断点**：结算页「已付」不含这笔钱，供应商对账单与系统差 5000，财务只能线下补 Excel。

## 2. 现状核实（写设计前先查过，避免照抄假设）

| 事实 | 结论 |
|------|------|
| `fin_settlement.target_id BIGINT NOT NULL` + `settle()` 里「核销额 ≤ 应付未结额」 | **现有核销无法表达预付**（没有应付可挂、也没有额度可占） |
| `fin_account` 已有 `1123 预付账款`（M53 科目体系，`category=ASSET`、`is_cash=false`） | 科目不用新增，只缺业务单据 |
| `ArapService.settleSubject(method)` 只认 `CASH / BANK / OTHER` | 加一个 `PREPAY → 1123` 分支即可让「借 2202 / 贷 1123」自然成立 |
| `settledMap(settleType, ids, asOf)` 只按 `settle_type + status<>'REVERSED' + settle_date<=asOf` 取数 | **预付冲抵只要走进 `fin_settlement`，M62/M63 的「已付 / 未付」自动正确**，一处报表都不用改 |
| `reverseSettlement` 按 `settleSubject(method)` 出反向分录 | `method=PREPAY` 时反向分录正好是「借 1123 / 贷 2202」，但**回退预付单余额需要知道是哪张预付单** |
| `fin_voucher` 的中文名在前端 `VoucherList.vue` 映射表里 | 要加 `PREPAYMENT / PREPAYMENT_REVERSAL` 两个码 |
| 迁移最大 `V65`、`sys_permission` 最大 id `174` | 新增 `V66`、权限动态取号（坑 48/56） |

## 3. 设计决策

### D1 预付单是独立单据，不是「负应付」

`fin_prepayment`（预付单）：一张单 = 一次付给某供应商的一笔钱，可被多次冲抵。

不用「负应付」表达预付：应付的 `status / settled_amount / due_date / 账龄 / 信用敞口` 全部按「正数欠款」建模，
负数会让 `AgingService` 的分档、`CreditLimit` 的敞口、`open-items` 的口径同时失效（坑 65 的同类：别让一个字段承载两种语义）。

### D2 冲抵复用 `fin_settlement`，`method='PREPAY'`

冲抵应付时写一条正常核销流水（`settle_type='PAY'`、`method='PREPAY'`、`amount`），并在 `fin_settlement` 加一列
`prepayment_id` 记住「这笔冲抵花的是哪张预付单」。

这样做换来三件事，全都不用新写：

1. **已付/未付**：`settledMap` 天然包含冲抵额 → M62 结算页「已付」自动含预付，**不会出现第 5 个数**；
2. **时点重放**：冲抵额有 `settle_date`，`asOf` 回看历史自动正确（坑 63 的解）；
3. **作废链路**：`reverseSettlement` 已有「红冲凭证 + 回退应付 + 置 REVERSED」，只需补「回退预付单余额」一句。

### D3 `settleSubject` 加 `PREPAY → 1123`，但不给手工核销页开放这个选项

分录方向：

| 动作 | 分录 |
|------|------|
| 登记预付 | 借 1123 预付账款 / 贷 1001 库存现金 \| 1002 银行存款（按 `method`） |
| 冲抵应付 | 借 2202 应付账款 / 贷 1123 预付账款（`settle()` 的原结构正好是这个方向） |
| 作废预付（未冲抵） | 借 1001/1002 / 贷 1123（反向凭证，日期取今天） |
| 作废冲抵 | 借 1123 / 贷 2202（`reverseSettlement` 已有结构） |

`PREPAY` 只能由 `PrepaymentService.apply` 内部传入：**手工核销页的结算方式下拉保持 CASH/BANK/OTHER 三项**
（用户不该手动填一个「预付」去核销应付，那会绕过预付单余额校验）。

### D4 `applied_amount` 是当前值，历史口径走流水

预付单存 `amount` 与 `applied_amount`，`未冲抵余额 = amount − applied_amount`。
它只在「还能冲多少 / 供应商预付余额」这类**当前**语境使用，**不用于任何时点报表**（坑 63 的边界：
余额字段可以存当前值，一旦要用它回答「11 月底还剩多少」就必须回到 `fin_settlement` 重放）。

### D5 作废分两层，与 M45「核销作废」同构

- **未冲抵**（`applied_amount = 0` 且 `status = OPEN`）→ 可作废：出反向凭证（借 1001/1002 贷 1123，日期取今天），
  状态置 `VOID`，**原凭证不 void**（原付款可能落在已关账月份，与 M45 同理由）；
- **已冲抵** → 不允许作废，报 `30002` 并点名「请先作废对应的 N 笔冲抵」——已花掉的钱不能凭空消失。

### D6 冲抵的三条硬校验

1. **同供应商**：`fin_payable.supplier_id = fin_prepayment.supplier_id`；
2. **不超预付余额**：`amount ≤ 预付未冲抵余额`；
3. **不超应付未结**：`amount ≤ 应付.amount − 应付.settled_amount`（复用 `settle()` 已有校验，不重复写）。

4. **错误文案按业务说**：`settle()` 的默认文案是「核销金额超过未结金额」，冲抵场景要预校验一次并报
「冲抵金额超过应付未结金额（剩余 X）」，否则用户在预付款页看到「核销」会以为是别的功能（坑 18 的同类：报错文案要按场景分开写）。
冲抵金额 ≤ 0 一律 `10001`。

**并发（坑 52）**：`apply` 里对预付单、`settle` 里对应付，都是「读实体 → 改字段 → `updateById`」，
必须检查返回行数（`requireUpdated`），0 行报「已被他人修改，请刷新重试」。`ArapService.settle` 里
应付的 `updateById` 目前**没有**检查（既有隐患），本期顺手补上——预付冲抵会让两条路径同时打同一张应付，风险变高。

### D7 关联委外单只做追溯，不做约束

`fin_prepayment` 预留 `biz_type / biz_id`（本期只写 `SUBCONTRACT` + 委外单 id），页面上可选填、可筛选，
**但不限制「只能冲这张委外单的应付」**：现实中一笔定金先进供应商账户，具体摊到哪张收货单由财务决定；
SAP 的 down payment（F-48）同样不锁定后续发票。**强绑定会让「定金付给了 A 单、实际货到了 B 单」变成无法入账的死局。**

### D8 页面：新增「预付款」页，结算页只改文案

- 新页面 `/finance/prepayments`：列表（供应商 / 预付日期 / 金额 / 已冲抵 / 未冲抵 / 状态 / 关联委外单）、
  登记弹窗、冲抵弹窗（列出该供应商未结应付，可填金额）、作废、按供应商汇总的「未冲抵余额」小计；
- **M62/M63 的结算页不加列**：冲抵额已经进「已付」，再加一个「已预付」就是同一笔钱数两次。
  只把「已付」卡副标题改成「核销流水重放（含预付冲抵）」，脚注补一句；
- 委外详情抽屉不动（单据详情回答「这单欠多少」，预付余额是供应商维度的事）。

### D9 单号与幂等

单号 `YFK` + `yyyyMMdd` + 4 位序号，**取 max 必须含已逻辑删除的行**（坑 17：删掉当天最后一张后
`max(doc_no)` 会回退，insert 直接撞 `uk_fin_prepayment_doc_no`），因此用自定义 `@Select`。

凭证 `biz_type='PREPAYMENT'`（登记）、`'PREPAYMENT_REVERSAL'`（作废），`biz_id = 预付单 id`，
`fin_voucher` 的 `uk_fin_voucher_biz` 保证不重复（作废用独立 bizType，不用 bizId 区分）。

### D10 不做审批

与核销一致：付款是财务执行动作，不设审批链（要审就审「付款申请单」，那是另一期的事，见 §7）。

## 4. 表结构与迁移（V66）

```sql
CREATE TABLE fin_prepayment (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT        NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),
    supplier_id    BIGINT        NOT NULL,
    prepay_date    DATE          NOT NULL,
    amount         DECIMAL(18,4) NOT NULL,
    applied_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    method         VARCHAR(32),
    biz_type       VARCHAR(40),
    biz_id         BIGINT,
    status         VARCHAR(16)   NOT NULL DEFAULT 'OPEN',
    remark         VARCHAR(500),
    version        INTEGER       NOT NULL DEFAULT 0,
    created_by     BIGINT,
    created_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT,
    updated_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN       NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uk_fin_prepayment_doc_no ON fin_prepayment (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_fin_prepayment_supplier ON fin_prepayment (tenant_id, supplier_id) WHERE deleted = FALSE;

ALTER TABLE fin_settlement ADD COLUMN prepayment_id BIGINT;
```

状态机：`OPEN`（未冲抵）→ `PARTIAL`（部分冲抵）→ `CLOSED`（冲完）；`VOID` 为终态（只有 `OPEN` 能进）。

权限（4 个，动态取号，坑 48/56）：`fin:prepayment:view / create / apply / void`，授权给 ADMIN。

## 5. 实现清单

**后端（finance 模块）**

| 文件 | 内容 |
|------|------|
| `entity/FinPrepayment.java` | 预付单实体，`unappliedAmount()` 派生 |
| `mapper/FinPrepaymentMapper.java` | `selectMaxDocNoIncludeDeleted`（坑 17）、`sumUnappliedBySupplier` |
| `dto/PrepaymentSaveRequest.java` | `supplierId / prepayDate / amount / method / bizType / bizId / remark` |
| `dto/PrepaymentApplyRequest.java` | `payableId / amount / settleDate / remark` |
| `dto/PrepaymentView.java` | 详情：单据字段 + 已冲抵明细（`fin_settlement where prepayment_id`） |
| `dto/PrepaymentBalanceRow.java` | 按供应商汇总：金额 / 已冲抵 / 未冲抵 / 笔数 |
| `service/PrepaymentService.java` | `create / page / detail / apply / void / balance`，冲抵调 `ArapService.settle` |
| `controller/PrepaymentController.java` | `/api/v1/finance/prepayments/**` |
| `service/ArapService.java` | `settleSubject` 加 `PREPAY`；`settle` 重载带 `prepaymentId`；`reverseSettlement` 在 `method=PREPAY` 时回退预付单 `applied_amount` 与状态；应付 `updateById` 补 `requireUpdated` |
| `entity/FinSettlement.java` | 加 `prepaymentId` 字段（新列映射） |

**迁移**：`V66__prepayment.sql`（建表 + `fin_settlement.prepayment_id` + 4 条权限动态取号 + ADMIN 授权）

**前端**

| 文件 | 内容 |
|------|------|
| `api/prepayment.ts` | 类型与四个接口 |
| `views/finance/Prepayment.vue` | 列表 + 登记 + 冲抵弹窗 + 作废 + 供应商余额小计 |
| `router/index.ts`、`views/layout/Index.vue` | 路由 + **手写侧栏菜单**（坑 49：三处都要改） |
| `views/finance/VoucherList.vue` | 加 `PREPAYMENT` / `PREPAYMENT_REVERSAL` 中文名与筛选项 |
| `views/report/SubcontractLedger.vue` | 「已付」卡副标题 + 脚注各一句（不加列） |

## 6. 测试用例（`PrepaymentTest`，15 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `createPostsVoucher` | 借 1123 / 贷 1002，余额=金额，状态 OPEN |
| 2 | `cashPrepayUsesCashSubject` | `method=CASH` → 贷 1001 |
| 3 | `invalidAmountRejected` | ≤0 → 10001 |
| 4 | `unknownSupplierRejected` | 供应商不存在 → 10004/10001 |
| 5 | `applyIncreasesPayableSettled` | 应付 `settled_amount` 增加、状态 PARTIAL |
| 6 | `applyPostsVoucher` | 借 2202 / 贷 1123 |
| 7 | `applyOverBalanceRejected` | 超预付余额 → 10001 |
| 8 | `applyOverPayableRejected` | 超应付未结 → 10001 |
| 9 | `applyCrossSupplierRejected` | 别的供应商的应付 → 10001 |
| 10 | `applyTwiceUntilClosed` | 两次冲完 → 预付 CLOSED、应付 SETTLED |
| 11 | `voidOpenReversesVoucher` | 借 1002 / 贷 1123、状态 VOID |
| 12 | `voidAppliedRejected` | 已冲抵 → 30002 且提示「先作废冲抵」 |
| 13 | `reverseApplyRestoresBalance` | 作废冲抵 → 预付 `applied_amount` 回退、应付 `settled_amount` 回退、红冲凭证 借 1123 / 贷 2202 |
| 14 | `settlementPageIncludesPrepay` | M62 结算页「已付」含冲抵额、未付相应减少（M62/M63 口径不被破坏） |
| 15 | `balanceGroupsBySupplier` | 余额表按供应商汇总，未冲抵 = 金额 − 已冲抵 |

**必跑回归**：`SettlementReversalTest`(10)、`SettlementVoucherTest`(10)、`ArapAgingTest`(13)、
`SubcontractSettlementTest`(15)、`SubcontractInvoiceTest`(14)、`PaymentTermTest`(9)。

**e2e**：`m64-check.mjs`（预付款页登记 → 冲抵 → 结算页已付变化 → 作废冲抵回退），并复跑 `m63-check.mjs`。

## 7. 不做（明确排除，避免下期重复讨论）

1. **付款申请单与审批链**（预付先审后付）：本期预付直接登记，审批走线下。
2. **预付款利息 / 冲抵差异（汇率、折扣）**：不含税、无外币，冲抵按原币原额。
3. **按合同比例自动生成预付**（如「签约后自动生成 30% 预付」）。
4. **外币预付与汇率折算**。
5. **预付退款（钱退回银行）**：本期用「作废未冲抵预付」表达，不做部分退款。
6. **预付款转给其他供应商 / 供应商间调账**。
7. **预付与采购订单 / 委外单强绑定**（D7 已说明只做追溯）。
8. **银行对账、付款批次、网银导出**。

## 8. 自审（Q1–Q8）

- **Q1 为什么不直接把预付登记成一张「金额为负的应付」？** 应付的账龄、额度、到期日、`open-items` 全按正数欠款建模；负数会让四张报表同时出现「负欠款」，而 `AgingService` 的分档逻辑（坑 63）根本不知道负数该进哪一桶。
- **Q2 为什么不把预付挂在委外单上（`pur_subcontract.prepay_amount`）？** 一笔定金可能覆盖多张收货单，一张单也可能分三次付；挂单据就要再建一张「预付-单据」关系表，且采购、销售都要各写一遍。预付是资金行为，独立成单是 SAP/Odoo 的共同选择。
- **Q3 复用 `fin_settlement` 会不会让「付款流水」变脏（混进非现金流水）？** 会混，但换来的是「已付口径、时点重放、作废链路」三处免费；用 `method='PREPAY'` 可随时筛出/排除。若新建表，这三处都要加分支（坑 62：两套口径必然给出两个数字）。
- **Q4 `applied_amount` 是当前值，会不会又是坑 63 那个错？** 不会——它只回答「现在还能冲多少」。任何时点问题都回到 `fin_settlement`（有 `settle_date`），余额表页脚明确写「余额为当前值」。若将来要做「11 月底预付余额」，必须走流水重放。
- **Q5 冲抵后应付变成 SETTLED，但发票还没开，会不会逻辑矛盾？** 不矛盾：付款与开票是两条独立轴（M63 的四数互不包含就是这个意思）。供应商先收钱后开票在委外里很常见；`fin_payable.invoiced_amount` 不受冲抵影响。
- **Q6 作废冲抵时，那笔钱回到哪？** 回到预付单的未冲抵余额（`applied_amount` 减回去），**不退回银行**——要退银行是「作废预付单」，两步分开，符合「先撤应用、再撤付款」的实际顺序。
- **Q7 预付余额会不会变成 2202 的负数？** 不会：冲抵额 ≤ 应付未结额（D6），2202 的贷方余额始终 ≥ 0；预付侧则被 `applied_amount ≤ amount` 约束。
- **Q8 会不会把 M62/M63 的四个数搞成五个？** 不会：冲抵进的是「已付」，页面四个数不变，只改副标题与脚注（D8）。**这是本期最重要的设计约束**——M63 刚把四数讲清楚，不能再加数。

## 9. 影响面

| 既有能力 | 影响 | 处理 |
|----------|------|------|
| 应付核销 / 作废（M37/M45） | `settle` 多一个内部参数、`reverseSettlement` 多一个 `PREPAY` 分支 | `SettlementVoucherTest` 10 + `SettlementReversalTest` 10 必跑 |
| 结算页四数（M62/M63） | 冲抵额自动进「已付」 | `SubcontractSettlementTest` 15 + `SubcontractInvoiceTest` 14 必跑；结算页只改文案 |
| 账龄（M50） | 冲抵降低应付未结，账龄随之变小（正确） | `ArapAgingTest` 13 必跑 |
| 凭证页 | 新增两个 `bizType` | 前端映射表补两项 |
| 1123 预付账款余额 | 第一次有人写它 | 资负表「预付账款」行此前恒 0，此后有值（正常） |
| `ArapService.settle` 的并发 | 应付 `updateById` 补 `requireUpdated`（既有隐患顺手修） | 若 0 行则整笔回滚，报「已被他人修改」 |
| 侧栏菜单 | 新增一项 | 路由 + 手写菜单两处（坑 49） |

## 10. 交付记录（2026-12-24，M64 已交付）

### 10.1 与设计的偏差（3 处，均为开发中修正）

| # | 设计原样 | 实际落地 | 原因 |
|---|----------|----------|------|
| 1 | 明细/凭证要显示「关联委外单号」时，由 finance 反查 `pur_subcontract` | `fin_prepayment` 增加冗余列 `biz_no`，登记时由调用方传入 | 业务模块之间不互相依赖（AGENTS.md §3 依赖方向）：finance 不能 import purchase 的 Mapper。与 `fin_receivable.biz_no` 同一范式 |
| 2 | 权限种子父节点写 `biz:finance` | 改成 `fin:manage`（id 30） | 真机查 `sys_permission` 才发现财务菜单父节点 code 是 `fin:manage`，写 `biz:finance` 会让侧栏菜单挂不上（坑 48 的同源错误：种子里的父节点 code 必须查库确认） |
| 3 | 未说明 `isActive()` 的序列化 | `isActive()` 加 `@JsonIgnore` | Lombok/Jackson 会把 `isXxx()` 当属性输出，响应里多一个 `"active": true` 噪音字段（新增坑 105） |

### 10.2 交付物清单

- 迁移：`V66__prepayment.sql`（`fin_prepayment` 建表 + `uk_fin_prepayment_doc_no` + `idx_fin_prepayment_supplier` + `fin_settlement.prepayment_id` + 4 条权限 175~178）
- 后端（`yichen-erp-finance`）：`FinPrepayment` / `FinPrepaymentMapper`（含 `selectMaxDocNoIncludeDeleted`、`sumBySupplier`）/ 5 个 DTO / `PrepaymentService` / `PrepaymentController`
- 改动（`yichen-erp-finance`）：`FinSettlement`（+`prepaymentId`）、`ArapService`（`SUBJECT_PREPAY`、`settle` 拆分、`consumePrepayment` / `restorePrepayment`、`reverseSettlement` 回调、应付分支补 `requireUpdated`）
- 前端：`api/prepayment.ts`、`views/finance/Prepayment.vue`、路由 + 手写侧栏菜单（坑 49 三处）、`VoucherList.vue` 补全 22 类 `BIZ_LABELS`（坑 61 同类：缺 `SUBCONTRACT_`/`ASSET_`/`OVERHEAD_`/`PERIOD_CLOSING` 等一直显示裸码）、`SubcontractLedger.vue` 改「已付」副标题与脚注
- 测试：`PrepaymentTest` 15 例
- 回归脚本：`yichen-drama/e2e/m64-check.mjs`（25 项）

### 10.3 测试与回归

| 套件 | 例数 | 结果 |
|------|------|------|
| `PrepaymentTest` | 15 | 全绿（35.49s） |
| `SettlementReversalTest` / `SettlementVoucherTest` / `ArapAgingTest` | 10 / 10 / 13 | 全绿 |
| `SubcontractSettlementTest` / `SubcontractInvoiceTest` / `PaymentTermTest` | 15 / 14 / 9 | 全绿 |
| 合计回归 | **71** | BUILD SUCCESS |
| 浏览器 `m64-check.mjs` | 25 | 0 失败 |
| 浏览器 `m63-check.mjs`（文案改动后复跑） | 19 | 0 失败 |

开发期踩到的两个真坑（已并入 AGENTS.md）：① `@Select` 纯文本 TextBlock 里写 `&lt;&gt;` 会被原样送进 JDBC（不是 XML 不需要转义，只有包在 `<script>` 里才要）；② `jxf-boot` 的整仓 `verify` 并发跑时其清理脚本会删掉本仓的 testcontainers 容器（坑 50 原样复现，判据是「代码没改、整类 error、`08006 I/O error`」）。

### 10.4 真机验收（2026-12-24，PostgreSQL 18 容器）

供应商「分析测试供应商」（`2132283858350010369`），预付 88 元、冲抵 30 元、随后全部作废：

| 步骤 | 单据 | 分录 | 结果 |
|------|------|------|------|
| 登记预付 88 | `YFK202612240001` | `PZ20261224-088` 借 1123 88 / 贷 1002 88 | 状态 `OPEN`，applied 0 |
| 冲抵应付 30 | 冲抵行 `YF20261224-001` | `PZ20261224-089` 借 2202 30 / 贷 1123 30 | 预付 `PARTIAL` applied 30；应付 `50 → 50 SETTLED` |
| 已冲抵时作废预付 | — | 无 | 被拦：`30002 该预付单已有 1 笔冲抵，请先作废对应的冲抵记录` |
| 作废冲抵 | `PZ20261224-090` | 借 1123 30 / 贷 2202 30 | 预付回 `OPEN` applied 0；应付回 `PARTIAL 20` |
| 作废预付 | `PZ20261224-091` | 借 1002 88 / 贷 1123 88 | 状态 `VOID`；**1123 余额归 0** |

口径交叉验证：结算页（`/reports/subcontract/settlement`）冲抵时 `已付 50 / 未付 0`、`check.healthy=true`，说明冲抵额自动进「已付」而页面零改动；`/finance/prepayments/balance` 返回 88 / 30 / 58 并按供应商分组，供应商名批量回填正常。
