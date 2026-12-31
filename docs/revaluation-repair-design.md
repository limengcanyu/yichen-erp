# M129 重估两侧补账：把 5002 的 835.34 拆成「可修的两笔」

> 状态：设计待确认｜日期：2026-12-31｜前置：M128（`docs/variance-breakdown-regroup-design.md`）
>
> 一句话：M128 把口径差放行后，2026-12 仍被 `REVALUATION_VOUCHER_GAP = −835.3377` 拦着。
> 逐张核对后发现**凭证 100% 正确**，835.34 全部是「明细侧少写」——
> 71 张单的「已实现差异」没写流水（955.1347）、9 张单的重估没出凭证（119.7970）。
> 两笔都补齐后 `blocking` 落到 0.006（< 0.01），闸门自动放行，**不需要 force、不改任何历史金额**。

## §1 起因：M128 留下的最后一个阻塞

M128 的真机结果：

| 项 | 金额 | 性质 |
|---|---|---|
| `balance`（5002 账面） | −195.5087 | 贷方余额 195.51 |
| `idealBalance` | 899.6766 | 应留借方 899.68 |
| `REVALUATION_VOUCHER_GAP` | **−835.3377** | `FIXABLE` → 拦结转 |
| `SPLIT_ESTIMATE_DIFF` | −259.8476 | `ABSORBED` → 放行 |
| `blockingAmount` | 835.3377 | `clean=false` |

`gap = revalFlow − revalVoucherNetCr = 6278.6106 − 7113.9483`。M128 的成因文案写的是
「重估凭证比流水多记，核对 CA 开头凭证的对方科目，不应记 5002 的部分改记 5001」——
**这条修法照着做不出来**，因为对方科目只有 1405 与 6401，没有一张记到 5001（只剩一笔 7.40 的
`MANUAL` 特例）。所以闸门在这个账套上等于永久阻塞。本轮先把这 835.34 拆到能动手的粒度。

## §2 真机取证（四步，全部闭合验算）

### 2.1 凭证侧：327 张单逐张与凭证完全相等，**0 张不等**

```sql
-- 单应记 = diff_amount（在库）+ realized_diff_amount（已实现）；与凭证 5002 净额逐张比
with v as (select v.biz_no, sum(case when l.subject_code='5002' and l.credit_amount>0 then l.credit_amount
             when l.subject_code='5002' and l.debit_amount>0 then -l.debit_amount else 0 end) net_cr
           from fin_voucher v join fin_voucher_line l on l.voucher_id=v.id and l.subject_code='5002' and l.deleted=false
           where v.biz_type='COST_ADJUST' and v.deleted=false group by 1)
select count(*), count(*) filter (where abs((a.diff_amount+coalesce(a.realized_diff_amount,0))-v.net_cr)>0.005),
       sum(a.diff_amount+coalesce(a.realized_diff_amount,0)), sum(v.net_cr)
from inv_cost_adjust a join v on v.biz_no=a.doc_no where a.deleted=false
```

结果：`327 张 / 不等 0 张 / 单应记 7113.9483 / 凭证 7113.9483`。

**结论：凭证一分钱没错**。M128 那句「凭证按旧口径多记」是错的假设，真机数据直接反驳
（与 M127 段「`SPLIT_FIX` 并非记错科目」同款教训，AGENTS 坑 224 已经写过一次，这次是同一毛病的第二例）。

### 2.2 流水侧：`realized_diff_amount` 有 1707.27，只写了 752.14

`InvCostAdjustService` 有两条写流水的路径：

| 路径 | 触发条件 | 写什么流水 |
|---|---|---|
| `adjustFullyRealized` | 该批**全部**已出库（`onHand <= 0`） | `COST_REALIZED`，金额 = 差额（M89 修过类型） |
| `adjustOne` | 该批**部分**在库 | `COST_ADJ`，金额 = 在库部分的 `diff_amount`；**已实现部分只写进单的 `realized_diff_amount`，不写流水** |

真机：

