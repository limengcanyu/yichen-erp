# M83 往来对账单（AR / AP Statement）设计

> 目标读者：后续实现者。设计已自审，**决策 D1–D15 为定稿口径**，实现期若必须偏离，一律记到 §10.1。

## 1. 问题

财务侧现在能回答「这个客户一共欠我多少」（M50 账龄表），但**回答不了「这个客户凭什么欠我这些」**——而这正是中小企业月结时客户/供应商最常要的东西：

- 客户打来电话：「我这个月只该付 8,600，你们的账上是 9,200」，财务只能手工导三张表到 Excel 拼一份对账单，拼错一处客户就更不信账。
- 供应商催款时要「截至 11 月底我在你们这里的往来明细」，系统里没有出口。
- 现有账龄表按**未结清余额**汇总（`docs/ar-ap-aging-design.md`），天然不列「本期已结清的那几笔」，客户无法核对自己付过的钱去了哪。
- 明细账 `LedgerService` 是**科目维度**（1122 / 2202 汇总），一个科目下几十个客户混在一起，不能发给单个往来单位。

对标位置：SAP `F.31`（Customer Statement）/ `F.30`（Vendor Statement）、Oracle Receivables 的 Statement、用友/金蝶「往来对账单」、Odoo 的 `Partner Ledger`。它们的共同形状是**三段式**：期初余额 → 本期逐笔往来（含已结清）→ 期末余额，并附「期末未结清单」。

## 2. 目标与非目标

**做**：一个往来单位、一段期间，输出一份可自证的三段式对账单（期初 / 本期明细 / 期末），明细含「单据发生、金额冲减、核销、核销作废」四类事件与逐行滚动余额，并附期末未结明细（含逾期天数）。只读、页面可打印。

**不做**（明确边界，避免范围膨胀）：

- 不做邮件发送、不做服务端 PDF / Excel 导出（打印走浏览器 `window.print()`，与 SAP 的「输出到假脱机」压缩成一步；真要做导出属独立里程碑）。
- 不做多币种、不做按合同/项目/销售员分组、不做催款函分级与话术模板、不做电子签章。
- 不做批量出账单（一次一个往来单位，一份账单只能核对一个对象）。
- 不改账龄表、不改明细账、不改资负表任何取数。
- 不生成任何凭证（对账单是「陈述」，不是「记账」）。

## 3. 口径与决策

### D1 新建一张极小的流水表 `fin_arap_adjust`，只记「往来金额的后期冲减」

这是本设计唯一的新表，理由是**当前 `fin_receivable.amount` / `fin_payable.amount` 没有历史版本**：销售退货走 `ArapService.reduceReceivable`、采购退货走 `reducePayable`，两者都是**原地把原单金额改小**（`ar.setAmount(total − amount)`），不留任何痕迹。于是「9 月问我 6 月的期初余额」，系统只能拿今天的金额算——客户一退货，历史期初就变小、本期发生额也跟着消失。

**关键取舍：只补「冲减」这一类，不建全量往来台账。** 三类事件的可重建性不同：

| 事件 | 能否从既有表精确重建 | 处理 |
|---|---|---|
| 单据发生（应收/应付建单） | 能，`fin_receivable` / `fin_payable` 自带 `biz_date` + `amount` | 不记流水 |
| 核销（收款/付款） | 能，`fin_settlement` 自带 `settle_date`、`status`、`reversed_date`（坑 63 的时点重放） | 不记流水 |
| **金额冲减（退货）** | **不能**，原地改 `amount`、无常量痕迹 | **记流水** |

建全量台账（每笔发生与核销都落一行）虽然更「正统」，但它要求改十几个写入口、还要为历史数据做一次大回填；而**唯一的缺口就是「冲减」**，补这一处即可让恒等式与三段式精确。`AGENTS.md` 里已有一条同源判据（坑 78）：开账类数据先问「它是不是既有单据的未清项」，这里反过来——**只给「会被原地改掉」的字段补历史**。

### D2 历史遗留冲减不回填，改用「净额」口径并在页面写明

