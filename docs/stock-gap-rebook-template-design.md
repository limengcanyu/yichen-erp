# M132 缺口重记账：按流水类型拆凭证 + 模板补全

> 承接 M131（`docs/stock-gap-rebook-design.md`）。M131 只为「真机那 10 张」登记了 3 个模板，
> 其余族一律 `repairable=false`。本文档处理 M131 遗留的三个真缺陷，并把可修范围补到「科目摆法唯一确定」的全部族。

## §1 起因：M131 的模板留了三个真缺陷

### 1.1 缺陷 A：生产族的模板一次也命中不了

`StockGapRebookService.MISSING_TEMPLATES` 的键是**凭证 biz_type**（`PROD_RECEIPT` / `PURCHASE_RECEIVE` / `SALES_DELIVERY`），
而 `VoucherGapService` 构造行时写的是

```java
row.setBizType(inv != null ? inv.bizType : gl.bizType);   // 有流水就取流水侧
```

流水侧的生产族 biz_type 是 `MES_WORK_ORDER` / `MES_ISSUE`，凭证侧才是 `PROD_RECEIPT` / `PROD_ISSUE`。
于是「完工入库缺凭证」这一行拿到的 `bizType = MES_WORK_ORDER` → `hasTemplate(...) = false` → **永久不可修**，
界面上连按钮都不给。M131 的 `PROD_RECEIPT` 条目是一条**从未生效过的死条目**（真机当时 10 张里没有生产族，所以没暴露）。

真正的稳定标识是 `row.getFamily()`（`VoucherBizFamily.familyOf` 归族后的族名），台账本来就算了这一列。

### 1.2 缺陷 B：生产族本来就「一行含两种业务」

同一个工单在台账里聚成**一行**：`invAmount = Σ MES_OUT（领料，−） + Σ MES_IN（完工，+）`。
一张工单缺凭证时要补的是**两张**凭证：

- 领料出库 → 借 `5001` 生产成本 / 贷 `1405` 库存商品
- 完工入库 → 借 `1405` / 贷 `5001`

两行一对的模板结构无论如何都摆不出来：只写一边，另一边的净额就永远对不平。

### 1.3 缺陷 C：盘点/修正的方向由净额符号定，固定方向会把盘亏记成盘盈

`StockAdjustVoucherPoster` 的口径（M42）是「一张盘点单出两张分录，方向由**净额**决定」：
盘盈 → 借 `1405` / 贷 `6602`；盘亏 → 借 `6602` / 贷 `1405`。
M131 的模板是「借方科目 / 贷方科目」写死，遇到盘亏就记反——真机 `INV_CHECK` 有 `CHECK_OUT` 2 笔、`MANUAL_ADJUST` 有 `OTHER_OUT` 3 笔，
补账时必然踩到。

## §2 口径（对标）

SAP / 用友 / 金蝶 对「一张工单的成本」都落**两笔独立业务**：发料（借生产成本、贷存货）与完工入库（借存货、贷生产成本），
各自有单据号与凭证，不合并成一张「净额凭证」。本设计照此把生产族拆成两张凭证，而不是拼一张 4 行凭证——
4 行凭证的 `biz_type` 只能填一个值，明细账上会分不清这笔是领料还是完工。

盘点盈亏（`INV_CHECK`）在主流产品里同样是**一张单一张凭证按净额**，不按「盘盈行 / 盘亏行」各出一张，本设计保持一致。

## §3 设计

### D1 模板键：族 + 流水类型

模板表结构从 `Map<String, String[2]>` 改为

```text
Map<族, List<Template>>
Template = { transTypes: Set<String>, voucherBizType: String, mode: FIXED | NET_BY_SIGN,
             debitSubject, creditSubject }
```

- 匹配顺序：先按 `row.getFamily()` 命中族，再按该单**实际流水类型集合**匹配模板项
- 该单的流水类型集合必须与某个模板项的 `transTypes` **完全一致**才算出「可修」；
  多一种未登记的流水类型就拒绝（宁可人核，不要漏摊那一段）
