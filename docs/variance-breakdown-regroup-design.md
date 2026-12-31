# M128 设计：5002 余额分解去重与闸门分级

> 前置：`docs/variance-close-gate-design.md`（M127 闸门的本体）、`docs/wip-diff-attribution-design.md`（M126 在制差异分层）。
> 本文只解决一件事：**M127 的「污染 1,095.19」里，有一半是口径重复，不是账错。**

## 1 起因：M127 自己留的两条线索

M127 §8 风险表第 3 行原文：「`SPLIT_FIX` 与『完工拆行』**确实**重叠计一次」。
M127 §6 用例 4 与用例 5 是两条独立用例（`unsplit=40` / `fix=−30`），但它们描述的是**同一枚硬币的两面**：

- `RECEIPT_SPLIT_UNSPLIT`（+821.7128）= 「按分项该贷 5002 的工费，完工凭证没贷」（该贷未贷）
- `SPLIT_FIX`（−1081.5604）= 「M86 的订正凭证已经把工费贷进 5002 了」

一个说「没贷」，一个说「贷了」。两者同时列入「污染」并相加，等于把同一笔工费算成两笔污染。

## 2 真机取证（2026-12）

### 2.1 订正凭证的实体

```text
doc_no         biz_type       biz_no   voucher_date  lines
PZ20261225-046 PROD_SPLIT_FIX 2026-12  2026-12-25    DR 5001 1081.5604 / CR 5002 1081.5604
```

### 2.2 完工凭证至今没有一笔拆过行

`PROD_RECEIPT` 最近 8 张凭证，**全部是两行** `DR 1405 全额 / CR 5001 全额`，5002 上一分未贷：

| doc_no | biz_no | lines |
|---|---|---|
| PZ20261227-002 | WO202612170003 | 1405:600.7720/0 · 5001:0/600.7720 |
| PZ20261227-001 | WO202612170002 | 1405:1501.9300/0 · 5001:0/1501.9300 |
| PZ20261224-102 | WO202612240004 | 1405:200.0000/0 · 5001:0/200.0000 |
| PZ20261224-007 | WO-M59A-2 | 1405:19.2000/0 · 5001:0/19.2000 |

拆行代码在 `ProductionVoucherPoster`（M86 D1–D5）是**在的**，入口也传了 `materialCostAmount`（`OpenApiWriteService.postProductionVoucher`）。
没拆的原因：**入库当时 MES 没带分项，分项是 M125 的批量重估事后 stamp 到流水上的**——凭证那一刻已经生成，事后补的分项不会回头改凭证。

### 2.3 两个「工费段」的估算口径

| 口径 | 取值 | 含义 |
|---|---|---|
| `feeSegment`（按流水当前分项） | **821.7128** | 14 笔带分项流水里 11 笔工费 > 0 的合计（`|cost| − min(material,|cost|)`，逐笔已核） |
| `splitFixNetCr`（订正凭证） | **1081.5604** | M86 按「完工总额 − 领料总额」估的工费，覆盖**全部**完工（含 65 笔无分项、分项不可核实的） |

两者差 **259.8476**，来源明确：**订正的覆盖范围比「能按分项核实的部分」大**。这不是「订正多搬了」，而是「两种估算的对象不同」——订正估算的是全量，`feeSegment` 只能核实子集。

逐笔复核 `feeSegment`（真机 14 笔明细，合计 821.7128 完全对上）：

```text
12-16 WO202612160016   cost 0       mat 53.1148  → 工费 0（材料额超过总额，截 0）
12-17 WO202612170001   cost 50      mat 28.0405  → 21.9595
12-17 WO202612170004   cost 100     mat 39.2567  → 60.7433
12-18 WO202612180001   cost 3.2     mat 3.2      → 0
12-18 WO202612180002   cost 10      mat 3.2      → 6.8
12-18 WO202612180003   cost 60      mat 3.2      → 56.8
12-18 WO202612180004   cost 10      mat 3.2      → 6.8
12-18 WO202612180005   cost 63.2    mat 3.2      → 60.0
12-18 WO202612180006   cost 99.2    mat 3.2      → 96.0
12-24 WO-M59A-2        cost 12.8    mat 3.2      → 9.6
12-24 WO-M59A-2        cost 19.2    mat 4.8      → 14.4
12-24 WO202612240004   cost 100     mat 108      → 0（材料额超过总额，截 0）
12-24 WO202612240004   cost 100     mat 108      → 0
12-27 WO202612170003   cost 600.772 mat 112.162  → 488.61
```

## 3 关键判断：「该贷未贷」不是存货层面的账错

M86 §1.3 已经给过这条数学：资负表「存货」行 = `1405 + 5001 + 5002 + 5101`，**工费在这几个科目之间怎么摆都改不了合计**。