| 口径 | 金额 | 来源 |
|---|---|---|
| `sum(diff_amount)`（在库） | 5526.4737 | = `COST_ADJ` 流水 302 笔合计，逐笔一致 |
| `sum(realized_diff_amount)`（已实现） | **1707.2746** | 104 张单 |
| 其中已写流水的（`COST_REALIZED`） | 752.1369 | 33 张「全部出库」单 |
| **漏记流水** | **955.1377** | 71 张「部分出库」单 ← 缺陷在这里 |

### 2.3 凭证侧：328 张逐张相等，剩 8 张不一致（两类）

用「单应记 = `diff + realized`」对 `biz_no` 左连接凭证（无凭证视为 0），只有 8 张不等，合计
**119.8000**，且**有凭证的 328 张 0 张不等**（与 2.1 的 inner join 结论一致）：

| 类别 | 张数 | 金额 | 明细 |
|---|---|---|---|
| 完全没出凭证 | **7** | **127.2000** | `CA20261218-001..005`（−6.80 / 20 / 24 / 34 / 48）、`CA20261224-004/005`（3.20 / 4.80） |
| 有凭证但对方科目记错 | **1** | **7.4000** | `CA20261218-006`：单应记 −7.40（成本下调 → 该借 5002），凭证却写成 `借 5001 7.40`，5002 一分没动 |

两类合计 `127.20 − 7.40 = 119.80`，方向相反所以要相减（不是相加，也不是 9 张）。

### 2.4 三块闭合

```text
gap 835.3377 = 漏记已实现流水 955.1377 − 缺凭证 127.2000 + 对方科目错 7.4000
             = 955.1377 − 119.8000
             = 835.3377                                ✓
```

反向验证三条：
- `revalFlow 6278.6106 = 5526.4737（全部单的在库差异）+ 752.1369（全部出库单的已实现）` ✓
- `Σ(diff+realized) 7233.7483 = Σdiff 5526.4737 + Σrealized 1707.2746` ✓
- `凭证 7113.9483 + 127.20 − 7.40 = 7233.7483`（= 单应记）✓

### 2.5 真机落地时撞到的第二个坑：`biz_id` 要跳两层

补账代码第一版把 `COST_REALIZED` 的 `biz_id` 直接写成 `inv_cost_adjust.trans_id`，理由是「指向入库流水」。
真机补完 71 条 955.1377 之后 `flow` 仍是 6278.6106、`flowResidual` 仍 955.1377，日志无异常：
补的流水确实落库了（`trans_time` 全在 12 月、`biz_no` 全对），但闸门口径的 SQL
（`biz_id IN (SELECT id FROM inv_transaction WHERE trans_type='MES_IN' AND biz_type='MES_WORK_ORDER')`）
一笔也圈不到它。

查真机形状：`inv_cost_adjust.trans_id` 指向的是**本单那笔 `COST_ADJ` 重估流水**，不是入库流水；
入库流水 id 记在那笔 `COST_ADJ` 的 `biz_id` 上。即：

```text
inv_cost_adjust.trans_id → inv_transaction(COST_ADJ).id
                                └─ biz_id → inv_transaction(MES_IN).id   ← 闸门认的是这个
```

第一版的测试夹具把 `trans_id` 直接写成了入库流水 id（单跳），所以 13 例全绿也没发现——
**夹具比生产少绕了一层指针，就等于给 bug 开了绿灯**。修法：`resolveReceiptFlowId()` 跳两层
（单据 `trans_id` → 重估流水的 `biz_id`），跳不到才退化；夹具改成真机形状后用例 11 才开始真的守这条。

## §3 关键判断

1. **「单据 → 凭证」这条链路是对的，缺的是明细侧**：凭证按 `diff + realized` 逐张精确，流水只按 `diff` 记、
   只有「全部出库」才补 `COST_REALIZED`。所以修法是**补流水 + 补凭证**，不是改金额、不是红冲。
2. **两笔都在现有模型内可表达**：`COST_REALIZED` 流水类型已存在（M89），`CostAdjustVoucherPort` 已在
   生成 `COST_ADJUST` 凭证。不需要新表、不需要迁移。
3. **补完后闸门自己会放过**，不需要把 `REVALUATION_VOUCHER_GAP` 降级成 `ABSORBED`（那等于把校验废掉，
   AGENTS 坑 73 / 220 的反面）。下面 §6 有完整数的推导。

