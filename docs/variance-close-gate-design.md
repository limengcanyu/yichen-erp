# M127 设计：5002 差异结转的口径闸门

> 前置阅读：`docs/wip-diff-attribution-design.md`（M126 在制差异分层）、`docs/cost-variance-close-design.md`（M87 结转本体）。
> 本文只解决一件事：**账面余额不可信时，别让它被摊进存货。**

## 1 背景

M87 的「差异结转」把 5002 的**账面余额**按各批当前成本比例摊回完工入库流水（在库改 1405、已销进 6401），目的是让 5002 归零。它是对的——差异不摊掉会永久挂在资负表的「存货」行里。

问题在前提：**它假设账面余额就是「未摊完的真实差异」**。M126 已经把 `wipDiff` 拆成三块，其中两块直接落在 5002 上，而它们都不是「真实差异」：

| 落在 5002 上的污染 | 金额 | 性质 |
|---|---|---|
| 重估凭证比流水多记贷方 | −835.3377 | 账本身错（凭证多记了），不是差异 |
| 完工流水带分项但凭证整额贷 5001 | +821.7128 | 该贷 5002 的工费贷到了 5001（应贷未贷） |
| 口径订正 `PROD_SPLIT_FIX` | −1081.5604 | 重分类动作（DR 5001 / CR 5002），不改总额 |

## 2 真机取证（2026-12，`preview` 实跑）

`POST /api/v1/finance/production/variance-close/preview {"period":"2026-12"}`：

- `balance = −195.5087`，66 个批次，`stockAmount = −146.3517`、`realizedAmount = −49.1570`。
- 也就是说**现在点「确认结转」会冲减存货 146.35 + 冲减销售成本 49.16**。

而理想口径下 5002 应该还留 **借方 899.6766**（= 分配 8000 − 重估流水 6278.6106 − 完工应贷工费 821.7128），是「该摊进成本但还没摊」的量——**方向和量都完全不同**。

余额分解（硬等式，真机逐分对上）：

```text
book = ideal + mirror − gap − fix
-195.5087 = 899.6766 + 821.7128 − 835.3377 − 1081.5604
污染合计 = book − ideal = −1095.1853
```

交叉验证：`ideal + mirror − gap = 886.0517`，正是 M86「口径订正」之前的 5002 实际余额（订正把它从 886.05 搬成 −195.51），说明分解没有漏项。

## 3 现有实现

`CostVarianceCloseService`：

- `preview(period)` 只回 `balance`（账面）+ 批次清单（`shareAmount` 按 `balance.abs()` 比例）。
- `close(period)` 直接 `balanceOf(asOf)` 取账面余额，`balance.abs() >= EPS` 才继续，然后按比例摊。
- `rollback(period)` 逐批设回原目标，差异回到 5002。

所以现在**没有任何一处知道这个余额是不是可信**。M126 知道，但它在 `report` 模块，结转在 `inventory` 模块，两边没接上。

## 4 设计

### D1 余额分解：`balanceBreakdown`

`preview` 响应新增：

```text
balanceBreakdown: {
  idealBalance: 899.6766,          // 理想口径该留存的余额（完工按分项拆行、重估按流水记账）
  contaminatedAmount: -1095.1853,  // 账面与理想的差 = Σitems + unexplained（带符号，负=让余额更贷）
  unexplainedAmount: 0.0,          // 残差：本口径未覆盖的凭证类型造成的那部分（真机 0 = 口径完备）
  clean: false,                    // |contaminatedAmount| < 0.005 且 unexplained == 0
  items: [
    { code: "RECEIPT_SPLIT_UNSPLIT", label: "完工缺分项导致 5002 应贷未贷",
      amount: 821.7128, sign: "PLUS", hint: "..." },
    { code: "REVALUATION_VOUCHER_GAP", label: "重估凭证比流水多记贷方",
      amount: -835.3377, sign: "MINUS", hint: "..." },
    { code: "SPLIT_FIX", label: "口径订正重复计入",
      amount: -1081.5604, sign: "MINUS", hint: "..." }
  ]
}
```