所以「完工没拆行、工费留在 5001」与「完工拆了行、工费落到 5002」是**同一笔存货成本的两种科目摆法**，合计一分不差。它可以被 M86 的订正搬来搬去，但**不构成存货被错记**。

真正构成存货被错记的只有一类：**凭证与流水不一致**——流水说成本改了、凭证按旧口径记，那 5002 上就凭空多出（或少掉）一笔没有业务对应的贷方，结转时会被摊进存货，把存货做小（或做大）。

| 类别 | 判据 | 结转时会发生什么 | 能不能修 |
|---|---|---|---|
| 账错 | 凭证 ≠ 流水（`REVALUATION_VOUCHER_GAP`） | 凭空冲减/冲增存货 | **能修**（核对 CA 重估凭证） |
| 口径差 | 两种工费估算不可比（`SPLIT_ESTIMATE_DIFF`） | 摊掉它正是 M87 的本意 | **修不了**（不是错，是估算对象不同） |

M127 把两类混在一个「污染合计」里，于是：
- 数字吓人（1,095.19，是真实账错的 1.31 倍）；
- 给出的修法不可执行（「查该期订正凭证覆盖的工单是否与『有分项但当时未拆』的那批重合」——订正凭证没有工单明细，这句无法落地）。

## 4 设计

### D1 分解重排：三项 → 两项 + 分级

`balanceBreakdown` 保持 `idealBalance` 不变（`alloc − revalFlow − feeSegment`，真机 899.6766），`items` 改为：

```text
items: [
  { code: "REVALUATION_VOUCHER_GAP", label: "重估凭证比流水多记", amount: -835.3377,
    sign: "MINUS", severity: "FIXABLE",
    hint: "流水说成本改了 6278.6106、凭证记了 7113.9483 的贷方；核对该期 CA 开头重估凭证的对方科目" },
  { code: "SPLIT_ESTIMATE_DIFF", label: "工费两种估算不可比", amount: -259.8476,
    sign: "MINUS", severity: "ABSORBED",
    hint: "订正凭证按「完工总额 − 领料额」估了 1081.5604（覆盖全部完工），
          按分项能核实的是 821.7128；差额属估算对象不同，修不了，结转时一并摊掉" }
]
```

**合并后的计算**（取代 M127 的两段）：

```text
splitCredited = receiptCredited + splitFixNetCr      // 完工凭证自己拆的 + 订正补的（真机 0 + 1081.5604）
coverageGap   = feeSegment − splitCredited            // 真机 821.7128 − 1081.5604 = −259.8476
gap           = revalFlow − revalVoucherNetCr         // 真机 −835.3377（与 M127 同）
contaminated  = balance − ideal                       // 真机 −1095.1853
unexplained   = contaminated − (gap + coverageGap)    // 真机 0
```

硬等式（容差 0.005，逐例锁死）：

```text
ideal + gap + coverageGap + unexplained == balance
899.6766 + (−835.3377) + (−259.8476) + 0 = −195.5087   ✔ 真机逐分对上
```

`unexplained` 仍是「本口径未覆盖的凭证类型」，非 0 单列、不许倒挤（M126 / M127 同一条纪律，AGENTS 坑 73 / 220）。

### D2 闸门分级：只拦 `FIXABLE`

`clean` 的语义改为「**没有需要先修的账错**」，不再等于「余额为零污染」：

```text
blockingAmount = |gap| + |unexplained|        // 只累加 FIXABLE 与残差
clean          = blockingAmount < 0.01
```

- `clean == false` → 拒绝结转，消息**只点 `gap` 与残差**，并说明「另有 −259.85 属工费估算口径差，结转时会一并摊掉，不需要处理」。
- `clean == true` → 照旧结转。此时 `coverageGap` 可以是任意值——**这正是 M87 要摊的东西**。

`ABSORBED` 项不拦的理由要写进代码注释与页面文案：**摊掉它不等于修好它，而是它本来就该被摊掉**。若把它也拦，任何做过分项订正的账套都将永久无法月结，且没有任何动作能让它归零。

`CostVarianceCloseView` 加 `blockingAmount`（`BigDecimal`）与 `absorbedAmount`（`BigDecimal`，`ABSORBED` 项合计，供页面展示「结转会一并摊掉 X」）。

### D3 DTO / 契约

`CostVarianceBalanceItemView` 加 `severity`（`String`，取值 `FIXABLE` / `ABSORBED`），删两个旧常量 `RECEIPT_SPLIT_UNSPLIT` / `SPLIT_FIX`，加 `SPLIT_ESTIMATE_DIFF`。

`CostVarianceBalanceBreakdownView` 加 `blockingAmount` / `absorbedAmount`。

不改端点、不改请求体、**不加迁移**（`forced` / `force_reason` 已在 V101）。

### D4 前端