## §4 设计

### D1 只读对照：`GET /api/v1/finance/production/revaluation/reconcile?period=2026-12`

按重估单逐张三方比对，返回：

```json
{
  "period": "2026-12",
  "docCount": 336,
  "inStockAmount": 5526.4737,        // Σ diff_amount
  "realizedAmount": 1707.2746,       // Σ realized_diff_amount
  "flowAmount": 6278.6106,           // 流水（COST_ADJ + COST_REALIZED）
  "voucherAmount": 7113.9483,        // 凭证 5002 净贷
  "missingRealizedFlows": { "count": 71,  "amount": 955.1377, "docNos": ["CA20261224-012", ...] },
  "missingVouchers":      { "count": 7,   "amount": 127.2000, "docNos": ["CA20261218-001", ...] },
  "wrongCounterSubject":  { "count": 1,   "amount": 7.4000,   "docNos": ["CA20261218-006"] },
  "gap": -835.3377,
  "identity": 0.0000                 // 955.1377 − 127.2000 + 7.4000 + gap，必须为 0
}
```

- `docNos` 上限 200 条，超出给 `truncated=true`（与 M126 未配对明细同款）。
- `missingRealizedFlows`：`diff_amount ≠ 0` **且** `realized_diff_amount ≠ 0`（「部分出库」）——
  「全部出库」的 33 张（`diff=0`）已由 `adjustFullyRealized` 写好 `COST_REALIZED` 流水，不能再补一次。
  **判据不能写成「`realized ≠ 0` 且按 `biz_id` 查不到流水」**：历史那 33 笔 `COST_REALIZED` 的
  `biz_id` 指向**入库流水 id**（`adjustFullyRealized` 里 `flow.setBizId(inbound.getId())`），
  不是重估单 id，按单 id 查会把 104 张全判成缺（真机实测）。
- `missingVouchers`：单存在、`biz_no` 查不到**含 5002 行**的 `COST_ADJUST` 凭证（只查「有无凭证」会漏掉
  2.3 里「有凭证无 5002 行」那张）。
- `wrongCounterSubject`：凭证存在但 5002 净额与单应记不等，且差额能在借方科目上找到同一金额
  （真机 `CA20261218-006`：`借 5001 7.40` vs 单应记 −7.40）。
- 口径**只读、不写**；`identity` 不为 0 时前端红条，提示「补账口径漏了一类，把本期数据发给开发」。

### D2 补流水：`POST /api/v1/finance/production/revaluation/repair-flows`

对 D1 的 `missingRealizedFlows` 逐张补一条 `COST_REALIZED` 流水：

| 字段 | 取值 | 理由 |
|---|---|---|
| `trans_type` | `COST_REALIZED` | 与 `adjustFullyRealized` 同类型，报表/回放都认 |
| `cost_amount` | 该单 `realized_diff_amount` | 单上已有权威值，不重算 |
| `quantity` | 0 | 已实现部分不动台账数量（同 M89） |
| `biz_type` / `biz_no` | `MES_WORK_ORDER` / 该单 `work_order_no` | 与既有流水形状一致 |
| `biz_id` | 该单 `id` | 幂等键 |
| `trans_time` | 该单 `created_time` 的日期（取 `voucher_date` 更稳） | 落在原期间，不能落到今天 |
| `remark` | `M129 补记已实现差异（重估单 CAxxxx）` | 可追溯 |

幂等：**按 `biz_id` 查是否已有 `COST_REALIZED` 流水**，有就跳过并计入 `skipped`（不按金额判断，
金额可能同为 0）。单张失败不回滚整批——逐张独立事务 + 结果清单（`{docNo, amount, status}`）。
反做：`DELETE` 不开放，改为「撤销 M129 补记」按 `remark` 前缀 + `biz_id` 定位软删。

### D3 补凭证：`POST /api/v1/finance/production/revaluation/repair-vouchers`

一个端点处理两类（语义不同、都不改历史凭证金额）：

**① 补缺凭证**（`missingVouchers`，7 张 / 127.20）——按单生成 `COST_ADJUST` 凭证（`biz_no` = 单号）：