- `FIXED`：借 `debitSubject` / 贷 `creditSubject`，金额 = 该（组）流水金额绝对值
- `NET_BY_SIGN`：按该单净额符号定方向——`≥0` 借 `debitSubject` 贷 `creditSubject`，`<0` 反过来

### D2 生产族拆两张凭证

| 流水类型 | 生成凭证 `biz_type` | 分录 | 金额 |
|---|---|---|---|
| `MES_OUT`（领料） | `PROD_ISSUE` | 借 `5001` / 贷 `1405` | `abs(Σ该单 MES_OUT)` |
| `MES_IN`（完工） | `PROD_RECEIPT` | 借 `1405` / 贷 `5001` | `abs(Σ该单 MES_IN)` |

`biz_id` 都用工单 id。两族在 `uk_fin_voucher_biz (tenant, biz_type, biz_id)` 上是两个槽位，不会相互挡；
台账 `glAmount` 按族累加，两张都能算进这张工单。

**金额为 0 的那一段不出凭证**（坑 45/60）：只有 `MES_IN` 没有 `MES_OUT` 的工单只出一张。

### D3 盘点/修正按净额一张（`NET_BY_SIGN`）

| 族 | 流水类型 | 凭证 `biz_type` | 正净额 | 负净额 |
|---|---|---|---|---|
| `INV_CHECK` | `CHECK_IN` + `CHECK_OUT` | `INV_CHECK` | 借 `1405` / 贷 `6602` | 借 `6602` / 贷 `1405` |
| `NO_DOC`（手工修正） | `OTHER_IN` + `OTHER_OUT` | `MANUAL_ADJUST` | 同 | 同 |

手工修正族在台账里 `bizNo` 为空（`KEYED_BY_DOC=false` 按族汇总），已被 `isRepairable` 的「没有业务单号」挡掉，
模板登记只为让覆盖矩阵完整、文档可查，**不要**因此放开可修。

### D4 幂等：一张单可能对应多张凭证

- 重记账凭证的 `biz_no` 仍是 `原单号 + "-REBOOK"`，**幂等按 `(biz_type, biz_id)` 判**（一张单出两张时由 `biz_type` 区分，见 §8.1 为什么不能把类型拼进单号）
- 重出前按 `(biz_type, biz_id)` 查是否已存在（`MISSING` 分支）/ 按 `biz_no` 查（`VOIDED` 分支），存在则 `SKIPPED`
- `VOIDED` 分支不变：仍照抄原 VOID 凭证（M131 腾坑方案），不受本设计影响。**但查重必须按 `biz_no`**：原 VOID 凭证此刻还占着 `(biz_type, biz_id)`，按 id 查会把它当成「已重记账」而永久跳过

### D5 明确不登记的族（并给出原因文案）

| 族 | 为什么不登记 |
|---|---|
| `SALES_RETURN` | 真机凭证是**四行**：借 `1405`/贷 `6401`（成本回冲）+ 借 `1122`/贷 `6001`（收入冲减）。两行模板会漏收入侧，补出来的凭证看着平、实际少记一半 |
| `PURCHASE_SUBCONTRACT_RECEIPT` | **三行**：借 `1405` / 贷 `1408` + 贷 `2202`，且金额要按「组件成本 / 加工费」拆分，流水侧拿不到这个拆分比例 |
| `COST_ADJUST` | 方向由 `diff` 符号定，且与 `COST_REALIZED` 成对；重估凭证另有专门补账入口（M129 `repair-vouchers`），不该走这里 |
| `STOCK_OPENING` | 期初库存另有 `STOCK_OPENING` 单据入口，不走缺口重记账 |

原因文案直接进 `whyNotRepairable`，界面上能看到「为什么这张不能修」，而不是笼统的「不支持」。

### D6 台账 `repairable` 判据

`fillRepairable` 需要知道每张单的流水类型集合，改为一句话批量查：