V79 之前发生的冲减没有任何记录，无法重建。真机实证：`fin_receivable` 里 `YS20261221-002` 原始 200、被销售退货 `XT20261222-001` 冲减 100，当前 `amount = 100`、`remark` 里留了「冲减 100」的自然语言——**结构化数据里查不出来**。

因此定：历史单据的「本期发生额」显示为**当前金额（净额）**，即那次退货「没在本期明细里单列一行」。这与 M50 账龄表 §10 承认的近似同源，但影响面更小（只影响「发生额与冲减额的分解」，不影响任何余额）。页面在该往来单位存在「无留痕冲减」时给一条提示，不假装精确。**不做历史回填迁移**：回填只能靠解析 `remark` 文本，猜错比不猜更坏。

**`approximateAdjust` 的判定口径**（写死，避免以后随意改）：该往来单位存在满足以下两个条件的单据 → `true`：① `remark` 含「冲减」（`reduceReceivable/reducePayable` 的固定文案）；② 该单没有任何 `fin_arap_adjust` 行。它只是**提示**，不影响任何数字，也不能据它反推金额。

> 实现期修正：终稿原本还写了第三条「`amount` < 按 adjust 流水倒推的原始额」。这条与 ② 自相矛盾——没有 adjust 行时「倒推的原始额」就是 `amount` 本身，永远不小于。按两条件实现（`ArapStatementService.hasUnrecordedAdjust`）。

### D3 三段式恒等式必须自平，且逐单成立

```
期末余额 = 期初余额 + 本期借方合计 − 本期贷方合计
本期借方合计 = 本期发生（BIZ） + 本期核销作废（REVERSE）
本期贷方合计 = 本期冲减（ADJUST） + 本期核销（SETTLE）
```

（上式为**应收**侧；应付侧左右互换——应付的「发生」在贷方。）

其中：

- `期初余额 = balanceAt(from − 1)`
- `balanceAt(t) = Σ_{biz_date ≤ t} (amountAt(t) − settledAt(t))`
- `amountAt(t) = 当前 amount + Σ_{adjust_date > t} adjust.amount`（**倒推**：t 之后发生的冲减，在 t 时还没发生）
- `settledAt(t) = Σ_{settle_date ≤ t AND (status ≠ 'REVERSED' OR COALESCE(reversed_date, updated_time::date) > t)} settlement.amount`

`diff = 期末余额 − balanceAt(to)`，**正常恒为 0**；不为 0 说明有一类调整没被记录、或核销时点算错——这是本报表最有价值的自证能力，页面必须显示而不是藏起来（与 M82 的「差异不抹平」同一原则，见坑 73）。

**为什么必须有 `REVERSE`（核销作废）这一类行，且过滤条件要写死**：作废是一个**发生在本期**的账面事件，它把上期的核销加回来。少了这一类行，「9 月收款、11 月作废」的客户查 11 月账单就会 `diff = 金额`（期初已扣、本期没加回）。反过来，两条过滤写松了就会双记：

| 行 | 过滤条件 | 含义 |
|---|---|---|
| `SETTLE` | `settle_date ∈ [from,to]` 且（未作废 或 `reversed_date > to`） | 本期真实收到的款 |
| `REVERSE` | `reversed_date ∈ [from,to]` **且 `settle_date < from`** | 本期作废的、**上期就已入账**的核销 |

「本期收、本期作废」两行都不出（净影响为 0，与事实一致）；「上期收、本期作废」只出 `REVERSE` 借方。`reversed_date` 为 NULL 的老作废行一律回退 `updated_time::date`（V58 已回填，双保险，坑 63）。

### D4 方向与符号：冲减单独成行，永不出现负数金额

应收侧：**借方 = 应收增加**（销售出库、期初应收、票据拒付重建、核销作废加回），**贷方 = 应收减少**（核销收款、退货冲减）。
应付侧镜像：借方 = 应付减少（付款核销、退货冲减），贷方 = 应付增加（采购入库、期初应付、核销作废加回）。

所有金额列一律正数，方向由「列」表达（借方列 / 贷方列），**不靠正负号**——客户看到 `-100` 会怀疑系统出错（坑 60 的同源原则：0 与负数不要顺着业务链传下去）。

