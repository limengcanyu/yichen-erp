# M130 重估写路径补齐「已实现流水」：别让每次结转都新造一批缺口

> 承接 M129（`docs/revaluation-repair-design.md`）。M129 把历史上 71 张 955.1377 的漏记补齐，
> 但**写路径没改**——2026-12 这次真跑结转后，`reconcile` 立刻又报出 13 张 −18.5461。
> 本文只谈「怎么让新产生的重估不再制造缺口」。

## §1 起因：补完历史 3 分钟，写一次结转又冒出 13 张

M129 验收时 `repair-flows` 补了 71 张、`reconcile` 三列全 7233.7483、三缺口全 0、闸门 `clean=true`。
随后真跑 `POST /variance-close`（`{"period":"2026-12"}`，不带 force，成功，`CG202612-003`、66 个批次、
`forced=false`），5002 从 −315.3087 摊到 −0.0019（归零）。

**紧接着再查 `reconcile`**：

```text
docCount 402      （336 + 结转新造的 66）
expected 6918.4377 / flow 6936.9838 / voucher 6918.4377
flowResidual 0 / voucherResidual 0 / identityHolds true
missingRealizedFlows = 13 张 / −18.5461      ← 新造出来的
repairable = true
```

这 13 张全部是本次结转生成的 `CA20261231-001/003/004/025/029/035/038/040/053/055/056/057/058`，
形态与 M129 修的那 71 张一模一样：`diff_amount ≠ 0`、`realized_diff_amount ≠ 0`（和 −18.5461 相等）。
也就是说：**M129 补的是症状，病根在 `InvCostAdjustService.adjustOne` 的写路径上，每跑一次结转就再长一批**。

## §2 真机证据：凭证记了全额，流水只记了在库那半

以 `CA20261231-001` 为例（`diff −4.4128`、`realized −1.8912`）：

| 侧 | 金额 | 载体 |
|---|---|---|
| 单据应记 | −6.3040 | `diff_amount + realized_diff_amount` |
| 凭证 5002 净贷 | **−6.3040** | `借 1405 4.4128 / 借 6401 1.8912 / 贷 5002 6.3040`——全额，正确 |
| 流水 | **−4.4128** | 只有一笔 `COST_ADJ`（`InventoryService.adjustCost` 只写在手那部分），`biz_no` = 工单号 |

13 张逐张同形。所以缺口不是「凭证多记」，而是**「已实现」那半截在流水侧根本没有载体**：

```text
adjustOne()
  ├─ InventoryService.adjustCost(...)  → 写 COST_ADJ = 在手差额         ← 只有这半截
  ├─ entity.realizedDiffAmount = 已销差额                              ← 只写在单据字段上
  └─ postCostAdjust(diff, realizedDiff)  → 凭证 5002 = diff + realized  ← 全额
```

对照 `adjustFullyRealized()`（批次已全部出库）：它写 `COST_REALIZED = 全额`，所以没有缺口。
两条写路径的差别就是这半截。

**这也解释了历史 71 张从哪来**：不是数据被改过，是历次结转/重估每次产出若干张，累积成 71 张。

## §3 关键判断

1. **要改的是写路径，不是再补一次了事**：M129 的 `repair-flows` 留着做历史数据兜底，但不能当日常手段——
   「每结一次账就手工补一批」不叫修好。
2. **补流水不能顺手把 `effectiveAdjustments` 的补丁留着**：那个方法现在靠
   「`trans_id` 非空 + `realized_diff_amount ≠ 0` → 额外把 realized 加进生效差额」来救
   `adjustOne` 少写的那半截（M87 反做只回 967.39 / 缺口 114.16 的成因）。一旦流水里有了这半截，
   这个补丁就会**双算**。所以两者必须同批改，且顺序固定（见 §4 D4）。
3. **不改 `adjustCost`，不改凭证口径**：凭证本来就是对的（全额进 5002，1405/6401 按在库/已销拆），
   唯一缺的是流水侧那一条 `COST_REALIZED`。

## §4 设计

### D1 `adjustOne` 增写一条 `COST_REALIZED`

```text
realizedDiff.signum() != 0 时：
  INSERT inv_transaction
    trans_type = COST_REALIZED
    biz_type   = MES_WORK_ORDER
    biz_id     = inbound.getId()        ← 完工入库流水 id（闸门 SQL 就认这个，见 AGENTS 坑 228）
    biz_no     = 本单重估单号 docNo      ← M129 对照按 biz_no = 重估单号判「已实现流水是否存在」
    quantity = 0, balance_qty = 0
    cost_amount = realizedDiff
    trans_time  = voucherDate（单据日期，禁 now()——坑 77 同源）
```

金额 0（`realizedQty == 0` 或差额为 0）不写，只留 `COST_ADJ`（坑 45：0 金额不落流水）。

### D2 `entity.transId` 语义不变

仍然是「本单那笔 `COST_ADJ` 流水 id」。补的 `COST_REALIZED` 通过 `biz_no = docNo` 与单据关联，
不再借 `trans_id`（M87 就是借它做补丁才埋了双算隐患）。

### D3 `effectiveAdjustments` 去掉 realized 补丁

删掉「查 `trans_id` 非空且 `realized_diff_amount ≠ 0` 的单据、把 realized 加到 `flowToInbound` 那一条」
那一段，改成**只按流水汇总**（`COST_ADJ` + `COST_REALIZED` 按 `biz_id` 分组）。此后
「这条入库流水已生效多少差额」= 它上面所有重估流水之和，单一来源，不再两处拼。

### D4 上线顺序（硬要求，照 AGENTS 坑 47 的教训）