```sql
SELECT biz_type, biz_id, trans_type, COUNT(*) FROM inv_transaction
WHERE deleted = FALSE AND biz_id IS NOT NULL GROUP BY biz_type, biz_id, trans_type
```

组装 `Map<(bizType, bizId), Set<transType>>` 后在内存里与模板表匹配（一次台账几百行，成本可忽略）。
判据：状态属 `MISSING` / `VOIDED` + 有单号 + 金额非 0 + （`VOIDED` 不挑族 / `MISSING` 组合已登记）。

## §4 覆盖矩阵（登记 8 族 / 12 种流水组合）

| 族 | 流水类型 | 凭证 `biz_type` | 分录 | 模式 |
|---|---|---|---|---|
| `PURCHASE_RECEIVE` | `PUR_IN` | `PURCHASE_RECEIVE` | 借 `1405` / 贷 `2202` | FIXED |
| `PURCHASE_RETURN` | `PUR_RET` | `PURCHASE_RETURN` | 借 `2202` / 贷 `1405` | FIXED |
| `SALES_DELIVERY` | `SALE_OUT` | `SALES_DELIVERY` | 借 `6401` / 贷 `1405` | FIXED |
| `PRODUCTION` | `MES_OUT` | `PROD_ISSUE` | 借 `5001` / 贷 `1405` | FIXED |
| `PRODUCTION` | `MES_IN` | `PROD_RECEIPT` | 借 `1405` / 贷 `5001` | FIXED |
| `PURCHASE_SUBCONTRACT_ISSUE` | `SUBCON_OUT` | 同名 | 借 `1408` / 贷 `1405` | FIXED |
| `PURCHASE_SUBCONTRACT_RETURN` | `SUBCON_RET` | 同名 | 借 `1405` / 贷 `1408` | FIXED |
| `INV_CHECK` | `CHECK_IN`+`CHECK_OUT` | `INV_CHECK` | 借 `1405` / 贷 `6602` | NET_BY_SIGN |
| `NO_DOC` | `OTHER_IN`+`OTHER_OUT` | `MANUAL_ADJUST` | 同 `INV_CHECK` | NET_BY_SIGN |

（`MES_IN` 只有材料分项时 ERP 侧会拆 5001/5002 两段，重记账拿不到分项，统一落 `5001`——
与 M86 之前的历史 65 笔同口径，不假装能拆。）

## §5 测试（`StockGapRebookTemplateTest`，jdbc 造数）

1. `prodIssueSplitVoucher` —— 工单只有 `MES_OUT` 缺凭证 → 出 1 张 `PROD_ISSUE`，借 `5001` / 贷 `1405`，金额 = 领料合计
2. `prodReceiptSplitVoucher` —— 工单只有 `MES_IN` → 出 1 张 `PROD_RECEIPT`，借 `1405` / 贷 `5001`
3. `prodMixedCreatesTwoVouchers` —— 同一工单既有领料又有完工 → **两张**凭证、各自金额正确、台账 `glAmount` 等于两者之和
4. `prodZeroPartSkipped` —— 完工金额为 0 → 只出领料一张（0 金额不调 `post`）
5. `purchaseReturnDirection` —— `PUR_RET` → 借 `2202` / 贷 `1405`
6. `invCheckLossBySign` —— `CHECK_OUT` 净额为负 → 借 `6602` / 贷 `1405`（第一版固定方向会记成盘盈）
7. `subconIssueAndReturn` —— `SUBCON_OUT` 借 `1408`/贷 `1405`；`SUBCON_RET` 借 `1405`/贷 `1408`
8. `salesReturnNotRepairable` / `subconReceiptNotRepairable` —— 两个多行族 `repairable=false`，点名时回具体原因
9. `unregisteredTransTypeRejected` —— 同一族出现未登记流水类型 → 不可修（不静默漏摊）