### D5 明细行四类事件，合并按日期升序，带滚动余额

| `kind` | 来源 | 应收侧 | 应付侧 |
|---|---|---|---|
| `BIZ` | 本期新增的应收/应付单 | 借方 `originalAmount(id)`（原始开单额，见 D5 注） | 贷方 |
| `ADJUST` | 本期 `fin_arap_adjust`（退货冲减） | 贷方 `amount` | 借方 |
| `SETTLE` | 本期 `fin_settlement`（收款/付款核销） | 贷方 `amount` | 借方 |
| `REVERSE` | 本期作废的、上期已入账的核销（D3） | 借方 `amount` | 贷方 |

**期初未结的单据不在明细里重列**，只体现在「期初余额」一行——否则客户会以为那是本期的账。它们的逐笔构成放在「期末未结清单」里（D7）。

同日事件的呈现顺序固定为 `BIZ → ADJUST → SETTLE → REVERSE`。

**BIZ 行金额取「原始开单金额」，不取「开单当天的时点余额」**（实现期修正，原稿写的是后者）：如果开单当天就退货，当天的净额已经扣掉那笔冲减，拿它当发生额会让「冲减那一行被净额吃掉」——6 月开单 200、当天退货 100，6 月账单会显示「发生 100」而看不到那笔冲减；取原始额后显示成「发生 200 + 冲减 100」。跨期退货则显示成「6 月发生 200、9 月冲减 100」。两种都自洽，且与「期初/期末是时点值」不冲突（时点值仍按 `amountAt` 算）。

### D6 期初/期末取「上一日 / 期末日」的时点值，不用今天的值

`from − 1` 与 `to` 各算一次时点余额，中间的差额必须由本期四类事件解释。这条与 M50/M82 一致：**任何历史时点数字都不许用当前状态冒充**。

### D7 附「期末未结清单」，含逾期天数与账龄分档

客户最关心的不是「我欠多少」，是「我欠的是哪几笔、哪笔逾期了」。清单列 `to` 时点未结的单据：单号、业务日期、到期日、原金额、已核销、未结、逾期天数、分档（0-30 / 31-60 / 61-90 / 90+，边界含上界，与 `AgeBucket` 一致，坑 62-⑤）。

### D8 往来单位必填且必须存在

一份账单只能对应一个对象。`partnerId` 缺失 → `10001 请指定往来单位`；查不到（已软删或跨租户）→ `10004 往来单位不存在`。名称/联系人/地址一律回填，查不到时只显示 id 与「名称已删除」，不 500（与账龄表同款）。

### D9 抬头信息扩展走 SPI 的**默认方法**，不动既有 record

`PartnerRef` 只有 `code/name/creditDays`，而 `base_customer` / `base_supplier` 有 `contact/phone/email/address` 四列。**不修改 `PartnerRef`**（加字段会动构造签名，牵连账龄表、M55 期初、M47 信用三处），改为在 `PartnerDirectory` 上加一个默认实现的新方法：

```java
default PartnerProfile profile(String type, Long id) { return null; }
```

新 record `PartnerProfile(Long id, String code, String name, String contact, String phone, String email, String address, Integer creditDays)`。`base` 侧 `PartnerDirectoryImpl` 覆盖它。拿不到实现时抬头只显示编码与名称（对账单仍可打印）。

### D10 只读，零写动作，零凭证

页面没有任何按钮会改数据（打印除外）。差异修正仍在应收/应付与核销页面。

### D11 期间约束：必填、`from ≤ to ≤ 今天`、跨度 ≤ 1 年

默认 `from` = 当月 1 日、`to` = 今天。非法输入一律 `10001` 并给具体文案（照 M82 的做法，别只写「参数错误」）：`请指定对账期间（起止日期必填）` / `起始日期不能晚于截止日期` / `截止日不能晚于今天` / `对账期间不能超过一年`。

### D12 上限保护：明细 ≤ 3000 行、未结清单 ≤ 2000 行，截断回 `truncated`

