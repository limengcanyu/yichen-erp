# M37 收付款记账（核销生成凭证）设计

> 目标：`ArapService.settle()` 核销时同步生成会计凭证，让「应收/应付减少」与「现金增加/减少」真正落到账上。
> 影响面：只改 `yichen-erp-finance` 一个模块 + 两个前端页面。**无数据库迁移**（所需列全部已存在）。

## 1. 为什么要做这个

M36 交付现金流量表时核对真库发现：`fin_settlement` 有 15 条核销记录，对应的凭证是 **0 张**。

`ArapService.settle()` 只做两件事：

1. 改 `fin_receivable` / `fin_payable` 的 `settled_amount` 与 `status`；
2. 插一条 `fin_settlement` 流水。

它**不调 `financeService.post`**。后果是凭证体系完全没感知到收付款：

| 报表 | 症状 |
|------|------|
| 资产负债表 | `1122 应收账款`、`2202 应付账款` 虚高——「已收款的应收」仍全额挂账 |
| 现金流量表 | 三节恒为 0——一笔真实的现金收付凭证都没有 |
| 经营利润表 | 不受影响（收入在出库时已确认，核销不动 6001） |

这是既有缺口，不是 M36 引入的。M36 已把现金流量表的口径用 10 例测试锁死，接上记账后立即出数。

## 2. 现状盘点（已确认的事实）

### 2.1 各类业务已经记什么账

| 业务 | bizType | 分录 |
|------|---------|------|
| 采购入库审核 | `PURCHASE_RECEIVE` | 借 `1405` 库存商品 / 贷 `2202` 应付账款 |
| 销售出库审核 | `SALES_DELIVERY` | 借 `1122` 应收账款 / 贷 `6001` 主营业务收入；借 `6401` / 贷 `1405` |
| 期末结转 | `PERIOD_CLOSING` | 损益科目 → `4103` |
| 期初余额 | `OPENING` | 账套启用前余额 |
| 年度结转 | `YEAR_CLOSING` | `4103` → `4104` |

所以核销缺的正是**最后一段**：`1122` / `2202` 怎么被清掉、钱从哪里来。

### 2.2 已存在的东西（不需要新建）

- `fin_settlement` 表已有：`id` / `tenant_id` / `doc_no` / `settle_type(RECEIVE|PAY)` / `target_id` / `amount` / `settle_date` / `method` / `status` / 审计字段 / `remark`；
- `fin_account` 已有 `1001 库存现金`、`1002 银行存款`（V44 补的），且 `is_cash = TRUE`（V47）——现金科目已就位，现金流归类 `1122` / `2202` 也已配好；
- `FinanceService.post(VoucherPostRequest)` 已自带**幂等**（同 `bizType + bizId` 已有凭证直接返回）与**借贷平衡校验**（`30003`）与**关账准入**（`30004`）；
- `uk_fin_voucher_biz (tenant_id, biz_type, biz_id) WHERE deleted = FALSE` 已保证「一张核销单最多一张凭证」。

**结论：不需要 V48 迁移，不需要新表，不需要新权限。**

### 2.3 真库当前状态（作为验收基准）

```
1002 银行存款      +20000.0000
1122 应收账款       +9560.0000
1405 库存商品      +60760.5287
2202 应付账款      -89505.3000
```

15 条核销：`RECEIVE` 3 笔合计 **250.00**（12-05 / 12-06 / 12-14，全部 `BANK`）、`PAY` 10 笔合计 **157.50**（同样三天，全部 `BANK`），全部落在 **2026-12**——而 2026-12 已关账、已结转、已年结。

## 3. 设计决策

### C1 记账与核销**同事务**，记账失败必须整单回滚

`settle()` 的 `@Transactional` 范围内调 `financeService.post`。若记账抛异常（借贷不平、科目停用、**期间已关账**），整笔核销回滚：`settled_amount` 不变、`fin_settlement` 不留行、应收状态不变。

**这一条是本设计的核心。** 允许「核销成功但没记账」正是当前 bug 的成因；如果记账失败还能核销成功，等于把同一个 bug 继续留着。