反向验证（至少三条，必须实红）：
- ① 模板键改回 `row.getBizType()` → 用例 1/2/3 全红（`PROD_*` 永不命中）
- ② 生产族仍按「两行一张」→ 用例 3 红（单据级对不平）
- ③ `INV_CHECK` 改成 `FIXED` → 用例 6 红（盘亏记成盘盈）

## §6 验收判据（真机）

```text
① voucher-gap（asOf=2026-12-31）：repairable 由「只 3 族」放宽到覆盖矩阵里的族，逐行抽 3 张核对原因文案
② 造 1 张只有领料流水的工单（jdbc）→ rebook 出 1 张 PROD_ISSUE，借 5001/贷 1405
③ 造 1 张领料+完工混合工单 → 出 2 张（PROD_ISSUE + PROD_RECEIPT），台账该行 glAmount = 两者之和、status 转 MATCHED
④ 造 1 张 CHECK_OUT 盘亏单 → 出 1 张 INV_CHECK，借 6602/贷 1405（方向不能反）
⑤ 复跑全部 SKIPPED（幂等键含凭证 biz_type）
⑥ 清理：以上造数单据与其凭证、流水全部删除，真机账回到执行前（δ gap = 0）
```

## §7 风险

| 风险 | 处置 |
|---|---|
| 拆两张凭证让「一张工单一张凭证」的旧认知失效 | 口径与 SAP/用友一致（发料、完工各自成账）；明细账 biz_type 中文名已能区分「生产领料 / 生产完工」 |
| 模板登记错一个科目就是第二笔错账 | 每个模板都照既有 poster 的分录抄（`PurchaseReceiveService` / `SalesDeliveryService` / `ProductionVoucherPoster` / `StockAdjustVoucherPoster` / `SubcontractService`），并在本文档 §4 留出处；不凭直觉写 |
| 净额方向耗尽符号边界（净额为 0） | 净额 0 → 不出凭证（`SKIPPED_ZERO`），与坑 45 同口径 |
| 同一工单两种流水金额一正一负相抵为 0 | 按类型分组各自判断，不看单据净额；两组都为 0 才整体跳过 |

## §8 落地修正：三条设计在真机上推翻的地方

### 8.1 `biz_no` 只有 32 字符，幂等键不能拼凭证类型

D4 原文把幂等键定成 `原单号 + "-REBOOK-" + 凭证biz_type`（例 `MO20261220-001-REBOOK-PROD_RECEIPT`）。**跑真机第一张就全失败**：

```text
ERROR: value too long for type character varying(32)
（4 张凭证 0 成功 / 4 失败，接口没报错、只是每张都 FAILED）
```

`fin_voucher.biz_no` 是 `VARCHAR(32)`（`V11__finance_voucher.sql`），而 `PURCHASE_SUBCONTRACT_ISSUE` 这一个类型名就有 27 个字符，加上单号必然溢出（`M132-SC-1` = 9 + `-REBOOK-` = 8 + 27 = 44）。

落地方案：`biz_no` 保持 `原单号 + "-REBOOK"`（M131 的短号），**幂等改按 `(biz_type, biz_id)`**——这本来就是 `uk_fin_voucher_biz` 的口径，一张单要出两张（领料/完工）本来就靠 `biz_type` 区分，`biz_no` 不必再重复一次。同时在 `rebookBizNo()` 里加了 `BIZ_NO_MAX = 32` 的截断保护（正常单号不会触发）。

**判据：凡是「把业务名拼进单号/编码」的方案，先把目标列的列宽查出来**；`biz_no`、`doc_no` 这类字段在多张表里都是 32 字符，是这类设计的硬边界。

### 8.2 `FIXED` 模板不许按净额符号翻转

D2 写的是「两种模式都会在净额为负时翻转，因为负净额只可能来自红冲」。真机实证这句是错的：**出库类流水（`PUR_RET` / `SALE_OUT` / `SUBCON_OUT` / `CHECK_OUT`）的净额天然为负**（`quantity` 记负数），于是模板里写死的方向被翻了一次又一次：