超限截断并显式标记，**合计仍按全量算**（合计是「他到底欠多少」，不能因为截断而变小——与 M40 的「过滤只影响展示、汇总一律全量」同向，与 M82 指标卡相反，二者都是刻意的）。

### D13 权限：新增一个只读权限码 `fin:arap-statement`

新页面必须新增菜单（坑 49 三处同批：`sys_permission` 行 + `router` + 手写侧栏 `menus`）。权限码作 MENU 挂 `fin:manage` 下，path `/finance/arap-statement`。不复用 `report:analysis`——那会让「谁能看经营分析」与「谁能发对账单」绑在一起。

### D14 打印走浏览器，不做服务端导出

页面提供「打印」按钮，`window.print()` + 专用打印样式（隐藏侧栏/工具栏、A4 纵向、表头重复、页脚页码）。**不做**服务端 PDF/Excel：一旦做导出就要维护字体、分页、模板版本，收益远小于「浏览器另存为 PDF」（用户要 PDF 自己另存即可）。

### D15 与账龄表的交叉护栏

同一往来单位、`asOf = to` 时，本报表的 `endBalance` 必须等于账龄表 `detail(type, partnerId, to)` 的 `Σ outstanding`（T12 锁死）。两者口径同源但实现独立，能互相抓漏。

## 4. 数据模型（迁移 V79）

```sql
CREATE TABLE fin_arap_adjust (
  id                BIGINT PRIMARY KEY,          -- 雪花
  tenant_id         BIGINT NOT NULL,
  doc_no            VARCHAR(32),                 -- 恒 NULL：仅为 BaseEntity 列对齐（坑 145），流水不设单号
  arap_type         VARCHAR(16)  NOT NULL,       -- RECEIVABLE / PAYABLE
  target_id         BIGINT       NOT NULL,       -- fin_receivable.id / fin_payable.id
  target_biz_type   VARCHAR(40)  NOT NULL,       -- 冗余：来源业务类型
  target_biz_no     VARCHAR(32),
  partner_id        BIGINT       NOT NULL,
  amount            NUMERIC(18,4) NOT NULL,      -- 正数 = 减少额
  adjust_date       DATE          NOT NULL,      -- 冲减发生日（= 退货单业务日期）
  biz_type          VARCHAR(40)  NOT NULL,       -- SALES_RETURN / PURCHASE_RETURN
  biz_id            BIGINT,
  biz_no            VARCHAR(32),
  remark            VARCHAR(500),
  version           INTEGER      NOT NULL DEFAULT 0,
  created_by        BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by        BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted           BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_fin_arap_adjust_target  ON fin_arap_adjust (arap_type, target_id) WHERE deleted = FALSE;
CREATE INDEX idx_fin_arap_adjust_partner ON fin_arap_adjust (tenant_id, arap_type, partner_id, adjust_date);
ALTER TABLE fin_arap_adjust ADD CONSTRAINT ck_fin_arap_adjust_amount CHECK (amount > 0);
```

**幂等键**：`uk_fin_arap_adjust_biz (tenant_id, arap_type, biz_type, biz_id, target_id) WHERE deleted = FALSE`。含 `target_id` 是因为一张退货单可能同时冲减多张原单（M43 的按原单分组逻辑），只按 `biz_id` 建唯一会被第二张原单撞上。迁移版本 **V79**。

## 5. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/finance/arap-statement` | 一份对账单：`type`(RECEIVABLE/PAYABLE)、`partnerId`、`from`、`to` |
| GET | `/api/v1/finance/arap-statement/partners` | 往来单位下拉：`type`、`keyword`、返回 `id/code/name`（走 `PartnerDirectory.search` + `load`，≤50 条） |

### 5.1 `ArapStatementView`

```
type, partner{id,code,name,contact,phone,email,address,creditDays},
from, to, generatedAt,
beginBalance,
increaseSide,          // DEBIT（应收）/ CREDIT（应付）——页面列头文字由它决定
periodIncrease, periodIncreaseBiz, periodIncreaseReverse,
periodDecrease, periodDecreaseAdjust, periodDecreaseSettle,
endBalance, diff,
lines[]      // 明细，按日期升序
openItems[]  // 期末未结清单
openTotal, overdueAmount, overdueCount, oldestOverdueDays, maxBucket,
truncated, approximateAdjust   // 是否存在「无留痕冲减」（D2）
```