### C2 分录

| 场景 | 借方 | 贷方 |
|------|------|------|
| `RECEIVE`（收款） | 结算科目（1001 / 1002） | `1122` 应收账款 |
| `PAY`（付款） | `2202` 应付账款 | 结算科目（1001 / 1002） |

摘要：`收客户货款 / 付供应商货款 - {应收|应付单号}`。凭证 `biz_no` 取核销单号（`HX...`），`remark` 记原单据号与被核销对象。

### C3 结算科目按 `method` 映射，非法值拒绝

| `method` | 科目 | 说明 |
|----------|------|------|
| `CASH` | `1001` 库存现金 | |
| `BANK` | `1002` 银行存款 | |
| `OTHER` | `1002` 银行存款 | **暂时按银行存款处理**——票据/第三方支付需要先建 `1121 应收票据`、`1012 其他货币资金` 等科目与结算方式主数据，本项目还没有。口径写在这里，避免以后被当成 bug |
| 其他任意值 | — | 抛 `10001`「结算方式只能是 CASH / BANK / OTHER」 |

`method` 缺省时沿用既有行为取 `OTHER`（→ `1002`）。

### C4 `bizType` 用两个值区分收付

`RECEIPT`（收款）/ `PAYMENT`（付款），`bizId = fin_settlement.id`。

**为什么不用一个 `SETTLE`**：现金流量表、账龄表、审计追溯都要按「钱的进出方向」分开看，凭证类型是最省事的分类位；改成两个值零成本（`uk_fin_voucher_biz` 不看类型值）。`biz_no` 用核销单号 `HX...`。

**幂等靠 `post` 的 bizId 检查**，不新增幂等键——同一张核销单重复 post 只会得到同一张凭证。

### C5 历史补账做成**独立接口**，不做隐式回填

`POST /api/v1/finance/settlements/backfill`，权限复用 `fin:settle`：

1. 取全部 `fin_settlement`（`deleted = false`、`status = 'NORMAL'`）；
2. 逐条查 `fin_voucher` 是否已有 `(RECEIPT|PAYMENT, settlement.id)` 的凭证，有则跳过；
3. 无凭证的按 C2 记账，`voucher_date = settle_date`（**回填原核销日，不用今天**，否则账期错位）；
4. 期间已关账的捕获 `30004` 计入 `skippedPeriodClosed`，**不抛整体异常**；
5. 返回 `{total, posted, skippedPeriodClosed, failed, messages[]}`。

**为什么不放在启动时自动补**：补账会往历史月份插凭证，属于「改账」类操作，必须以明确的动作为触发点、并且能看见跳过了几条。启动时偷偷改账是不可接受的。

**为什么逐条提交而不是整批一个事务**（实现上每条 `post` 自己一个事务 + 捕获异常）：一条因为科目缺失失败，不应该让另外 14 条都补不上；返回里列出失败原因，可修复后重跑（幂等）。

**不做**：不在补账里自动反关账。已关账期间要补账，先由人在「会计期间」页反关账——这是财务的动作，不能让一个接口替它决定。

### C6 关账准入不豁免

`RECEIPT` / `PAYMENT` **不加入** `PERIOD_CLOSED_EXEMPT`。核销日期落在已关账期间 → `30004`，与「往已关月份补账」的既有口径一致。

**页面提示要写清怎么办**：核销弹窗下方加一行灰字「核销日期决定凭证日期；落在已关账期间会被拒绝，请先反关账或改核销日期」。

### C7 报表自动正确，不改任何报表代码

`BalanceSheetService` 与 `CashFlowService` 都是「按凭证现算」，不落快照。核销凭证一进库：

- 资产负债表：`1122` / `2202` 回落，`1001` / `1002` 上升，资产总额**不变**（资产内部转换），借仍等于贷；
- 现金流量表：`1002` 是现金科目、`1122` 归 `OPERATING / 销售商品、提供劳务收到的现金`、`2202` 归 `OPERATING / 购买商品、接受劳务支付的现金`（V47 已配），因此三节自动出数。

