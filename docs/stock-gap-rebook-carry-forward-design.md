# M133 缺口重记账的跨期落账：原期间已关账时记入当期

> 承接 M131（`stock-gap-rebook-design.md`）与 M132（`stock-gap-rebook-template-design.md`）。
> M131/M132 把「可修范围」补齐了，但漏了一条运维前提：**重记账的凭证日期取流水发生日，
> 而流水发生日所属期间一旦关账，`FinanceService.post` 会整单拒绝**。也就是「月底发现的漏账，
> 月初就再也修不了」。本文档补这个缺口。

## §1 起因：关账之后，历史缺口永久不可修

### 1.1 现状链路

`StockGapRebookService.rebookWithTemplate` 里：

```java
LocalDateTime occurred = part.stream().map(InvTransaction::getTransTime)...
req.setVoucherDate(occurred == null ? LocalDate.now() : occurred.toLocalDate());
```

这个口径本身是对的——补历史期间的账不能落到当期（坑 77 同源），否则当期损益凭空多出一笔。
但它与另一条硬规则正面冲突，`FinanceService.post` 第 156 行：

```java
if (!PERIOD_CLOSED_EXEMPT.contains(req.getBizType())) {
    periodService.requireOpen(voucherDate);   // 已关账 → 30006 PERIOD_CLOSED
}
```

重记账用的 biz_type（`PROD_ISSUE`/`PROD_RECEIPT`/`PUR_RET`/`INV_CHECK`…）**都不在豁免名单里**
（豁免名单只有期末结转那一类）。

### 1.2 实际会怎么撞上

真机 M131 那 10 张缺口就是**12 月底盘点时才发现的**，凭证日期是 12-21~12-31。
用户一旦按下「关账 2026-12」，这批单在界面上的按钮还在（`repairable=true`），点下去每张都返回

```
FAILED  期间 2026-12 已关账，不能记账或冲销该期间的凭证
```

用户唯一的出路是「反关账 2026-12 修完再关」——而反关账会连带作废后续期间的重估/结转，
为了补几百块的成本，动整个月的账，代价完全不成比例。

### 1.3 为什么不能靠「关账前先扫一遍」

关账清单里已经有 `STOCK_VOUCHER_GAP` 这一项（WARN 级），关账时会提示缺口张数。
但它是 **WARN**、可以 force 放行，而且**关账之后的业务才会产生新缺口**（比如 2027-01
补录一张 2026-12 的单据、或者别的模块回写历史流水）。靠「关账前扫一遍」挡不住全部。

## §2 口径（对标）

会计准则对「本期发现的前期漏记」有两条路：

| 做法 | 代表系统 | 代价 |
|---|---|---|
| 追溯重述（改历史期间报表） | 无主流系统默认这么做 | 历史报表全部重出，审计口径崩 |
| **计入本期**（重要性原则，不追溯） | 用友/金蝶的「调整期」、SAP 的**特殊期间 13** | 需要额外的期间机制 |

大厂的做法是开「第 13 期 / 调整期」：凭证日期落在特殊期间，报表按「第 13 期并入 12 月」
的口径合并。这在我们这套实现里代价太大——`fin_period` 是 `yyyy-MM` 字符串、报表按
`periodOf(voucherDate)` 分组、关账清单按期间查，加第 13 期要改的地方远不止一处。

**本项目的选择**：**不引入调整期**，改为「原期间已关账 → 凭证日期落到今天（当期），
备注写明原期间与原单据号」。理由：

- 当期损益带上这笔成本是**准则允许**的（前期漏记计入本期），且金额通常很小；
- 溯源靠 `remark` + `biz_no`（`原单号-REBOOK`，单号本身带年月与流水号），审计可查；
- 报表口径完全不变，不需要动任何报表/关账/结转代码。

## §3 设计

### D1 落账日期的判定

新增私有方法 `carriedDate(original, closedPeriods)`：

1. `original == null` → 返回 `LocalDate.now()`（M132 原行为）；
2. `periodOf(original)` 不在 `closedPeriods` 里 → **原样返回 original**（既有行为完全不变）；
3. 已在 `closedPeriods` 里 → 返回 `LocalDate.now()`；若 `periodOf(now)` **也在** `closedPeriods` 里
   （当期也关了，说明账期被整体冻结或误操作），抛 `PERIOD_CLOSED`，文案指路
   「原期间 X 与当期 Y 均已关账，请先反关账 Y 再重记账」。

### D2 已关期间集合一次取回，不在循环里逐单查

`FinPeriodService` 新增

```java
public Set<String> closedPeriods()   // status='CLOSED' 的 period 集合，一次查询
```

`rebook()` 入口取一次，随参数下传到 `rebookOne(row, closed)` → `rebookWithTemplate` / `rebookVoided`。
不在每个模板项里查一次 DB（生产族一张单出两张凭证，逐项查会翻倍）。

### D3 结果要能看见「这张是跨期的」