字段口径（**实现期修正为中性口径**）：初稿用的是 `periodDebit / periodCreditTotal / periodCreditAdjust / periodCreditSettle`，在应付侧自相矛盾——应付的「冲减」和「核销」都在**借方**，两个「贷方子项」无处安放。改成不偏向任何一侧的成对口径：

- `increaseSide`：应收是 `DEBIT`、应付是 `CREDIT`，只用于决定页面列头文字（「借方 增加 / 贷方 减少」或镜像）。
- `periodIncrease = periodIncreaseBiz + periodIncreaseReverse`（本期让欠款**变大**的两类：新开单、核销作废）
- `periodDecrease = periodDecreaseAdjust + periodDecreaseSettle`（本期让欠款**变小**的两类：退货冲减、收款核销）
- 明细行仍用真实的 `debit` / `credit` 两列（凭证口径，不跟着方向走），列头文字由 `increaseSide` 决定。

`endBalance` 必须等于 `openTotal`（余额就是未结之和，T12 锁）。

### 5.2 `StatementLineView`

```
seq, date, kind(BIZ/ADJUST/SETTLE/REVERSE), bizType, bizTypeName, docNo, bizNo,
dueDate, debit, credit, balance, remark, method
```

**`bizTypeName` 由后端给**（取自 `VoucherBizType` 这一份单一来源，M74-D14 已建），前端**不再写第二份字典**——坑 61 的原样复发点。前端 `utils/voucher.ts` 的 `bizTypeLabel` 只作兜底（接口字段为空时才用）。

### 5.3 `StatementOpenItemView`

```
docNo, bizType, bizDate, dueDate, amount, settled, outstanding, overdueDays, bucket
```

## 6. 算法

```
lines = []
// 1) 本期发生（同日冲减不重复计：严格大于）
for 单 in {biz_date ∈ [from,to]}:
    originalAmount = amount + Σ{该单全部 adjust.amount}   // 原始开单额，不看日期（见 D5 注）
    应收 → 借 += originalAmount ; 应付 → 贷 += originalAmount ; lines += BIZ
// 2) 本期冲减
for adj in {adjust_date ∈ [from,to]}:
    应收 → 贷 += adj.amount ; 应付 → 借 += adj.amount ; lines += ADJUST
// 3) 本期核销（当时没被作废）
for s in {settle_date ∈ [from,to] AND (status <> 'REVERSED' OR COALESCE(reversed_date, updated_time::date) > to)}:
    应收 → 贷 += s.amount ; 应付 → 借 += s.amount ; lines += SETTLE
// 4) 本期作废的、上期就已入账的核销（把上期扣掉的加回来）
for s in {COALESCE(reversed_date, updated_time::date) ∈ [from,to] AND settle_date < from}:
    应收 → 借 += s.amount ; 应付 → 贷 += s.amount ; lines += REVERSE
// 5) 排序 + 滚动余额
sort by (date, kind 权重 BIZ<ADJUST<SETTLE<REVERSE, id) ; balance 从 beginBalance 起逐行加减
// 6) 期末与护栏
endBalance = beginBalance + 借合计 − 贷合计
diff = endBalance − balanceAt(to)
```

`balanceAt(t)` 见 D3。`balanceAt` 的实现与 `AgingService.loadSettledMap` 同构（单表取行 → 核销流水聚合 → 内存做差），**不复用 AgingService 的私有方法**：那个方法返回的是 `outstanding`（只留 > 0），而这里需要「含 0 与负」的全量余额才能算准期初；共用会让一处改动同时改两个口径（坑 54 的教训：同一字段两种口径必须分开算）。

**截断时的滚动余额**（D12）：`lines` 超 3000 行时截断并置 `truncated=true`，**`endBalance` 仍按全量算**——此时最后一行的 `balance` 不再等于 `endBalance`，页面在截断时把 `余额` 列标注为「截至本行」并给显式提示，不假装完整。