预期值（补完 15 条后）：

```
1002 → 20092.50     1122 → 9310.00     2202 → -89347.80
资产 90163.0287 = 负债 89347.80 + 权益 815.2287
现金流：销售收现 +250.00 / 购货付现 -157.50 / 净增 +92.50
        期初 20000.00 → 期末 20092.50
```

## 4. 改动清单（预计 8 个文件，无迁移）

| # | 文件 | 类型 | 内容 |
|---|------|------|------|
| 1 | `finance/service/ArapService.java` | 改 | 注入 `FinanceService`；`settle` 内 `postVoucherForSettlement`；新增 `backfillSettlementVouchers`；`settlements()` 回填凭证号 |
| 2 | `finance/entity/FinSettlement.java` | 改 | 加 `@TableField(exist=false) voucherDocNo` / `voucherStatus` 两个展示字段 |
| 3 | `finance/dto/BackfillResult.java` | 新增 | `total / posted / skippedPeriodClosed / failed / messages` |
| 4 | `finance/dto/SettleRequest.java` | 改 | 注释写明 `method` 三值与科目映射 |
| 5 | `finance/controller/ArapController.java` | 改 | `+POST /finance/settlements/backfill` |
| 6 | `yichen-erp-admin/src/test/java/com/yichen/SettlementVoucherTest.java` | 新增 | 10 例 |
| 7 | `ui/src/views/finance/Receivable.vue` | 改 | 核销记录加「凭证号」列；弹窗加科目提示；页头加「补账」按钮（`fin:settle`） |
| 8 | `ui/src/views/finance/Payable.vue` | 改 | 同上 |
| 9 | `ui/src/api/finance.ts` | 改 | `Settlement` 加 `voucherDocNo` / `voucherStatus`；`backfillSettlements()` |

前端 `method` 下拉（现金/银行/其他）与入口（`fin:settle`）已存在，**不新增页面、不加路由、不改菜单**——结算动作就发生在应收应付页里。

## 5. 接口

```
POST /api/v1/finance/settlements/backfill        （hasAuthority('fin:settle')）
  → { code:0, data: { total: 15, posted: 15, skippedPeriodClosed: 0, failed: 0, messages: [] } }
```

`GET /finance/settlements` 的返回每行增加 `voucherDocNo`（凭证号，未记账为 null）、`voucherStatus`（`POSTED` / `VOID` / null）。

## 6. 关键实现要点

```java
// settle() 末尾，仍在同一 @Transactional 内
FinSettlement record = ...; settlementMapper.insert(record);
postVoucherForSettlement(record, arOrApDocNo);   // 记账失败 = 整单回滚

private void postVoucherForSettlement(FinSettlement s, String targetDocNo) {
    boolean receive = "RECEIVE".equals(s.getSettleType());
    String cash = settleSubject(s.getMethod());      // 1001 / 1002
    VoucherPostRequest req = new VoucherPostRequest();
    req.setBizType(receive ? "RECEIPT" : "PAYMENT");
    req.setBizId(s.getId());
    req.setBizNo(s.getDocNo());
    req.setVoucherDate(s.getSettleDate());
    req.setLines(receive
        ? List.of(line("收" + targetDocNo, cash, s.getAmount(), null),
                  line("收" + targetDocNo, "1122", null, s.getAmount()))
        : List.of(line("付" + targetDocNo, "2202", s.getAmount(), null),
                  line("付" + targetDocNo, cash, null, s.getAmount())));
    financeService.post(req);
}
```

`settlements()` 回填凭证号：按 `settleType` 收集 `bizId`（= settlement id）→ 一次 `in` 查 `fin_voucher`（`biz_type in ('RECEIPT','PAYMENT')`）→ 内存映射，**不做 N+1**。

## 7. 自审疑点