- `StockGapRebookResult.Item` 加两个字段：`carriedFrom`（原期间，如 `2026-12`）、`carriedTo`（落账期间）；
  两者都为 null 表示「按原日期落账」。
- `StockGapRebookResult` 加 `carriedForward` 计数（只算 `result=CREATED` 且 `carriedFrom != null` 的项）。
- `message` 追加一句：`其中 N 张因原期间已关账，记入当期 YYYY-MM`。

### D4 凭证备注必须写清来龙去脉

`req.setRemark(...)` 在原备注后追加：

```
；原期间 2026-12 已关账，跨期记入 2027-01（原单号 XXX）
```

`biz_no` 不变（仍是 `原单号-REBOOK`）——幂等键不能随年月漂移，否则重跑会产生第二张。

### D5 VOIDED 分支同样跨期

`rebookVoided` 的 `req.setVoucherDate(original.getVoucherDate())` 走同一个 `carriedDate`。
作废凭证的期间往往比缺凭证更早（作废发生在原期间），撞已关账的概率更高。

### D6 刻意不做

- 不自动反关账（反关账有审计留痕与下游牵连，必须人来决定）；
- 不改历史期间数据（宁可当期多一笔，也不动已出报表的月份）；
- 不引入第 13 期/调整期（见 §2）。

## §4 影响面（改动文件）

| 文件 | 改什么 |
|---|---|
| `yichen-erp-finance/.../service/FinPeriodService.java` | 新增 `closedPeriods()` |
| `yichen-erp-report/.../service/StockGapRebookService.java` | 注入 `FinPeriodService`；`rebook()` 取一次已关集合；`carriedDate()`；两处 `setVoucherDate` 改走它；备注追加跨期说明；`tally` 统计 `carriedForward` |
| `yichen-erp-report/.../dto/StockGapRebookResult.java` | `Item.carriedFrom/carriedTo`、`carriedForward` |
| `yichen-erp-admin/src/test/java/com/yichen/StockGapRebookCarryForwardTest.java` | 新建 4 例 |
| `yichen-erp-ui/src/views/report/InventoryCost.vue` | 结果条显示「跨期 N 张」 |
| `docs/progress-log.md`、`AGENTS.md` | 文档与踩坑 |

## §5 测试计划

新建 `StockGapRebookCarryForwardTest`（jdbc 造数，范式照 `StockGapRebookTemplateTest`）：

1. `closedPeriodCarriedToToday`：造 `2026-11` 的 `MES_ISSUE` 缺口流水 → 置 `fin_period` 2026-11 为 CLOSED
   → rebook → 断言：凭证 `voucher_date = 今天`、`remark` 含「2026-11」与「跨期」、
   `item.carriedFrom = 2026-11`、`carriedForward = 1`、`repaired = 1`；
2. `openPeriodKeepsOriginalDate`：同样的流水但 2026-11 未关 → 凭证日期 = 流水日、`carriedFrom = null`
   （锁死「未关账时行为不变」）；
3. `voidedInClosedPeriodCarriedToToday`：造一张 `2026-11` 的已作废凭证 + 对应流水 → 关 2026-11
   → rebook（VOIDED 分支）→ 断言新凭证日期 = 今天、`carriedForward = 1`；
4. `todayPeriodClosedRejected`：2026-11 与今天所在期间都置 CLOSED → rebook → 断言 `failed = 1` 且
   原因文案同时点出两个期间。

**反向验证**（必须实红）：把 `carriedDate` 临时改回「一律返回 original」→ 用例 1 与 3 应抛
`PERIOD_CLOSED` 而 `repaired = 0`、`failed = 1`。

## §6 真机验收判据

1. 造一张 `2026-11` 的缺口流水（`inv_transaction` 直插，`trans_time='2026-11-30 09:00'`），
   force 关账 2026-11（理由留痕）→ rebook → 凭证 `voucher_date` = 当天（2027-01-01）、
   `remark` 含「2026-11」、接口 `carriedForward = 1`；
2. 反关账 2026-11（reopen 理由留痕）→ 期间回 OPEN，`fin_period` 两列留痕（`reopen_reason`）；
3. 再造一张 `2027-01` 的缺口流水（期间未关）→ rebook → 凭证日期 = 流水日、`carriedForward = 0`
   （证明未关账时口径不变）；
4. 清理全部造数（凭证 + 分录 + 流水）→ 缺口台账 `gap`、`docCount`、`reconciled` 回到执行前。

## §7 风险

- **当期损益被历史成本污染**：金额通常很小（真机历史缺口合计数百元级），且 remark 留痕；
  若某次金额很大，正确做法是反关账改历史，而不是跨期——这一点写在结果 `message` 里提示用户自行判断。
- **关账状态查询多一次**：`closedPeriods()` 是 `fin_period` 全表（几十行）一次查询，可忽略。
- **跨期后 `-REBOOK` 单号仍带原单年月**：故意如此，它是溯源锚点。