### 6.1 写入侧改动（2 个写入口 + 1 条不变式，均在 finance 内部）

1. `ArapService.reduceReceivable(...)`：`updateById` 成功后追加一行 `fin_arap_adjust`（`arap_type=RECEIVABLE`、`adjust_date` = 退货单业务日期、`biz_type/biz_id/biz_no` = 退货单、`amount` = 本次冲减额、`target_*` = 原单、`partner_id` = 原单客户）。**同一事务**，失败一起回滚。
2. `ArapService.reducePayable(...)`：镜像（`arap_type=PAYABLE`）。
3. **不变式**：`fin_receivable.amount` / `fin_payable.amount` 的语义不变（仍是「当前净额」），既有读取方（账龄、信用敞口、资负表、开票额度）**一行都不用改**；新表只写不读于它们。

**本次不修的既有缺口（明确记录，避免误以为已修）**：`reduceReceivable` 的「先查 amount 再 updateById」在并发下可能两次都通过校验（坑 52：`updateById` 更新 0 行不抛异常），会多冲一次。这是 M44 的既有行为，M83 只保证「每次实际发生的冲减都被记下来」，不改变并发语义；真要修得给原单加分布式锁或条件更新，属独立任务。

## 7. 边界与错误码

| 场景 | 码 | 文案 |
|---|---|---|
| 缺 `partnerId` | 10001 | 请指定往来单位 |
| `type` 非 RECEIVABLE/PAYABLE | 10001 | 对账类型只支持 RECEIVABLE / PAYABLE |
| 缺 `from` / `to` | 10001 | 请指定对账期间（起止日期必填） |
| `from > to` | 10001 | 起始日期不能晚于截止日期 |
| `to > 今天` | 10001 | 截止日不能晚于今天 |
| 跨度 > 366 天 | 10001 | 对账期间不能超过一年 |
| 往来单位不存在 | 10004 | 往来单位不存在或已删除 |

## 8. 测试用例（`ArapStatementTest`，18 例）

| # | 用例 | 断言要点 |
|---|---|---|
| T1 | 单张单本期发生、无核销 | begin=0、periodIncrease=A、end=A、diff=0、lines=1 |
| T2 | 期初来自上期 | `from` 月初、上一月有未结单 → begin=A 且明细里**不出现**该单 |
| T3 | 本期核销 | 贷方=S、end=A−S、`SETTLE` 行含 method |
| T4 | 全额核销后余额 0，单据仍出现在「本期明细」里 | end=0、lines 含 BIZ+SETTLE 两行 |
| T5 | **跨期冲减**（6 月单、9 月退货，查 6 月） | 6 月账单 BIZ 行 = 原额（`originalAmount`），begin / end 也是原额；查 9 月才出现 `ADJUST` 行；两次 `diff=0`（D1 + D3 的核心场景） |
| T6 | 同期冲减 | 借方 A、贷方 X、end=A−X、两行 |
| T7 | 无留痕冲减（直接改 amount 不写 adjust） | `diff=0` 但 `approximateAdjust=true`（D2 的诚实标注） |
| T8 | **本期收、本期作废** | `SETTLE` 与 `REVERSE` 两行都不出（净 0），`end = begin`、`diff = 0` |
| T9 | **上期收、本期作废** | 只出一行 `REVERSE` 借方 S，`end = begin + S`、`diff = 0`；`reversed_date` 为 NULL 的老行按 `updated_time::date` 判 |
| T10 | 应付镜像 | `type=PAYABLE`，付款核销在借方、核销作废在贷方 |
| T11 | 未结清单 | 两张未结单 → `openItems` 2 行、`openTotal` = Σ outstanding、逾期天数正确 |
| T12 | **与账龄表交叉护栏** | `openTotal == Σ(aging.detail(to).outstanding)`，且 `endBalance == openTotal` |
| T13 | 分档边界 | 30/31/90/91 天落 0-30/31-60/61-90/90+ |
| T14 | 期间校验 | 缺 from/to、from>to、to>今天、跨度 367 天全 10001 |
| T15 | 类型与单位校验 | `type=XXX` 10001、缺 partnerId 10001、不存在的 partnerId 10004 |
| T16 | 已软删的单据不进账单 | 逻辑删除一行后 end 相应变小、`diff=0` |
| T17 | 排序与滚动余额 | 同日四类事件按 `BIZ→ADJUST→SETTLE→REVERSE`，`balance` 末行 == `endBalance` |
| T18 | 上限截断 | 插 3001 行 → `truncated=true`、`endBalance` 仍是全量、`diff=0` |