| # | 疑点 | 结论 |
|---|------|------|
| Q1 | 记账失败要不要让核销回滚？ | **要**。否则复现当前 bug。C1 |
| Q2 | 已关账期间核销会被拒，业务会不会卡住？ | 会，但正确。核销日期默认今天，用户可改；提示必须写「先反关账或改日期」。C6 |
| Q3 | 补账要不要顺便反关账？ | **不要**。反关账是财务决策，一个补账接口不能替它做。C5 |
| Q4 | 补账凭证日期用今天还是原核销日？ | **原核销日**。用今天会把 12 月的收款记到别的月份，账期错位不可逆。C5 |
| Q5 | `OTHER` 映射 1002 算不算错？ | 会计上不完全准确，但系统还没有票据/第三方支付科目。**写进口径与注释**，等科目齐了再拆。C3 |
| Q6 | 一个 `SETTLE` 还是两个 bizType？ | 两个（`RECEIPT` / `PAYMENT`）。方向是报表与审计的第一分类位，分开零成本。C4 |
| Q7 | 核销重复提交会不会重复记账？ | 不会重复记账（`post` 按 bizId 幂等），但**会重复核销**（每次 insert 新 settlement，新 id）。这是既有行为，靠前端防重锁；本组件不引入强制幂等键，避免改变既有接口契约 |
| Q8 | 现金流量表需要改吗？ | 不需要。V47 已把 `1122` / `2202` 配成 OPERATING 的收现/付现，`1001` / `1002` 已 `is_cash`。C7 |
| Q9 | 核销作废 / 红冲？ | **不做**。会计上正确做法是红冲（反向记一笔），要牵出「核销单作废 → 冲销凭证 → 恢复 settled_amount」一整套状态机，属独立组件 |
| Q10 | 关账月份反做后重新关账，凭证还在吗？ | 在。反关账只改 `fin_period.status`，不动凭证；补账的凭证留在原日期 |

## 8. 测试计划（`SettlementVoucherTest`，10 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `receiveFullSettlesAndPosts` | 应收 100 全额收款 → 状态 `SETTLED`；凭证 `RECEIPT`、借 `1002` 100 / 贷 `1122` 100 |
| 2 | `receivePartialTwice` | 60 + 40 两次 → `PARTIAL` → `SETTLED`，两张凭证，`1122` 净减 100 |
| 3 | `payFullSettlesAndPosts` | 应付 200 全额付款 → 凭证 `PAYMENT`、借 `2202` 200 / 贷 `1002` 200 |
| 4 | `methodMapping` | `CASH` → `1001`；`BANK` / 无值 → `1002`；`CARD` → `10001` 且不产生核销行 |
| 5 | `postIdempotent` | 同一 settlement 重复 `post` → 仍只有 1 张凭证 |
| 6 | `closedPeriodBlocksSettle` | 关账后核销 → `30004`；**`settled_amount` 未变、无 settlement 行、无凭证**（回滚验证） |
| 7 | `cashFlowReflectsSettlement` | 收款 250 / 付款 157.5 → 现金流「销售收现」250、「购货付现」-157.5、净增 92.5 |
| 8 | `balanceSheetStillBalanced` | 核销后资产负债表 `balanced = true`，资产总额不变 |
| 9 | `backfillExisting` | 造 3 条无凭证的历史核销（其中 1 条在已关账月）→ `posted = 2`、`skippedPeriodClosed = 1`；再调一次 `posted = 0` |
| 10 | `overSettleRejected` | 超额核销仍 `10001`，且不产生凭证（回归） |

## 9. 不做

- 核销作废 / 红冲（独立组件，见 Q9）；
- 结算方式主数据（`1121 应收票据` / `1012 其他货币资金` / 票据贴现）；
- 多币种与汇兑损益；
- 收款单 / 付款单独立单据（本项目核销即单据，`fin_settlement` 就是付款单）；
- 银行对账单与自动对账；
- 预收 / 预付（`2203` / `1123`）冲抵应收应付；
- 把「核销」接入审批流（M30 的 8 类单据刻意不含财务收付款）。

## 10. 交付记录

### 10.1 改动文件（9 个，**无迁移**）