- 借方：`diff_amount` 按「在库 / 已实现」拆 1405 / 6401（沿用 `InvCostAdjustService` 现有分录拼法，不另写一套）；
- 贷方：5002，金额 = `diff + realized`；
- 单应记为负（成本下调）时方向反过来（借 5002 / 贷 1405|6401），真机 `CA20261218-001` 就是 −6.80；
- **金额为 0 的分录不生成**（坑 35）；
- 凭证日期 = 该单所属期间期末（`voucher_date`，不能用今天）；
- 幂等：`biz_no` 已有含 5002 行的 `COST_ADJUST` 凭证就跳过。

**② 订正对方科目**（`wrongCounterSubject`，1 张 / 7.40）——`CA20261218-006` 的凭证写成
`借 5001 7.40`，正确该是 `借 5002 7.40`。补一张订正凭证：`借 5002 7.40 / 贷 5001 7.40`
（金额、日期取原凭证；`biz_no` 加 `-FIX` 后缀 + `biz_type = COST_ADJUST`，幂等按该 `biz_no` 是否已存在）。
**不删、不改原凭证**（审计要留痕，同坑 18「作废与删除是两个层次」）。

结果返回：`{ missingRepaired, counterSubjectFixed, skipped, details: [{docNo, amount, status}] }`。

### D4 闸门联动（不改判据，只改文案）

`REVALUATION_VOUCHER_GAP` 是 `revalFlow − voucher`，符号会随「哪侧缺」翻转，所以文案改成方向无关的：

| 符号 | 文案 |
|---|---|
| `gap < 0`（流水少） | 「重估流水比凭证少 X：明细侧漏记，可点『补流水』修」 |
| `gap > 0`（凭证少） | 「重估凭证比流水少 X：漏出凭证，可点『补凭证』修」 |

`severity` 保持 `FIXABLE`，`blocking` 判据一行不动。

### D5 前端（`ProductionCost.vue` 5002 差异块内）

- 新增折叠面板「重估两侧对照」：四个金额（在库 / 已实现 / 流水 / 凭证）+ 三行缺口（笔数、金额、单号前 5 个：
  漏记流水 / 缺凭证 / 对方科目错）。
- 两个按钮，仅在对应缺口 > 0.01 时可点：`补流水 (71 张)`、`补凭证 (7 张 + 订正 1 张)`，点击后二次确认
  （列出张数与金额、写明「补完会改变 5002 余额与流水合计，可撤销」），完成后自动重新预演并展示补账结果。
- 权限沿用 `fin:period`，不新增权限码（坑 49）。

### D6 不做

- 不改任何历史凭证金额、不重算历史成本、不动库存数量。
- 不把 `REVALUATION_VOUCHER_GAP` 降级成 `ABSORBED`。
- 不做「自动补所有期间」——只补调用方传入的那个期间。
- 不顺手清 M123 遗留脏数据与 M126 的历史灌库批次。

## §5 测试

新增 `RevaluationRepairTest`（`yichen-erp-admin/src/test/java/com/yichen/`），造数用 jdbc 直写
`inv_cost_adjust` / `inv_transaction` / `fin_voucher` / `fin_voucher_line`（范式照 `VarianceCloseGateTest`）。