## 9. 前端

`views/finance/ArapStatement.vue`：

1. 工具栏：类型（应收/应付）+ 往来单位远程搜索下拉（`arap-statement/partners?keyword=`）+ 期间（`el-date-picker` 范围，默认本月）+ 「查询」+ 「打印」。
2. 抬头区（打印时保留）：单位名称、编码、联系人、电话、地址、账期；期间、制单时间。
3. 汇总条（4 张卡）：期初余额 / 本期增加 / 本期减少（子项「冲减 x / 核销 y」）/ 期末余额（子项「差异 x ｜ 逾期 y（n 笔）」）。卡名按 `increaseSide` 落成「增加/减少」而不是「借/贷」，两种业务共用一套模板。`diff ≠ 0` 时期末卡数字转红并出红色告警条点名「有一类调整未留痕或在期外发生」；`approximateAdjust` 时出黄色提示（D2）。
4. 明细表：日期 / 类型（单据发生·金额冲减·核销·核销作废）/ 单据类型（用 `ensureBizTypes()` 字典，坑 61 单一来源）/ 单号 / 业务单号 / 到期日 / 借方 / 贷方 / 余额 / 摘要。
5. 期末未结清单表：单号 / 业务日期 / 到期日 / 原金额 / 已核销 / 未结 / 逾期天数 / 分档。
6. 打印样式：`@media print` 隐藏 `.aside` / `.header` / `.page-header` / `.toolbar` / 分页，`.print-table` 显示边框、`thead` 逐页重复、行不拆开。
   **坑**：侧栏在 `views/layout/Index.vue` 里，页面 scoped 样式管不到它——打印规则必须写在全局样式（`styles/print.css`，在 `main.ts` 里排在 `theme.css` 之后引入）。写进页面 scoped 样式会「预览里依然有侧栏」。另注意侧栏的真实类名是 `.aside` 不是 `.side-menu`（后者是侧栏内部的 `el-menu`）。

## 10. 交付记录（开发完成后补）

（待补，含 §10.1 实现偏差）

## 10. 交付记录

**M83 已全部交付（2026-12-25）。**

### 10.1 实现期偏差（设计稿 → 实现，三处，已回改上文）

| # | 设计稿原写法 | 实现 | 为什么改 |
|---|---|---|---|
| 1 | `approximateAdjust` 三条件（含「`amount` < 按 adjust 倒推的原始额」） | 两条件（`remark` 含「冲减」+ 该单无 adjust 行） | 第三条与第二条自相矛盾：没有 adjust 行时「倒推的原始额」就是 `amount`，永远不小于。见 §D2 补注 |
| 2 | `periodDebit / periodCreditTotal / periodCreditAdjust / periodCreditSettle` | `increaseSide` + `periodIncrease(Biz/Reverse)` + `periodDecrease(Adjust/Settle)` | 应付侧的「冲减」和「核销」都在借方，原字段的「贷方子项」在应付侧无处安放。见 §5.1 |
| 3 | BIZ 行取 `amountAt(biz_date)`（开单当天时点余额） | `originalAmount(id)` = `amount` + 该单全部 adjust | 同日退货时当天余额已是净额，会把「冲减」那一行吃掉。见 §D5 注 |

### 10.2 文件清单

**新增（11 个源码 + 1 个迁移 + 1 个测试 + 2 个前端/样式）**