`ProductionCost.vue` 的成因表：
- 每行末尾加一枚 tag：「需先修账」（`FIXABLE`，红）/「结转时一并摊」（`ABSORBED`，灰）。
- 三数小字改为：`账面 −195.51 · 理想 899.68 · 需先修账 835.34`（第三个数用 `blockingAmount`，不再显示 `等待清理 1,095.19`）。
- 勾选框文案改为「我已了解该余额含 835.34 的账错，仍要强制结转」——数字跟着 `blockingAmount` 走，不再写死。

### D5 不做

- **不补拆行凭证**：完工凭证没拆是「MES 入库时没带分项」，属 M86 的入口问题；事后补拆只会把「估算差」再叠一层。
- **不回冲订正 259.8476**：订正按全量估算，没有工单明细可切，回冲只会造出新的不可归因数。
- 不改 `close` 的摊分数学、不改 `rollback`、不加端点/权限码/菜单。

## 5 测试（改造 `VarianceCloseGateTest`）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 空账 | 两项全 0、`clean=true`、`blockingAmount=0` |
| 2 | 干净账（分配 100 + 完工带分项且凭证已拆行 40） | `balance=60`、`ideal=60`、`clean=true` |
| 3 | 重估凭证多记 30 | `gap=−30`、`severity=FIXABLE`、`blockingAmount=30`、`close` 抛 30002 |
| 4 | 完工分项有、凭证整额冲 5001（未订正） | `coverageGap=+40`、`severity=ABSORBED`、**`clean=true` 且能结转** |
| 5 | 完工分项 40 + 订正 30（订正不足） | `coverageGap=+10`、`clean=true` |
| 6 | 完工分项 30 + 订正 40（订正超覆盖） | `coverageGap=−10`、`clean=true` |
| 7 | `MANUAL_JE` 贷 10 | `unexplained=−10`、`blockingAmount=10`、`clean=false`、消息含「无法归因」 |
| 8 | `force=true` | 放行、`forced` + `forceReason` 落库 |
| 9 | 硬等式 | 每例都断言 `ideal + gap + coverageGap + unexplained == balance` |

**用例 4/5/6 是本次的语义翻转**：M127 里「未拆」「订正」都是拦的理由，现在都是 `clean=true`。必须有用例 4 单独锁死「只差工费摆放时，账是可以结的」——否则下次又会被当成污染。

三条反向验证（必须实红）：
1. `coverageGap` 符号写成 `splitCredited − feeSegment` → 用例 4/6 红。
2. `blockingAmount` 把 `coverageGap` 也加进去 → 用例 4/5/6 红（又拦住可结的账）。
3. `unexplained` 拍成恒 0 → 用例 7 恒等式红。

回归：`ProductionVarianceCloseTest`（19）、`ProductionCostSummaryTest`（17）、`WipDiffAttributionTest`（7）、`ReceiptCostSplitTest`、`ProductionVoucherTest` 等成本类全跑。

## 6 验收判据（真机 2026-12）

- `preview.balanceBreakdown`：`idealBalance=899.6766`、`contaminatedAmount=−1095.1853`、`blockingAmount=835.3377`、`absorbedAmount=−259.8476`、`unexplainedAmount=0`、`clean=false`；`items` 两项，`severity` 分别为 `FIXABLE` / `ABSORBED`（容差 0.01）。
- `POST close {"period":"2026-12"}` 仍返回 `code=30002`，但消息**只剩一条**成因（重估凭证多记 835.34）+ 一句「另有 −259.85 属估算口径差，结转时会一并摊掉」。
- 页面：成因表两行两枚 tag；第三个小字是 `835.34`；按钮仍灰、勾选框仍可强制。
- **账不动**：`fin_voucher` / `fin_voucher_line` / `inv_transaction` / `inv_cost_variance_close` 条数与金额前后一致。

## 7 风险

| 风险 | 处理 |
|---|---|
| 放行「未拆」后有人以为「工费摆放无所谓」 | 页面对 `ABSORBED` 行显示「结转时一并摊掉 X」；结转后 5002 归零，5001 的贷方余额仍在（M86 §1.3 已说明合计不变） |
| M126 报表的 5002 `diff=−835.3377` 与 M128 的 `blockingAmount=835.3377` 数字相同但口径不同 | 两处注释互指：M126 的 `diff` 是「扣掉订正额后的差额」，M128 的 `blocking` 是「凭证与流水不一致」；真机同值是因为真机订正恰好盖住未拆，**不是恒等**，测试用例 4/5/6 专门造出两者不同的账 |
| `SPLIT_ESTIMATE_DIFF` 在别的账套可能符号相反（该贷未贷） | 符号由 `coverageGap` 决定，页面 tag 不写死方向；用例 4（+40）与 6（−10）两头都覆盖 |