**硬约束**：`idealBalance + Σitems.amount + unexplainedAmount == balance`（容差 0.005），单元测试逐例锁死。

残差必须进等式、且不许倒挤：`unexplained = contaminated − Σitems`。它非 0 只说明一件事——5002 上还有本口径未覆盖的 `biz_type` 在记账，这是诊断信号（页面单列一行「另有 X 无法归因」），不是可以摊进某一块的量。这与 M126 `residual` 同一条纪律（AGENTS §220 / 坑 73）。

**`SPLIT_FIX` 的语义订正（实做时发现，原文写错）**：M86 的口径订正凭证是 `DR 1405 / CR 5002`——它**动了 5002**。而 `idealBalance` 又按当前分项把同一笔工费段算了一次（`feeSegment`），于是同一笔钱在「理想」和「账面」两边各算一遍，表现为 `fix = −Σ(PROD_SPLIT_FIX 贷 − 借)`。所以这一块不是「订正记错了科目」，而是**重复计入**，hint 必须写成「查该期订正凭证覆盖的工单是否与『有分项但当时未拆』的那批重合」。

取数（实做结论）：`report` 与 `inventory` 两个模块**不能互相依赖**，所以两段流水口径 SQL 在 `InvTransactionMapper` 里各留一份（`selectReceiptFeeSegmentUntil` / `selectReceiptRevaluationUntil`），注释互指「改一边必须同步改另一边」；凭证侧四段统一走新端口 `CostAdjustVoucherPort.subjectAmountUntil(subject, bizType, toDate)`（实现落在 finance 的 `CostAdjustVoucherPoster`，与 `balanceOf` 同源、带 `l.deleted = FALSE`）。

- `ideal = ALLOC_DR − REVAL_FLOW − FEE_SEGMENT`
- `book = balanceOf(asOf)`（已有接口，四段凭证净额）
- `gap = REVAL_FLOW − REVAL_VOUCHER_NET_CR`、`unsplit = FEE_SEGMENT − RECEIPT_CREDITED`、`fix = −SPLIT_FIX_NET_CR`

端口缺实现时**拒绝结转**（`SYSTEM_ERROR`），不允许当成 0——当 0 会让闸门误判「账是干净的」。

### D2 结转闸门

`close(period)` 在摊批次之前先算 D1：

- `clean == true` → 照旧结转（行为不变）。
- `clean == false` → **拒绝**，抛 `BusinessException(30002, ...)`，消息按行列出三块金额 + 各自的修复入口，并说明「直接结转会把 −1095.19 的非差异摊进存货，方向还可能相反」。
- 请求体新增 `force: boolean`（默认 false）：`force=true` 时放行，并在结转单上记 `forced=true` + 强制原因，页面红条长期可见。

**为什么不默默「按理想额结转」**：`idealBalance` 是「应当留存的余额」，不是「该摊的量」。拿它去摊会让 5002 变成 `−195.51 − 899.68 = −1095.19`（更贷），永远归不了零——归零只能摊账面余额。所以药方不是改摊多少，而是**先把账修对**。

### D3 前端

「5002 差异结转」区块：

- 余额卡片下方加一行小字：`账面 −195.51 · 理想 899.68 · 待清理 −1,095.19`。
- `clean == false` 时显示红色告警条（三块明细 + 修复入口），`确认结转`/`结转预演` 灰掉，下方一个勾选框「我已了解该余额含 1,095.19 的非差异，仍要结转」→ 勾上才能点，点击时带 `force: true`。
- `clean == true` 时告警条不出现，按钮照旧。

### D4 不做

- 不自动修账：不补「完工拆行」凭证、不订正重估差。修复各有自己的入口（MES 重估、口径订正、历史认定不清洗），本轮只做「拦」和「说清」。
- 不改 `rollback` 语义。
- 不新增端点、不新增权限码（沿用 `fin:period`）。

## 5 契约

```text
POST /api/v1/finance/production/variance-close/preview   {"period":"2026-12"}
POST /api/v1/finance/production/variance-close           {"period":"2026-12","force":false}
```