- `yichen-erp-admin/src/main/resources/db/migration/V79__arap_statement.sql` — 建 `fin_arap_adjust` + 4 条注释 + CHECK + 3 索引 + 权限种子（动态取号，坑 48/56）
- `yichen-erp-finance/.../entity/FinArapAdjust.java`、`mapper/FinArapAdjustMapper.java`
- `yichen-erp-finance/.../dto/ArapAdjustSource.java`（record）、`ArapStatementView.java`、`StatementLineView.java`、`StatementOpenItemView.java`
- `yichen-erp-finance/.../service/ArapStatementService.java`（约 540 行）、`controller/ArapStatementController.java`
- `yichen-erp-common/.../spi/PartnerProfile.java`（record）
- `yichen-erp-admin/src/test/java/com/yichen/ArapStatementTest.java`（19 例 T1–T19）
- `yichen-erp-ui/src/views/finance/ArapStatement.vue`、`yichen-erp-ui/src/styles/print.css`
- `e2e/m83-arap-statement.mjs`（48 项断言）

**修改（10 个）**

- `yichen-erp-common/.../spi/PartnerDirectory.java`（+`default PartnerProfile profile(type,id)`）
- `yichen-erp-base/.../support/PartnerDirectoryImpl.java`（+ 覆盖 `profile`）
- `yichen-erp-finance/.../service/ArapService.java`（+`FinArapAdjustMapper`、两个 reduce 方法各加 5 参重载、+`appendAdjust`）
- `yichen-erp-sales/.../service/SalesReturnService.java`、`yichen-erp-purchase/.../service/PurchaseReturnService.java`（退货入口传 `ArapAdjustSource`）
- `yichen-erp-ui/src/main.ts`（引入 `print.css`）、`src/api/finance.ts`、`src/router/index.ts`、`src/views/layout/Index.vue`（路由 + 侧栏菜单，坑 49 的三处齐全）
- `AGENTS.md`、`docs/progress-log.md`、`e2e/README.md`

### 10.3 验收证据

**单测**：`ArapStatementTest` 19 例全绿；受影响的 6 个老测试类（`ArapAgingTest` 13 / `SalesReturnTest` 17 / `PurchaseReturnTest` 16 / `SettlementReversalTest` 10 / `CreditLimitTest` 15 / `OpeningArapTest` 14）共 85 例全绿。

**真机（客户 `CUST-001 华东贸易有限公司`，12-01 ~ 12-25）**

| 项 | 值 |
|---|---|
| 期初 / 本期增加 / 本期减少 / 期末 | 0 / 650（发生 650）/ 500（冲减 0、核销 500）/ 150 |
| 恒等式 `diff` | 0 |
| 未结 `openTotal` | 150（2 张单）、逾期 100（1 笔，最老 70 天） |
| `approximateAdjust` | true（`YS20261221-002` 是 V79 前被冲减的净额单，页面黄条如实提示） |
| 明细 | 6 行 = 4 张出库单 + 2 笔收款核销 |

**时点验证**：查 12-01 ~ 12-24 得期末 650、减少 0、明细 4 行（12-25 的两笔收款还没发生）——证明期初/期末是时点值，不是今天的值。

**交叉核对**：`/reports/aging/detail?asOf=2026-12-25` 未结合计 150、2 行，与 `openTotal` 相等（D15 护栏真机成立）。

**应付侧**：供应商「端到端供应商」12 月账单明细 22 行、未结 7 张、`diff=0`、`increaseSide=CREDIT`、列头镜像为「借方 减少 / 贷方 增加」。

**浏览器回归**：`e2e/m83-arap-statement.mjs` 48 OK / 0 FAIL，页面无 pageerror / console.error / 接口非 0 码；覆盖侧栏入口、空态、抬头、4 张汇总卡、净额提示、明细 6 行、小计一致、未结清单、时点切换、类型切换、期间校验、账龄交叉、打印样式（`@media print` 下侧栏与工具栏隐藏、正文容器仍有高度）。

### 10.4 已知缺口（本次明确不修）

1. **V79 之前的历史冲减不回填**：靠 `approximateAdjust` 如实提示（D2）。
2. **`reduceReceivable/reducePayable` 的并发窗口**（坑 52）：先查 `amount` 再 `updateById`，并发下可能多冲一次。M83 只保证「每次实际发生的冲减都被记下来」，不改并发语义。
3. **不生成任何凭证**：对账单是读模型（D10）。