| # | 用例 | 期望 |
|---|---|---|
| 1 | 空账 | `docCount=0`，四个金额全 0，三个缺口全空，`identity=0` |
| 2 | 全对账 | 1 张「部分出库」单（在库 40 + 已实现 10）+ 流水 40（`COST_ADJ`）+ `COST_REALIZED` 10 + 凭证 50 → 缺口全空、`gap=0` |
| 3 | 漏已实现流水 | 单 `diff=40, realized=10` 但只有 `COST_ADJ 40` → `missingRealizedFlows={1,10}`、`gap=-10` |
| 4 | 补流水后归零 | 在 3 上跑 `repair-flows` → 流水变 50、`gap=0`、缺口清零、单的 `trans_id` 仍空（不改单） |
| 5 | 幂等 | 连跑两次 `repair-flows` → 第二次 `repaired=0 / skipped=1`，`COST_REALIZED` 流水仍只有一条 |
| 6 | 缺凭证 | 单 50 无凭证 → `missingVouchers={1,50}`、`gap=+50` |
| 7 | 补凭证后归零 + 幂等 | 在 6 上跑 `repair-vouchers` → 凭证净贷 50、`gap=0`；再跑一次 `missingRepaired=0 / skipped=1` |
| 8 | 0 金额单 | `realized=0` 或 `diff+realized=0` 的单不进缺口（避免造 0 金额流水/分录） |
| 9 | 全出库单不重复补流水 | `diff=0, realized=10` 且有 `COST_REALIZED 10` → 不进 `missingRealizedFlows`（判据必须带 `diff≠0`） |
| 10 | 对方科目错 | 凭证 `借 5001 10`、单应记 −10 → `wrongCounterSubject={1,10}`、`gap=+10`；跑 `repair-vouchers` 后新增 `借 5002 10 / 贷 5001 10` 订正凭证、`counterSubjectFixed=1`、`gap=0`，**原凭证仍在** |
| 11 | 其他类型不影响 | 手工加一笔 `MANUAL_JE` 贷 5002 → 三个缺口全空、`identity=0`（该类型不进 `revalFlow` 也不进 `revalVoucherNetCr`） |

> 实际落地时用例整理成 13 例（编号见 `RevaluationRepairTest` 的 `@DisplayName`），上表是同义映射：
> 用例 3↔2、4/5↔8/9、6/7↔6/12/13、9↔10、10↔4/5/12、11↔1。另外 2.5 那条 `biz_id` 两跳由用例 11 守。

反向验证（四条，必须实红）：

1. `missingRealizedFlows` 判据去掉 `diff_amount ≠ 0`（只留 `realized ≠ 0`）→ 用例 9 红（把 33 张全出库单也算成缺 752.14）。
2. `repair-flows` 幂等判据从「按 `biz_id` 查 `COST_REALIZED`」改成「按金额判断」→ 用例 8 / 5 红。
3. `repair-vouchers` 不判「`biz_no` 已有含 5002 行凭证」→ 用例 7 第二次跑出第二张凭证，`gap` 变 −50。
4. `biz_id` 退回「直接取 `trans_id`」（不跳两层）→ 用例 11 红（`biz_id` 期望 `882003` 实际是重估流水 id），
   用例 8 的 `流水侧 12.5 + 9.5` 也变 12.5——真机症状就是「补了等于没补」。

## §6 真机验收判据（2026-12，全部可算）

补账前（M128 基线）：`balance −195.5087 / ideal 899.6766 / gap −835.3377 / coverageGap −259.8476 / blocking 835.3377 / clean false`

**第一步 补流水 955.1377**：

```text
revalFlow    = 6278.6106 + 955.1377 = 7233.7483
ideal        = 8000 − 7233.7483 − 821.7128 = −55.4611
gap          = 7233.7483 − 7113.9483 = +119.7970     ← 符号翻转，意味「凭证侧少」
contaminated = −195.5087 − (−55.4611) = −140.0476
Σitems       = 119.7970 + (−259.8476) = −140.0506      unexplained ≈ 0.003（舍入）
blocking     = 119.8000 → 仍拦
```

**第二步 补凭证 127.20 + 订正对方科目 7.40**：

```text
voucher      = 7113.9483 + 127.2000 − 7.4000 = 7233.7483   ← 与 flow 完全相等
balance      = −195.5087 − 127.2000 + 7.4000 = −315.3087   ← 5002 净贷增加 119.80
ideal        = −55.4611（不变，只由 flow 决定）
contaminated = −315.3087 − (−55.4611) = −259.8476 = coverageGap
gap          = 0.0000
unexplained  = −259.8476 − (−259.8476) = 0.0000
blocking     = 0.0000  <  0.01  →  clean = true  →  结转放行（不需要 force）
```

验收断言：
1. `reconcile` 补前：`missingRealizedFlows=71/955.1377`、`missingVouchers=7/127.2000`、
   `wrongCounterSubject=1/7.4000`、`gap=−835.3377`、`identity=0`；