```text
① 先发 D1（写路径开始补流水）        —— 新单从此两侧一致
② 立刻对存量跑一次 POST …/repair-flows —— 把 13 张 −18.5461 补上（M129 的端点直接可用）
③ 再发 D3（去掉补丁）                —— 此时流水已全，去掉补丁不会让「生效差额」变小
```

顺序颠倒（先删补丁、后补流水）会让 13 张的「已生效差额」凭空少 18.5461，
下一次结转就会把这 18.55 再摊一遍——这正是坑 47「白名单先于补账」的翻版。

### D5 不做

- 不改 `adjustFullyRealized`（它已经是对的，改它会把 33 张历史净额弄成双算）。
- 不回改历史 66 张结转单、不动凭证。
- 不在 `adjustCost` 里加参数（它是通用的台账调整入口，不该知道「已实现」这个概念）。

## §5 测试

新增用例进 `CostRealizedFlowTest`（该文件本来就是守「两种写路径的流水形状」的）：

| # | 用例 | 期望 |
|---|---|---|
| 1 | 部分出库重估（在手 7 / 已销 3） | 落两笔流水：`COST_ADJ = 在手差额`、`COST_REALIZED = 已销差额`；两者 `biz_id` 都等于入库流水 id |
| 2 | 两张流水的 `biz_no` | `COST_ADJ` 是工单号（现状不变）、`COST_REALIZED` 是重估单号（M129 对照认这个） |
| 3 | 全部在库（`realizedQty = 0`） | 只有一笔 `COST_ADJ`，不写 0 金额的 `COST_REALIZED` |
| 4 | 全部出库 | 走 `adjustFullyRealized`，仍只有一笔 `COST_REALIZED = 全额`（不能变成两笔） |
| 5 | 写路径自洽 | 单据应记 = Σ流水 = 凭证 5002 净额（三列相等，直接对 M129 的 `reconcile` 口径） |
| 6 | `effectiveAdjustments` 单一来源 | 部分出库单重估后，「已生效差额」= `diff + realized`；去掉 D3 的补丁后仍等于该值（防双算） |
| 7 | 反做结转不缺口 | 结转 → 反做 → 5002 回到结转前、各批目标成本恢复（守 M87 那条「反做只回 967.39」不再复发） |

反向验证（三条，必须实红）：

1. 删掉 D1 的 `COST_REALIZED` 插入 → 用例 1 / 5 红（流水比凭证少 `realized`，正是真机 −18.5461）。
2. D1 保留、D3 补丁也保留 → 用例 6 红（生效差额 = `diff + 2×realized`，双算）。
3. `biz_id` 写成 `entity.getTransId()`（不跳两层）→ 用例 5 红（`reconcile` 的 flow 侧取不到）。

## §6 验收判据（2026-12 真机）

改完后：

```text
① 存量 13 张补齐：repair-flows → repaired 13 / −18.5461（复跑全 skip）
② reconcile：three columns 相等、三缺口全 0、repairable=false
③ 造一次新的部分出库重估（或对某张全在库单再重估一次）→ 新单在 reconcile 里不进缺口
④ preview 闸门：REVALUATION_VOUCHER_GAP 仍 0；5002 当前 −0.0019 不动（本次不改历史）
```

> 注意：5002 已摊平（−0.0019），因此 `balanceBreakdown` 会显示「无余额可结转」那一类状态，
> 这与 M130 无关，不必为了验 ④ 去反做结转。要验反做就单独跑 `POST …/variance-close/rollback`
> 再结回来（会再产生 66 张重估单，同样受 D1 保护）。

### §6.1 2026-12-31 实测（全达成）

| 判据 | 实测 |
|---|---|
| ① 存量 13 张补齐 | `repair-flows` → `repaired 13 / −18.5461`，`skipped 71`，`failed 0` |
| ② reconcile 三列相等 | `402 / 6918.4377 / 6918.4377 / 6918.4377`，`flowResidual 0 / voucherResidual 0 / identityHolds true`，三缺口全 0，`repairable false` |
| ③ 新写入不再长缺口 | `rollback`（`CG202612-003` → `REVERSED`）后**用含 D1 的 jar** 重跑 `close` → `CG202612-004 APPLIED`、66 批、`stockAmount −236.8512 / realizedAmount −78.4575 / totalAmount 315.3087`；`reconcile` 单量 402 → **534**、三列仍全 **6918.4377**、三缺口仍 **0**、`repairable false` |
| ④ preview 闸门 | `balance 0.0019`（结转后剩厘级尾差）、`status APPLIED`、`candidateCount 66`、`totalAmount 0` |

③ 是本次的核心判据：**同一套结转跑两遍（反做 + 重结），第二轮 66 张单全部自带 `COST_REALIZED`，缺口不再从 0 长出来**。
备份：`/tmp/m130-backup.sql`（补账前四表 937 KB）、`/tmp/m130-postrepair.sql`（补账后四表 942 KB）。

## §7 风险

| 风险 | 处置 |
|---|---|
| 补流水后 5002 的「已实现」被记两次（凭证已含 + 流水也含） | 不会：流水不产生凭证，只作为台账/对照的载体；`postCostAdjust` 的金额一行不改 |
| `effectiveAdjustments` 改动影响反做结转的还原额 | 用例 6 / 7 锁死；真机反做前后 5002 与各批目标成本要逐分对得上再收工 |
| 历史 13 张在 D3 之后才补上 | §4 D4 的顺序硬要求；补账前先 `pg_dump` 四表 |
| 结转一次生成 66 张单，其中 13 张带 realized | 正是本次要消灭的来源；改完后新造的 66 张应全部不进缺口 |
