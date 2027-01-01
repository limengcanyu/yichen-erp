# M131 存货缺口单据收口：业务凭证禁止裸冲销 + 存量 10 张重记账

> 目标：把「账实差 777.00」从「只能看、不能修」变成「有守卫、能修」，并让这个缺陷不再新长。
> 前置：M129（重估两侧补账）、M130（重估写路径补齐）已交付；2026-12 结转 `CG202612-004` APPLIED，5002 仅剩 0.0019 尾差。

## §1 起因：一次关账前检查把「唯一实质账错」摊到桌面上

M130 收尾后跑 `GET /api/v1/finance/periods/2026-12/checks`，结果：

```text
blockCount 0 / warnCount 3 / canClose true / needForce true
- UNREVIEWED_DOC              WARN  69 张（采购 39 / 销售 25 / 库存 5）  → 业务还没审完，正常
- STOCK_VOUCHER_GAP           WARN  10 张 / -777.00（作废 7 / 缺凭证 3） → 账实差，实质错账
- IMPAIRMENT_NOT_PROVISIONED  WARN  1 项 / 72940.1787（存货未计提跌价准备）→ 业务判断
```

后两项里，只有 `STOCK_VOUCHER_GAP` 是「系统本可以不出这个错」的一类。它的 10 张逐单形态：

| 单据 | 类型 | 状态 | 库存流水 | 凭证 | 差额 |
|---|---|---|---|---|---|
| RK20261205-005 | 采购入库 | APPROVED | 在 | **无** | −315.00 |
| RK20261205-006 | 采购入库 | APPROVED | 在 | **无** | −210.00 |
| SD20261205-001 | 销售出库 | APPROVED | 在 | **无** | +262.50 |
| RK20261205-007 / -008、RK20261206-002、RK20261214-001 / -007 / -009 / -010 | 采购入库 7 张 | APPROVED | 在（各 7 件 73.50） | **VOID** | 各 −73.50 |

合计 `−315 − 210 + 262.5 − 73.5 × 7 = −777.00`，与检查项一分不差。

## §2 根因：`voidVoucher` 只改状态，不管业务侧载体

`FinanceService.voidVoucher`（第 218 行起）做三件事：`POSTED → VOID`、拦已关账期间、`updateById`。它**不检查这张凭证背后有没有业务单据、库存流水、往来余额**，也不提供「反做」入口。

于是「冲掉一张采购入库凭证」这个动作在账上等价于「这批货从来没进来过」，而库里那 7 件还在、单据还是 APPROVED —— 账实差 73.50 × 7，静默产生。

真机痕迹也对得上：这 7 张 VOID 凭证的 `created_time == updated_time`（同一秒被冲销），说明是「出完凭证立刻冲掉」，不是「业务反做后再冲销」。而 `uk_fin_voucher_biz` 是 `(tenant_id, biz_type, biz_id)` **不过滤 status**，所以 VOID 的凭证仍占着坑，同一单据想重出凭证会被唯一索引直接挡住 —— 这正是这 7 张长期「只能看不能修」的技术原因。

3 张 MISSING 是另一条路：库存流水在、凭证一条都没有（早期出凭证失败或被删），同样卡在「没有补记入口」。

## §3 关键判断

1. **处置动作是「重出凭证」，不是「回滚库存」**：这 10 张的单据都是 APPROVED、货确实在库（7 件 73.50 的采购入库是真实业务），错的是总账少了这一笔。回滚库存等于把对的东西改错。
2. **不能「复活」原 VOID 凭证**：直接 `VOID → POSTED` 会抹掉作废这个审计事实，而且 `void_voucher` 没有留作废人/原因（真机 `updated_time` 都没动），复活后没人说得清它为什么曾经是 VOID。规范做法是**新出一张重申凭证**，原 VOID 保留。
3. **新凭证必须绕开 `uk_fin_voucher_biz`**：沿用 M129 订正凭证的做法——`bizId = -原凭证id`（MISSING 类用 `-首条流水id`），`bizNo = 原单号 + "-REBOOK"`，同时避开 `uk_fin_voucher_doc_no`。
4. **根因守卫比补账更重要**（M130 的教训）：只补这 10 张，下次有人再调 `voidVoucher` 又长一批。所以 D1 必须同批上线。

## §4 设计

### D1 业务凭证禁止裸冲销（根因守卫）

`FinanceService.voidVoucher` 增加前置检查：`biz_type` 属于**业务族白名单**时抛 `30002`，消息点名「请走单据作废/反做入口」。

- 白名单取「凭证背后有业务载体的族」：`PURCHASE_RECEIVE`、`SALES_DELIVERY`、`MES_IN` / `MES_ISSUE` 及生产收支各类型、`STOCK_ADJ`、`TRANSFER`、`COST_ADJUST`、`PROD_RECEIPT`、`PROD_SPLIT_FIX`、`OVERHEAD_ALLOC`
- 允许直接冲销的只剩：手工凭证（没有 biz 单号）、`PERIOD_CLOSING`（已有豁免，反结转要用）、年结类
- 判据用**「有没有业务载体」**而不是「是不是自动凭证」：将来新增自动族如果也带载体，必须加进白名单——所以这条要在 `VoucherBizType` 里做成常量集合，新增族时顺手加一行