2. `repair-flows` 返回 `repaired=71 / skipped=0`，第二次跑 `repaired=0 / skipped=71`；
3. `repair-vouchers` 返回 `missingRepaired=7 / counterSubjectFixed=1`，第二次全 `skipped`；
4. 补完 `preview.balanceBreakdown`：`clean=true`、`blockingAmount=0`、`gap` 项金额 0、
   `absorbedAmount` 仍 −259.8476、`contaminatedAmount=−259.8476`、`balance=−315.3087`；
5. `POST /variance-close` 不带 force 直接成功，`inv_cost_variance_close` 新增 1 张、`forced=false`；
6. 结转后 5002 归零（`|balance| < 0.01`），`1405`/`6401` 的变动可从结转明细逐批读取。

**实测（2026-12-31，全部逐分吻合）**

| 步骤 | 结果 |
|---|---|
| `repair-flows` | `repaired=71 / amount=955.1377 / skipped=0`；复跑 `repaired=0 / skipped=71` |
| `repair-vouchers` | `repaired=8 / amount=119.8 / skipped=327 / skippedZero=1`（5 张缺凭证 −6.8/20/24/34/48、`CA20261218-006` 订正 −7.4、2 张 3.2/4.8；`CA20261218-007` 0 金额跳过） |
| `reconcile` | `expected = flow = voucher = 7233.7483`、`flowResidual = voucherResidual = 0`、三缺口全 0、`identityHolds = true`、`repairable = false` |
| `preview.balanceBreakdown` | `balance −315.3087 / ideal −55.4611 / contaminated −259.8476 / unexplained 0 / blocking 0 / clean true`，`REVALUATION_VOUCHER_GAP` 归零、`SPLIT_ESTIMATE_DIFF −259.8476 ABSORBED` |
| 浏览器回归 | `e2e/m129-revaluation-repair.mjs` **27 断言全绿**（三数与接口逐一相等、「两侧已平」绿标、补账按钮自动隐藏、闸门 clean） |

**第 5/6 条补测（同日执行）**：`POST /variance-close`（`{"period":"2026-12"}`，不带 force）成功——
`CG202612-003`、`status=APPLIED`、`forced=false`、66 个批次（`stockAmount −236.8512 / realizedAmount −78.4575 /
totalAmount 315.3087`）、新增 66 张重估单与 145 行凭证（`借 5002 315.3106 / 贷 1405 236.8531 / 贷 6401 78.4575`），
5002 从 −315.3087 摊到 **−0.0019**（归零）。

**但这次结转同时暴露了写路径问题**：结完再查 `reconcile` 立刻报 `missingRealizedFlows = 13 张 / −18.5461`
（`CA20261231-001/003/004/025/029/035/038/040/053/055/056/057/058`）——`adjustOne` 仍然只写 `COST_ADJ`（在手那半），
「已实现」那半截永远没有流水载体。M129 补的是历史症状，病根在写路径，见 `docs/revaluation-writepath-design.md`（M130）。

## §7 风险

| 风险 | 处置 |
|---|---|
| 补流水/补凭证是**写账**操作，真机不可逆 | 两个动作都带幂等键 + 结果清单 + 「撤销 M129 补记」入口（按 `remark` 前缀定位）；真机执行前先 `pg_dump` 该两表 |
| `trans_time` 若用 `now()` 会把 955.13 落到 12-31，导致 12 月报表前后不一致 | 一律用重估单的 `voucher_date` / `created_time::date`，禁用 `now()`（坑 76 同族） |
| 9 张缺凭证单里有 1 张 `new − old = 0`（`CA20261218-007`），补凭证时会产生 0 金额分录 | 0 金额单直接跳过（坑 35 / 45），计入 `skipped` 并说明 |
| 补完 `balance` 从 −195.51 变 −315.31，别的报表（M126 三块）数字会变 | 预期变化，`progress-log` 里写清「补账后 5002 余额口径变了」；M126 的三块共用 `ideal`，会同步变 |
| `revalFlow` 增加后 `SPLIT_ESTIMATE_DIFF` 不变但 `contaminated` 变了 | `contaminated` 是派生量，不写死断言；测试断言用 `assertIdentity` 的恒等式 |