| # | 文件 | 类型 | 内容 |
|---|------|------|------|
| 1 | `finance/service/ArapService.java` | 改 | 注入 `FinanceService`；`settle` 同事务记账；`backfillSettlementVouchers`；`settlements` 回填凭证号；4 个私有方法 |
| 2 | `finance/entity/FinSettlement.java` | 改 | `@TableField(exist=false)` 加 `voucherDocNo` / `voucherStatus` |
| 3 | `finance/dto/BackfillResult.java` | 新增 | `total / posted / existed / skippedPeriodClosed / failed / messages` |
| 4 | `finance/controller/ArapController.java` | 改 | `+POST /finance/settlements/backfill` |
| 5 | `yichen-erp-admin/src/test/java/com/yichen/SettlementVoucherTest.java` | 新增 | 10 例 |
| 6 | `ui/src/api/finance.ts` | 改 | `Settlement` +2 字段、`BackfillResult`、`backfillSettlements()` |
| 7 | `ui/src/views/finance/Receivable.vue` | 改 | 补账按钮、凭证号列、核销日期提示 |
| 8 | `ui/src/views/finance/Payable.vue` | 改 | 同上 |
| 9 | `docs/settlement-voucher-design.md` + 3 张截图 | 新增 | 本文档 + 归档 |

**没有第 10 个文件**：`fin_settlement` 的列齐了、`1001`/`1002` 已在 V44 补、`is_cash` 与现金流归类已在 V47 配、`FinanceService.post` 自带幂等与平衡校验——所以这轮是纯代码，**不写 V48**。

**计划外的一处**：`BackfillResult.existed`（已有凭证条数）不在原计划里。第一次调用时 `posted + skipped + failed != total` 会让人怀疑丢数据，加这个字段让「15 条里 15 条都有凭证了」这件事自证。

### 10.2 与计划的偏差（0 处口径变化，1 处字段增加）

- 分录、`bizType`、结算科目映射、关账准入、补账口径全部按 C1..C7 实现，无改动；
- 唯一增加是 `existed` 计数（见上）。

### 10.3 测试（`SettlementVoucherTest` 10 例，一次全绿 38.94s）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `receiveFullSettlesAndPosts` | 全额收款 → `SETTLED`；凭证 `RECEIPT`，借 `1002` 100 / 贷 `1122` 100，`bizNo` = 核销单号 |
| 2 | `receivePartialTwice` | 60（BANK）+40（CASH）→ `PARTIAL`→`SETTLED`，两张凭证，`1122` 贷方合计 100 |
| 3 | `payFullSettlesAndPosts` | 付款 → 凭证 `PAYMENT`，借 `2202` 200 / 贷 `1002` 200 |
| 4 | `methodMapping` | `CASH`→`1001`；无值落库 `OTHER`→`1002`；`CARD` → `10001`，**无核销行、无凭证** |
| 5 | `postIdempotent` | 同 `bizType+bizId` 再 post 返回同一张凭证，总数仍 1 |
| 6 | `closedPeriodBlocksSettle` | 关账后核销 → `30004`；`settled_amount`=0、状态仍 `OPEN`、无流水、无凭证 |
| 7 | `cashFlowReflectsSettlement` | 收 250 / 付 157.5 → 「销售收现」250、「购货付现」-157.5、净增 92.5、期末 92.5、`balanced` |
| 8 | `balanceSheetStillBalanced` | 期初 1000 + 核销 300 → `diff=0`、`balanced=true` |
| 9 | `backfillExisting` | 3 条历史（1 条在已关账上月）→ `posted=2/skipped=1`；再调 `posted=0/existed=2` |
| 10 | `overSettleRejected` | 超额 → `10001`，无凭证 |

**回归**：`FinPeriodCloseTest` 7 + `ProfitTransferTest` 8 + `BalanceSheetTest` 8 + `YearClosingTest` 10 + `OpeningBalanceTest` 8 + `CashFlowTest` 10 = **51 例全绿**。全量口径升到 **43 个测试类 295 例**。