> 这条会改变现有行为：任何绕过单据直接冲业务凭证的用法会被拒。先 grep 现有调用点确认没有生产路径依赖它（测试里如果有，按新语义改造成「先作废单据」）。

### D2 存量 10 张重记账（`POST /api/v1/finance/stock-gap/rebook`）

- 权限沿用 `fin:period`（避开坑 49 的三处改动）
- 请求：`{"asOf":"2026-12-31","docNos":["RK20261205-005",...]}`（`docNos` 空 = 全量可修项）
- 逐单处置：
  - **VOIDED**：读原 VOID 凭证的 `fin_voucher_line`，**逐行照抄**（科目、借/贷、摘要、辅助核算）到新凭证 —— 不必重写「族 → 科目」映射，原凭证本来就是对的
  - **MISSING**：没有原凭证可抄，按**流水侧金额与方向**走该族既有 poster/记账入口重出（采购入库 `借 1405 / 贷 2202`，销售出库 `借 6401 / 贷 1405`）
- 幂等：已存在 `biz_no = 原单号 + '-REBOOK'` 的凭证 → `SKIPPED`；`|invAmount| = 0` → `skippedZeroAmount` 单独计数（坑 45）
- 不动：库存流水、单据状态、原 VOID 凭证，一律不改

### D3 缺口台账带上「可修」标记

`VoucherGapRow` 增 `repairable`（`MISSING` / `VOIDED` 且 `|diff| > 0` 为 true，`AMOUNT_DIFF` / `ORPHAN` / `UNKEYED` 一律 false）与 `rebookedDocNo`（已重记账时给新凭证号）。理由：「金额对不上」「凭证没有流水」这两类是**业务数据本身有问题**，重记账修不了，界面上不能给按钮。

### D4 前端（`views/report/InventoryCost.vue` 缺口台账栏）

- 可修行加「重记账」单行按钮，栏顶加「一键重记账 N 张」
- 结果用 `el-alert` 展示「重记 X 张 / 跳过 Y 张 / 0 金额 Z 张」，不弹 `ElMessage`（与本页现有风格一致）
- 重记账后自动重拉缺口与估值

### D5 不做

- 不做「回滚库存」类处置（见 §3-1）
- 不做 `AMOUNT_DIFF` 的自动调账（金额本身要人去核）
- 不为这 10 张单独写迁移或改历史凭证状态

## §5 测试（`StockGapRebookTest`，jdbc 造数）

1. `voidedVoucherRepostedByCopy` —— VOID 凭证 → 重记账后新凭证行数/科目/借贷与原凭证逐行相同，原 VOID 凭证仍在
2. `missingVoucherPostedByFamily` —— 采购入库无凭证 → 新凭证 `借 1405 / 贷 2202`，金额 = 流水金额
3. `salesOutboundDirectionCorrect` —— 销售出库（`diff` 为正）→ `借 6401 / 贷 1405`，方向不能翻（坑 44）
4. `idempotentSecondRunSkips` —— 复跑全部 `SKIPPED`，凭证数不变
5. `zeroAmountSkipped` —— 0 金额单据进 `skippedZeroAmount`，不调 `post`
6. `amountDiffNotRepairable` —— `AMOUNT_DIFF` 行 `repairable=false`，请求里点名它返回 `SKIPPED` + 原因
7. `businessVoucherVoidRejected` —— D1 守卫：`PURCHASE_RECEIVE` 凭证调 `voidVoucher` 抛 `30002`；手工凭证仍可冲销

反向验证（至少三条，必须实红）：
- ① 把 D1 白名单清空 → 用例 7 红
- ② 新凭证 `bizId` 改回 `+原凭证id` → 撞唯一索引，用例 1/2 报错
- ③ VOIDED 分支改成「按族模板重算」而不是照抄 → 用例 1 断言（行级科目/金额）红

## §6 验收判据（2026-12 真机）

```text
① rebook 前：STOCK_VOUCHER_GAP = 10 张 / −777.00（作废 7 / 缺凭证 3）
② rebook 后：repaired 10 / −777.00，复跑 10 SKIPPED
③ voucher-gap（asOf=2026-12-31）只剩 MATCHED，MISSING/VOIDED 双清零
④ checks：warnCount 从 3 → 2（STOCK_VOUCHER_GAP 转 passed），blockCount 仍 0，canClose 仍 true
⑤ 1405 余额增加 777.00（借方补足），且估值表 `variance` 同步收敛 777.00
⑥ D1 守卫：真机调 voidVoucher 冲一张采购入库凭证 → 30002 明确拒绝
```

## §7 风险

| 风险 | 处置 |
|---|---|
| D1 守卫挡住正常运维动作（比如测试清理） | 白名单按「有业务载体」判，手工凭证/结转仍可冲；被挡时消息里写明替代入口 |
| 照抄 VOID 凭证把当年的错误金额也抄进来 | 这 7 张原凭证金额与流水一分不差（73.50 = 7 × 10.5），照抄即正确；测试用例 1 逐行断言 |
| 新凭证让 `1405` 与估值表再次不平 | ⑤ 是硬判据，不平就不收工；两处口径都是「流水金额」，理应同步收敛 |
| 这 10 张是造数期单据 | 与 M129 的 71 张同性质（当时也照补），补的是真实账务痕迹；执行前 `pg_dump` 四表 |