| 模板 | 期望 | 翻转后（错） |
|---|---|---|
| `PURCHASE_RETURN`：借 `2202` / 贷 `1405` | 借 2202 | **借 1405 / 贷 2202** |
| `SALES_DELIVERY`：借 `6401` / 贷 `1405` | 借 6401 | **借 1405 / 贷 6401** |

修法：`flip = mode == NET_BY_SIGN && signed.signum() < 0`。`FIXED` 的模板**已经把业务方向写死**（退货的「借应付」本身就是出库的语义），金额取 `|净额|` 即可；符号只对 `NET_BY_SIGN`（盘点/修正）有意义。

### 8.3 净额符号按 `quantity` 判，与台账 `SIGNED_AMOUNT` 同源

第一版用 `TransTypeScope.CONSUME_TYPES` 集合判「这条流水是出库」，而台账 SQL 用的是 `CASE WHEN t.quantity > 0 THEN cost ELSE -cost END`。两套规则在真机上恰好一致（出库都记负数量），但**只要有一条流水数量记正，就会出现「台账 −120、重记账 +120」**——补出来的凭证金额与缺口对不上。

修法：`signedNet()` 改成按 `quantity.signum()` 判，把 `OUT_TYPES` 常量删掉。**判据同坑 44：符号只能有一个来源**，同一个符号在 SQL 和 Java 里各写一份，早晚会分叉。

### 8.4 真机验收（2027-01-01）六条判据的实测

| # | 判据 | 实测 |
|---|---|---|
| ① | 台账 `repairable` 覆盖矩阵里的族 | 造 3 单：`M132V-WO-1`（`MES_ISSUE`，family=PRODUCTION）、`M132V-WO-2`（`MES_WORK_ORDER`）、`M132V-CHK-1`（`INV_CHECK`）→ **三行全部 `repairable=true`**（M131 时代生产族必为 false）；`M132V-SR-1`（`SALES_RETURN`）为 `false`，点名重记账回「销售退货凭证是四行（成本回冲 + 收入冲减），两行模板会漏收入侧」 |
| ② | 只有领料 → 1 张 `PROD_ISSUE`，借 `5001` / 贷 `1405` | `PZ20270101-011`：借 5001 300 / 贷 1405 300 |
| ③ | 领料 + 完工 → 2 张，台账转 `MATCHED` | `PZ20270101-012`（`PROD_ISSUE` 借 5001 300）+ `PZ20270101-013`（`PROD_RECEIPT` 借 1405 500）；补完这三行从缺口消失 |
| ④ | 盘亏 `CHECK_OUT` → 借 `6602` / 贷 `1405` | `PZ20270101-014`：借 6602 120 / 贷 1405 120（方向没反） |
| ⑤ | 复跑全部 `SKIPPED` | `repaired 0 / skipped 3 / failed 0`（这三张已平，台账不再列为缺口；文案「截止日台账里没有这张单」） |
| ⑥ | 清理后账回到执行前 | 删 4 张凭证 + 8 行分录 + 5 条流水 → `docCount 220`、`gap 0.0001`、`reconciled=true`，与执行前逐字一致 |

接口整体返回 `repaired 4 / skipped 1 / failed 0 / repairedAmount 1220.0`（300 + 300 + 500 + 120）。

### 8.5 测试口径的两处落定

- `StockGapRebookTemplateTest` 9 例、jdbc 造数（直接插 `inv_transaction`，出库类 `quantity` 记负，与 `InventoryService.decrease` 同形）
- 三条反向验证实红：① 模板键改回 `row.getBizType()` → 生产族 4 例红；② 生产族只取第一个模板 → 用例 3/4 红；③ `INV_CHECK` 改 `FIXED` → 用例 6 红（借 1405 而非 6602）
- `StockGapRebookTest`（M131 的 7 例）同步改：单号断言去掉类型后缀、用例 4 从「盘点族不可修」改为「盘盈可修（借 1405 / 贷 6602）」