**一次环境故障（非代码问题）**：第一次批量跑 5 类时 `BalanceSheetTest` / `YearClosingTest` / `OpeningBalanceTest` 共 26 例报 `FATAL: terminating connection due to unexpected postmaster exit`——测试容器里的 PG 被 OOM 杀了（本机同时在跑 yichen-mall / yichen-cloud / MES 三套栈）。清理残容器后**单类串行重跑全部通过**。以后遇到「整类 error 且耗时几百秒」，先怀疑容器被 OOM，不要怀疑业务代码。

### 10.4 真机验收（12 项，全部符合）

真机初始状态：15 条核销（`RECEIVE` 5 笔 250.00 / `PAY` 10 笔 157.50，全 `BANK`，全在 2026-12），2026-12 **已关账 + 已结转 + 已年结**。

| # | 动作 | 结果 |
|---|------|------|
| 1 | 反年结 2026 | `code=0`（顺带验 M35-B「反年结需 12 月仍关账」） |
| 2 | 反结转 2026-12 | `code=0`（验「该年度未年结」守卫） |
| 3 | 反关账 2026-12 | `code=0`，状态回 `OPEN` |
| 4 | 补账第一次 | `total=15 posted=15 existed=0 skipped=0 failed=0` |
| 5 | 补账第二次 | `posted=0 existed=15`——幂等 |
| 6 | 凭证落地 | `RECEIPT` 5 张合计 250.0 / `PAYMENT` 10 张合计 157.5 |
| 7 | 科目余额 | `1002` 20000→**20092.5**、`1122` 9560→**9310**、`2202` -89505.3→**-89347.8**（与 §C7 预算值逐分对上） |
| 8 | 资产负债表 2026-12-31 | 资产 **90163.0287** = 负债 **89347.8** + 权益 **815.2287**，`diff=0`、`balanced=true`、`unmapped=[]` |
| 9 | 现金流量表 2026-12 | 销售收现 **250** / 购货付现 **-157.5** / 净增 **92.5** / 期初 20000 → 期末 **20092.5**，`balanced=true` |
| 10 | 核销记录带凭证号 | `HX20261205-003 → PZ20261221-014 POSTED` |
| 11 | 关账后核销 | `30004 期间 2026-12 已关账，不能记账或冲销该期间的凭证`；随后核对：`settled_amount` 仍 0、状态仍 `OPEN`、`RECEIPT` 凭证仍 5 张——**整笔回滚成立** |
| 12 | 恢复终态 | 重新关账 → 结转 → 年结（`PZ20261221-028`）；终态复核资产仍 90163.0287、现金流仍 92.5 |

### 10.5 浏览器回归（`e2e/m37-check.mjs`，全过）

- 应收页「历史补账」按钮存在；应付页同样存在；
- 核销记录抽屉列变为「核销单号 / 日期 / 金额 / 方式 / **凭证号** / 备注」，首行 `HX20261214-006 … PZ20261221-026`，无「未记账」标签；
- 核销弹窗有灰字提示「核销日期决定凭证日期；落在已关账期间会被拒绝…」，方式下拉三项「现金 / 银行 / 其他」；
- 现金流量表 12 月：销售收现 `¥250`、购货付现 `-¥157.50`、净增 `¥92.50`、期初 `¥20,000.00`、期末 `¥20,092.50`；
- 0 个 `.el-message--error`、0 条 console/pageerror。

截图：`docs/images/m37-settlement-history.png`、`m37-cashflow.png`、`m37-settle-dialog.png`。

### 10.6 这一轮补上的历史账

补账后 **M36 现金流量表不再是「三节恒为 0」**，资产负债表也不再虚高。两个组件的口径互为验证：M36 的 10 例测试在测试库独立成立，M37 的真机 92.5 元净增证明那套口径在真实凭证上算得对。

**唯一的遗留**：`fin_settlement` 仍无「作废/红冲」（设计文档 §9 已列不做）。核销填错金额目前只能靠再记一笔反向核销，不能作废原单——属独立组件。