`CostVarianceCloseRequest` 加 `force`（可空布尔，缺省 false）。
`CostVarianceCloseView` 加 `balanceBreakdown`；`InvCostVarianceClose` 加 `forced` + `force_reason`（**需要迁移 V101**）。

## 6 测试（`VarianceCloseGateTest`，新增）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 空账 | 三块全 0、`clean=true`、恒等式成立 |
| 2 | 干净账（分配 100 + 完工带分项且凭证已拆行 40） | `balance=60`、`ideal=60`、`contaminated=0`、`clean=true` |
| 3 | 重估凭证多记 30（流水侧一笔都没有） | `gap=−30`、`clean=false`、`close` 抛 30002 且消息含「重估凭证多记」与 `30` |
| 4 | 完工分项有、凭证整额冲 5001 | `unsplit=40`、不干净；补一张拆行凭证后 `unsplit=0`、恢复干净 |
| 5 | 口径订正 `DR 1405 / CR 5002 30` | `fix=−30`、不干净 |
| 6 | 5002 上出现 `MANUAL_JE` 贷 10 | `unexplained=−10`、消息含「无法归因」 |
| 7 | `force=true` | 放行、`forced` + `forceReason` 落库、未填原因时兜「未填写原因」；反做后再 force 可写入自定义原因 |

三条反向验证（实测全红）：
1. `unsplit` 符号写成 `receiptCredited − feeSegment` → 用例 4 红。
2. `clean` 拍成恒 `true` → 用例 2/3/4/5/6 五例红。
3. `unexplained` 拍成恒 0 → 用例 6 的恒等式断言红。

回归：`ProductionVarianceCloseTest`（19 例）、`ProductionCostSummaryTest`（17）、`WipDiffAttributionTest`（7）、`CostAdjustTest`、`CostRealizedFlowTest`、`OverheadAllocationTest`、`ReceiptCostSplitTest`、`WorkOrderCostTest`、`ProductionVoucherTest` 共 **138 例全绿**。

**M87 那 19 例的造数要改（实做发现）**：它们用 `biz_type=VC_TEST` 的手工凭证造 5002 余额——生产上不会出现的来源类型，闸门按设计正是要拦。已把这 19 例的 `close(PERIOD)` 全部改成 `close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造")`，并在类头写明分工：本类只测摊分数学与凭证方向，闸门由 `VarianceCloseGateTest` 覆盖。**这是闸门的真实行为变化，不是测试妥协**：任何账套只要 5002 上有四类之外的来源，都必须先修账或显式强制。

## 7 验收判据（真机 2026-12）

- `preview.balanceBreakdown`：`idealBalance=899.6766`、`contaminatedAmount=−1095.1853`、`clean=false`、三项 `821.7128 / −835.3377 / −1081.5604`（容差 0.01）。
- `POST close {"period":"2026-12"}` 返回 `code=30002`，消息含三块金额；**账不能动**（`fin_voucher` 条数、`inv_cost_adjust` 条数、`inv_transaction.cost_amount` 前后一致）。
- 浏览器：告警条出现、按钮灰掉、勾选框勾上后可点、点后仍拒绝（因未带 force）——页面与接口守卫一致。

## 8 风险

| 风险 | 处理 |
|---|---|
| 闸门把「本该能结的账」也拦住，用户无法月结 | `force=true` 是明确逃生口，且结转单留痕；真机三块各自有修复入口，不是死路 |
| `idealBalance` 依赖 M126 的三个查询，那边改了这边跟着错 | D1 明写复用同一 mapper；`ProductionCostSummaryTest` 与新测试都会红 |
| 订正后 `SPLIT_FIX` 与「完工拆行」**确实**重叠计一次 | 这就是 D1 的结论本身：`fix` 就是那笔重复，不假装它不存在；真机 −1081.5604 与 M126 的镜像 821.7128 同源不同额（订正按「应拆 − 已拆」、镜像按当前分项），两者都要在页面上说清 |
| `inventory` / `report` 两份工费段 SQL 走偏 | 两处注释互指「改一边必须同步改另一边」；新测试的 `ideal` 与 M126 报表在同一造数下互为镜像，偏了会两边同时红 |
