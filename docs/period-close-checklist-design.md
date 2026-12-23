# 关账前检查清单（Period Close Checklist）— 设计

> 里程碑 **M58**。零新表（`fin_period` 加 4 列）、零新菜单、零新权限码。
> 对标：SAP `OB52` + `F.16`/`FAGL_CLOSE`（关账前检查与例外放行）、Oracle EBS **Period Close Exceptions** 报表、
> 用友/金蝶「月末结账检查项」、Odoo `account.move` 未过账检查。
> 共同点：**不是一个人肉清单，而是一张「能不能关」的表**；拦得住的是「账做错了」，拦不住的是「知道有例外，签字放行」。

---

## 1. 现状

`FinPeriodService.close(period, remark)`（`yichen-erp-finance`）目前只有一条前置校验：

```java
List<String> unbalanced = periodMapper.selectUnbalancedDocNos(period);   // 借贷不平衡的已记账凭证
```

其余该在关账时看到的东西，全都散在**别的页面、靠人记得去看**：

| 该看的 | 现在在哪 | 谁记得去看 |
|---|---|---|
| 借贷不平的凭证 | 关账时已有 | — |
| 本期还有草稿凭证（没过账） | 凭证列表筛 `DRAFT` | 财务自己 |
| 本期有未审核的业务单据（PO/SO/出入库…） | 各业务列表筛状态 | 业务员/财务 |
| 库存有「应记未记」的流水 | 存货成本页 `unbookedAmount` | 会计 |
| 出现了未登记记账口径的流水类型 | 记账范围自检（M56 `unknownTypes`） | 没人会主动点 |
| 单据级缺口：批次凭证被作废、单据没回滚 | 记账范围自检 · 按单据（M57 `VOIDED`） | 没人会主动点 |
| 期初库存金额 ≠ 期初凭证存货科目金额 | 库存期初单页面的对账条 | 开账那一次 |

## 2. 后果（不是理论问题，是本项目的真实链路）

1. **关账是单向闸门，闸门后面没有安检**。M32 上线关账时只拦「借贷不平」，而借贷不平在 `FinanceService.post` 就被拒了 —— 这条校验在生产上**永远不会触发**，等于关账目前**没有任何检查**。
2. **反关账的成本极高**：`reopen` 只允许回退最近一个已关期间，更早的要依次反关；如果该年度已年结，还得先反年结（`requireYearNotClosed`）。**关账前少看一眼，事后要拆三层**。
3. **M56/M57 刚建好的体检能力没有出口**：两个接口都做好了、数据也对（未登记 0、缺口 −896.2 归因到 15 张单），但它们挂在「存货成本」页的一个抽屉里，**关账的人不打开那个页面**。体检做完了不接进流程，等于没做。

## 3. 一个必须先想清楚的问题：谁来决定「能不能关」

三种做法，只有第三种是对的：

| 做法 | 问题 |
|---|---|
| A. 全部硬拦（任一检查不过就拒绝关账） | 会把「历史遗留的 15 张缺口单据」变成**永久不能关账**。那些是历史数据，设计（M57 D7）明确不在报表里自动修，用户只能先手工补账/回滚 —— 而历史单据往往没有原始依据可补，结果是**系统逼着人做假账**或者干脆不用关账功能 |
| B. 全部只报告，不拦 | 等于把这份清单变成「又一个没人看的页面」。M56/M57 的教训：不进流程的报表没人看 |
| **C. 分级：账做错了硬拦，业务例外签字放行** | 借贷不平、分录金额异常这类是**数据损坏**，放行没有任何正当理由；草稿凭证、未审单据、库存缺口这类是**业务状态**，真实企业里天天有（月底最后一张单还在审批），必须允许放行但**要留下是谁、什么时候、以什么理由放行的** |

所以本设计的核心不是「多几个检查项」，而是 **BLOCK / WARN 两级 + 放行留痕**。

## 4. 决策

### D1 检查项做成 SPI，每个模块报自己的

```java
// yichen-erp-common/src/main/java/com/yichen/common/spi/PeriodCloseCheck.java
public interface PeriodCloseCheck {
    /** 检查项编码，如 UNREVIEWED_DOC（报表里稳定，不随文案改） */
    String code();
    /** 中文名 */
    String name();
    /** 归属模块，前端分组用 */
    String module();
    /** 严重级：BLOCK 硬拦 / WARN 可放行 */
    Severity severity();
    /** 排序，小在前 */
    default int order() { return 100; }
    /** 检查某一期间（yyyy-MM），不得返回 null */
    PeriodCloseCheckResult check(String period);
}
```

`PeriodCloseCheckResult`：`passed` / `summary`（一句话，如「本期 3 张草稿凭证」）/ `amount` / `count` / `items`（最多 20 条明细，`docNo + 金额 + 一句说明`）/ `truncated` / `error`（检查器自己抛异常时填，见 D2）。

**为什么必须 SPI**：检查项天然分属各模块（未审采购单只有 `purchase` 认识 `pur_*` 表；库存流水口径只有 `report` 认识 `TransTypeScope`），而把关账动作放在 `finance`。若让 finance 直接依赖 report / purchase / sales / inventory，就违反了工程结构的依赖方向（`admin → 业务模块 → framework → common`，业务模块之间不互相依赖）。

**实现清单**（8 项，2 BLOCK + 6 WARN）：

| code | 模块 | 级 | 判据 |
|---|---|---|---|
| `VOUCHER_UNBALANCED` | finance | BLOCK | 本期 `POSTED` 凭证 `total_debit <> total_credit`（沿用现有 `selectUnbalancedDocNos`） |
| `VOUCHER_LINE_ANOMALY` | finance | BLOCK | 本期 `POSTED` 凭证的分录「借贷同时有数」或「两边都为 0」（`FinanceService.post` 已拦，这里是数据被直接改库/迁移带来的兜底） |
| `DRAFT_VOUCHER` | finance | WARN | 本期 `DRAFT` 凭证张数（没过账 = 这笔业务没进账） |
| `OPENING_STOCK_MISMATCH` | inventory | WARN | 期初库存金额 ≠ 期初凭证存货科目（1403+1405）净额，复用 M54 已建的对账（`StockOpeningGlPort` 方向） |
| `UNBOOKED_STOCK` | report | WARN | 本期「应记未记」库存金额 ≠ 0（M56 `unbookedAmount`） |
| `UNKNOWN_TRANS_TYPE` | report | WARN | 出现未登记记账口径的流水类型（M56 `unknownTypes` 非空） |
| `STOCK_VOUCHER_GAP` | report | WARN | 本期 `VOIDED` 或 `MISSING` 的缺口单据张数（M57 `VoucherGapService`，只统计这两档，`MATCHED`/`UNKEYED` 不算） |
| `UNREVIEWED_DOC` | purchase / sales / inventory | WARN | 本期业务日期落在该月、状态为 `DRAFT` 或 `SUBMITTED` 的单据张数（三个模块各自实现，各自报自己的表） |

> 同一 `code` 允许多个实现（`UNREVIEWED_DOC` 有三个）。汇总时**按 code 合并**成一行，`items` 拼接，`count` 相加 —— 页面上一行「未审核业务单据 7 张」，点开看到采购 3 / 销售 2 / 库存 2。

### D2 检查器自己坏了，要显性失败，不能静默通过

- 用 `ObjectProvider<PeriodCloseCheck>.orderedStream()` 收集（**不能用 `getIfAvailable()`**，坑 53：多实现会直接抛 `NoUniqueBeanDefinitionException`）。
- **单个检查项抛异常 → 该项记为 `error`（按 BLOCK 处理）**，不影响其它项继续跑。理由：一个 SQL 写错的检查项如果按「跳过」处理，正好掩盖了它本该抓的问题；让它红着，用户会来找人修，这比静默放行安全。
- 一个实现都没有（例如 report 模块没引入）→ 不是错误，但清单里要显示「已检查 6/8 项」，并在 note 里点名缺哪些 `code`。**缺了检查项必须让人看见**，否则「全绿」是假的。

### D3 关账时必须重跑，不能信任前端看到的清单

前端「关账检查」抽屉里的清单是**时点快照**；用户看完清单、去倒杯水、回来点「关账」，中间完全可能有人提交了一张单。所以 `close()` 在**同一事务内重新执行全部检查**，用重跑结果判定。前端清单只用于「告诉用户现在有什么」，**不参与授权判断**（TOCTOU）。

### D4 放行需要原因，且留痕三件套 + 快照

`fin_period` 加 4 列（V 迁移，条数 4）：

| 列 | 类型 | 说明 |
|---|---|---|
| `force_reason` | `VARCHAR(255)` | 放行原因（必填，≥4 字：一个字「过」不算理由） |
| `force_by` | `BIGINT` | 谁放行的 |
| `force_time` | `TIMESTAMP` | 什么时候放行的 |
| `check_snapshot` | `TEXT` | 放行当时的清单摘要（JSON 数组：每项 code / 级 / 通过与否 / count / amount），**审计要看的是「他当时看到的是什么」，不是「现在是什么」** |

**反关账后重关，这四列一律清空**（`set(null)` + `lambdaUpdate`，坑 16）：上一次放行不能继承，否则「反关账 → 改账 → 再关账」会静默沿用旧的放行签名。

### D5 WARN 项全部通过时不写 force 字段

留痕只在「确实有例外且被放行」时产生。全绿关账写 `force_reason = null`，页面上不显示「已放行」，避免审计把正常关账误读成「有人签过字」。

### D6 期间边界：右端点用 `< 下月 1 日`

不用 `BETWEEN '2026-12-01' AND '2026-12-31'`（对 `TIMESTAMP` 列会漏掉 12-31 当天的时分秒），也不用 `<= '2026-12-31 23:59:59'`（漏毫秒）。统一 `>= 月初 AND < 下月 1 日`。

**业务单据按「它自己的业务日期列」归期**，不用 `created_time` —— 补录上月单据是常态，按 `created_time` 会让它凭空出现在本月：

| 模块 | 表 | 日期列 |
|---|---|---|
| purchase | `pur_requisition` / `purchase_order` / `purchase_receive` / `purchase_return` / `purchase_quotation` | `request_date` / `order_date` / `receive_date` / `return_date` / `quotation_date` |
| sales | `sales_quotation` / `sales_order` / `sales_delivery` / `sales_return` | `quotation_date` / `order_date` / `delivery_date` / `return_date` |
| inventory | `inv_check` / `inv_transfer` / `inv_transaction` | `check_date` / `transfer_date` / `trans_time` |
| finance | `fin_voucher` | `voucher_date` |

**唯一的例外**：`inv_status_transfer` 没有业务日期列（纯库存状态动作，发生时即业务时间），该表用 `created_time`；因为它本来就不记账（M56 归 NEUTRAL），只在 `UNREVIEWED_DOC` 里出现，影响可忽略，且要在实现处写一行注释说明。

### D7 只读，不自动修

同 M57 D7：检查器发现的问题，「补账」走各模块的补账接口（`/finance/stock-adjust/backfill`、生产补账），「作废回滚」走单据红冲，**这里一键修**是灾难（会自动生成没人复核的凭证）。

### D8 零新菜单、零新权限码

入口是既有 `Period.vue`（会计期间）页：行上「关账检查」按钮 + 关账前的强制检查。权限沿用 `fin:period`（读清单）/ `fin:period:close`（关账与放行）。避开坑 49（新增菜单要改三处）与坑 62（同一件事不要开第二个页面）。

## 5. 接口

### 5.1 清单

```
GET /api/v1/finance/periods/{period}/checks        (fin:period)
```

```json
{
  "period": "2026-12",
  "checkable": 8,
  "checked": 8,
  "missingCodes": [],
  "blockCount": 0,
  "warnCount": 3,
  "canClose": true,
  "needForce": true,
  "items": [
    { "code": "VOUCHER_UNBALANCED", "name": "借贷不平衡凭证", "module": "finance",
      "severity": "BLOCK", "passed": true, "summary": "无", "count": 0, "amount": 0,
      "items": [], "truncated": false, "error": null },
    { "code": "UNREVIEWED_DOC", "name": "未审核业务单据", "module": "purchase",
      "severity": "WARN", "passed": false, "summary": "3 张单据未审核（采购）",
      "count": 3, "amount": 1260.00,
      "items": [{ "docNo": "PO20261228-001", "amount": 760.00, "note": "采购订单 · 草稿" }],
      "truncated": false, "error": null }
  ]
}
```

- `canClose = blockCount == 0`；`needForce = warnCount > 0`。
- `checked < checkable` → `missingCodes` 非空，前端显示灰条「本次未执行：xxx」。
- 期间不存在（未来月份）→ `10001`。

### 5.2 关账（改既有接口，向后兼容）

```
POST /api/v1/finance/periods/{period}/close        (fin:period:close)
{ "remark": "...", "force": true, "forceReason": "月底最后一张 PO 待总经理审批" }
```

- 有 BLOCK → `30002`，消息里带第一条红灯的编码与摘要（不带全量清单，前端会自己再查）。
- 有 WARN 且 `force != true` → `30002`，消息「本期有 3 项关账例外（未审核业务单据 3 张、…），请确认后放行」。
- `force = true` 但 `forceReason` 去空格后 < 4 字 → `10001`。
- 全绿 → 正常关账，不写 force 字段。
- `PeriodActionRequest` 加三个字段（`force` / `forceReason`），旧调用（只传 `remark`）行为不变：**有 WARN 时会从「能关」变成「不能关」** —— 这是刻意的行为变更，写在 §7 与迁移说明里。

## 6. 前端（`Period.vue`）

1. 行操作列加「关账检查」按钮（不分状态，已关期间也能查看，用来看「当时放了什么」——已关期间直接展示 `forceReason`/`forceBy`/`forceTime`）。
2. 抽屉（`size=62%`）：顶部一条总判定（绿「可以关账」/ 黄「有 N 项例外，需放行」/ 红「有 N 项必须先修复」），下面按 `module` 分组的表格：级别标签（BLOCK 红 / WARN 橙 / 通过 绿 / 检查失败 红）、名称、摘要、数量、金额、明细可展开（`el-table` 的 expand 行，`items` ≤ 20 条 + 「已截断」）。
3. 「关账」按钮点下去先查清单：
   - 红灯 → 直接弹错误，不弹放行框；
   - 黄灯 → `el-message-box` 带 `inputType: textarea` 强制填原因（占位文案给出示例：「本月 3 张 PO 待审批，已电话确认下月处理」），确认后带 `force=true` 提交；
   - 全绿 → 维持原来的「填备注 → 关账」流程。
4. 已关且 `forceReason` 非空的行，状态列旁加一个「已放行」小标签，悬浮显示原因。**不要**用颜色区分（关账状态本身已经用颜色了）。

## 7. 测试（`PeriodCloseChecklistTest`，15 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 干净库查清单 | 8 项全部 `passed`、`canClose`、`needForce=false`、`missingCodes` 空 |
| 2 | 造草稿凭证 | `DRAFT_VOUCHER` 不通过、`count=1`、明细含凭证号 |
| 3 | 造未审采购订单 | `UNREVIEWED_DOC` 不通过、`module=purchase`、明细含单号 |
| 4 | 造未审销售订单 + 草稿出库 | 同一 code 合并成一行，`count=2`（**多实现合并**） |
| 5 | 造未登记 `trans_type` 流水 | `UNKNOWN_TRANS_TYPE` 不通过，`summary` 点名类型码 |
| 6 | 造「应记未记」流水 | `UNBOOKED_STOCK` 不通过，`amount ≠ 0` |
| 7 | 造作废凭证的批次单据 | `STOCK_VOUCHER_GAP` 不通过，明细含单号；`MATCHED` 不影响 |
| 8 | 黄灯 + 不带 force 关账 | `30002`，消息含「关账例外」 |
| 9 | 黄灯 + `force=true` 但原因 3 个字 | `10001` |
| 10 | 黄灯 + `force=true` + 原因 | 关账成功；`forceReason/forceBy/forceTime` 落库；`check_snapshot` 是 JSON 且含不通过项 |
| 11 | 全绿关账 | 成功，四个 force 字段全为 null |
| 12 | 红灯（直接 SQL 把 `total_debit` 改坏） | 即便 `force=true` 也 `30002` |
| 13 | 查清单后新增草稿凭证再关账 | `<b>关账被拦</b>`——证明第 D3 条（事务内重跑）生效 |
| 14 | 放行关账 → 反关账 → 再关账 | 第二次不带 force 时仍被拦，force 四列已从 DB 清空 |
| 15 | 期间边界 | 12-31 23:30 的单据算 12 月；次年 01-01 00:10 的不算（用 `trans_time` 与单据日期各验一次） |

相邻回归：`FinPeriodCloseTest`（7 例，M32）必须仍全绿——它的「关账成功」用例会因为新增 WARN 而变成需要 `force`，**这是行为变更，改测试不是改口径**，改动要在提交信息里写明。

## 8. 明确不做（8 条）

1. **不做「一键修复」**：红灯不自动改数，黄灯不自动提交单据（D7）。
2. **不做关账后自动结转到损益**：顺序仍是「关账 → 结转」（M33 的 `requireClosed`），清单不改变这个顺序。
3. **不做检查项的开关配置**（哪家公司要查哪几项）：中小企业没有关账委员会，硬编码 8 项更可靠；真有客户要关某项，那时再加。
4. **不做「例外申请-审批」两步流程**：M30 的审批链是给业务单据的，关账放行是财务主管的现场决定，填原因即生效（要审批就是再加一层没人填的表）。
5. **不检查「本期有没有业务」**：月底没业务是合法的。
6. **不比对「存货台账数量」与「总账金额」的**逐物料**差异**：M40 估值页已有全量口径，清单只报金额差。
7. **不做跨期检查**（上期是否已关）：`requireOpen` 已保证「关了的期间不能再记」，顺序由人控。
8. **不做 Excel 导出**：需要时截图。

## 9. 自审

**Q1：为什么 `VOUCHER_UNBALANCED` 是 BLOCK 而不是 WARN？**
借贷不平意味着凭证本身是坏数据，任何报表都会因此失真。放行它，等于承认「账错了也能关」。而 `FinanceService.post` 已经拦住了正常写入，能出现这条的只有直接改库/迁移错误 —— 必须让人去查，不能签字了事。

**Q2：`STOCK_VOUCHER_GAP` 里为什么只报 `VOIDED` + `MISSING`，不报 `UNKEYED`？**
`UNKEYED` 是「两侧都没有单号」的族级汇总（库存修正、成本重估），它天然带着历史差异（真机 −119.2 是 M22 成本重估的历史遗留），每次都会红 → 变成「天天按放行」的噪音，而噪音会训练人闭眼点确认。`VOIDED`（凭证冲了、库存没回滚）和 `MISSING`（库存动了、凭证没出）都是**确凿的错账**，报它们才有意义。

**Q3：`needForce` 只看 WARN？如果 `checked < checkable` 呢？**
`checked < checkable`（缺实现）**不阻止关账**，但前端显示灰条并写进 `check_snapshot`。理由：缺实现是部署/构建问题，不是账的问题；把它设成 BLOCK 会让「没引 report 模块的小账套」永远关不了账。但留痕必须留下，否则事后无法解释「为什么这项没查」。

**Q4：3 个字的原因为什么不行？**
「过」「ok」「好的」是签字文化里最常见的假理由。4 个字仍可作假（「已经确认」），但门槛的意义是**让人多写一句**，不是为了验证真伪。这个数字写死在服务端常量里，前端文案同步。

**Q5：`check_snapshot` 存 JSON TEXT，为什么不建子表？**
它只被「审计看当时看到了什么」使用，从不参与查询过滤（没有「查所有放行了 DRAFT_VOUCHER 的期间」这种需求）。建表要迁移 + 实体 + 级联清理，收益为零。真要按项查，`LIKE '%DRAFT_VOUCHER%'` 够用 —— 数据量是「一年 12 行」。

**Q6：同一 `code` 多实现合并，`severity` 冲突怎么办？**
`UNREVIEWED_DOC` 三个实现都是 WARN。规则：合并时**取最严**（出现 BLOCK 就是 BLOCK），并在 `summary` 里带上模块名。这样将来某个模块把自己那条升级成 BLOCK，不需要改聚合逻辑。

**Q7：为什么 `close()` 要重跑而不是把前端清单的 hash 传回来比对？**
清单里没有可以稳定 hash 的东西（金额随业务变动、明细会截断）。重跑 8 条 SQL 的代价是毫秒级，比对 hash 却要新增协议与失败分支。**简单可靠优先**。

**Q8：15 例里第 13 例（查清单后新增单据）在单线程测试里怎么造？**
先调 `checks()` 拿到「全绿」，再用 service 直接造一张草稿凭证（不经过 `checks()`），然后调 `close()` —— 这正是并发场景下「用户看到的是旧的」的等价复现，不需要真并发。

**Q9：`UNREVIEWED_DOC` 会不会把「草稿」当噪音？真实企业里草稿满地都是。**
会，所以它是 WARN 不是 BLOCK，而且**只报业务日期在本期的**。草稿单如果业务日期是下月，不算本期例外 —— 这是 D6 的直接收益。若某账套确实草稿成灾，那时再考虑加「只看已提交未审核」的开关（本期不做，见 §8.3）。

**Q10：这个清单和 M56/M57 的两个接口是什么关系？会不会重复实现？**
**零重复实现**：清单不自己算库存口径，而是调 `TransScopeService` 与 `VoucherGapService` 的既有方法（report 模块的 `PeriodCloseCheck` 实现里注入它们）。M56/M57 的接口继续给「我要深挖」的人用，清单给「我要关账」的人用 —— 同一份数据，两个入口，一套口径。

## 10. 交付记录

### 10.1 改动文件

| 层 | 文件 | 说明 |
|---|---|---|
| 设计 | `docs/period-close-checklist-design.md` | 本文档 |
| 迁移 | `db/migration/V62__period_close_checklist.sql` | `fin_period` 加 `force_reason` / `force_by` / `force_time` / `check_snapshot`（`ADD COLUMN IF NOT EXISTS`） |
| common | `common/spi/PeriodCloseCheck.java` | 检查项 SPI：8 个 code 常量 + `ALL_CODES` + `Severity` + `check(period, from, to)` |
| common | `common/spi/PeriodCloseCheckResult.java` | 结果体：`pass/fail/error`、`Item`（单号/金额/说明）、`MAX_ITEMS=20` |
| finance | `entity/FinPeriod.java` | 4 个新字段 |
| finance | `mapper/FinPeriodMapper.java` | `selectLineAnomalyDocNos`、`selectDraftVoucherDocNos` |
| finance | `dto/PeriodCloseCheckView.java`、`PeriodCloseCheckItemView.java` | 清单与清单行 |
| finance | `dto/PeriodView.java` | 列表回填 `forceReason/forceBy/forceTime`（只在 `CLOSED` 时给） |
| finance | `dto/PeriodActionRequest.java` | 加 `force` / `forceReason` |
| finance | `service/PeriodCloseChecklistService.java` | 聚合器：懒解析 SPI、按 code 归并、排序、`snapshot()` |
| finance | `service/check/UnbalancedVoucherCheck.java`、`VoucherLineAnomalyCheck.java`、`DraftVoucherCheck.java` | finance 三个检查项（BLOCK 10/20、WARN 40） |
| finance | `service/FinPeriodService.java` | `close(period, remark, force, forceReason)`；BLOCK 拒绝、WARN 未放行拒绝、放行留痕、四列显式 set |
| finance | `controller/FinPeriodController.java` | 新增 `GET /{period}/checks`（`fin:period`），`close` 透传 force |
| inventory | `mapper/InventoryCloseCheckMapper.java`、`service/check/InventoryUnreviewedDocCheck.java`、`StockOpeningMismatchCheck.java` | 未审单据（盘点/调拨/状态转移）、期初库存勾稽 |
| purchase | `mapper/PurchaseCloseCheckMapper.java`、`service/check/PurchaseUnreviewedDocCheck.java` | 请购/订单/入库/退货（报价单不计） |
| sales | `mapper/SalesCloseCheckMapper.java`、`service/check/SalesUnreviewedDocCheck.java` | 订单/出库/退货（报价单不计） |
| report | `service/check/UnbookedStockCheck.java`、`UnknownTransTypeCheck.java`、`StockVoucherGapCheck.java` | 直接调 M56 / M57 的服务，不重写口径 |
| 前端 | `api/finance.ts` | `periodChecks()`、`closePeriod(period, remark, force, forceReason)`、`PeriodCheckView` 类型、`FinPeriod.force*` |
| 前端 | `views/finance/Period.vue` | 行内「检查」+ 抽屉（判定条/分级表/可展开明细/重新检查）+ 关账前查清单 + 强制填原因 + 「已放行」标签 |
| 测试 | `admin/src/test/java/com/yichen/PeriodCloseChecklistTest.java` | 15 例 |
| 测试 | `PurchaseReturnTest` / `SalesReturnTest` / `StockAdjustVoucherTest` | 三个「已关账期间回滚」用例改为放行关账（口径变更，见 10.4） |
| 回归 | `yichen-drama/e2e/m58-check.mjs` | 30 项 |

### 10.2 真机数字（`yichen-postgres` / 2026-12）

```
checkable 8 / checked 8 / missingCodes []
blockCount 0 / warnCount 2 / canClose true / needForce true
UNREVIEWED_DOC  WARN FAIL 59 张（采购 37 / 销售 17 / 库存 5）
STOCK_VOUCHER_GAP WARN FAIL 10 张（作废 7 / 缺凭证 3），差额 −777.00
其余 6 项通过（借贷平衡、分录金额、期初勾稽、草稿凭证、应记未记、未登记类型）
```

- 不带 force 关账：`30002 期间 2026-12 有 2 项关账例外：未审核业务单据（…）、存货缺口单据（…）；确认无误请填写放行原因后再次关账`
- 原因「过了」：`10001 放行关账例外必须填写原因（至少 4 个字）`
- 带原因放行：成功；`fin_period` 四列落库（`force_by=2128696174616510466`、`check_snapshot` 942 字节，含 `"period":"2026-12"` 与 `warnCount:2`）
- 列表接口回填 `forceReason/forceTime`，页面出现「已放行」标签；反关账后标签消失、`forceReason` 不再返回（DB 里的旧值保留，作为「签过又撤销」的痕迹，下次关账显式清空）

### 10.3 测试

`PeriodCloseChecklistTest` **15 例**全绿；`FinPeriodCloseTest` 7 例仍全绿（干净库 8 项全过）；关账相关 12 类 144 例回归，三处旧用例按 10.4 调整后全绿。

### 10.4 实现期发现的三处修正

1. **`update(entity, wrapper)` 会把实体非空列与 `wrapper.set` 拼成两条赋值**，PostgreSQL 直接报 `multiple assignments to same column "force_reason"`（第一次跑就挂 3 例）。正解 `update(null, wrapper)`——清空/置空全靠 wrapper（AGENTS.md 坑 86）。
2. **新增 WARN 检查会改变老测试的前置条件**：`PurchaseReturnTest` / `SalesReturnTest` / `StockAdjustVoucherTest` 的「已关账期间回滚」用例，库里必然留着一张草稿单据 → 关账从「能关」变「要放行」。改的是测试（`close(period, remark, true, "…")`），口径不动（坑 87）。
3. **同一次测试里造两张草稿凭证会撞 `uk_fin_voucher_biz`**（`biz_type='MANUAL'` + `biz_id=0`）——测试造数把 `biz_id` 设成各自 id（坑 88）。

### 10.5 刻意保留的两点

- **反关账不清空 force 四列**：`reopen` 会把状态改回 `OPEN`，但放行签名与快照留着——它记录「这次关账是带例外签过的，后来被谁以什么理由撤销」，`PeriodView` 只在 `CLOSED` 时返回（页面不会误显示）；下一次关账由 `close` 显式置空或覆盖。
- **`STOCK_VOUCHER_GAP` 只报 `VOIDED` / `MISSING`**，不报 `UNKEYED`（成本重估、库存修正这类派生单据两侧单号本就不相交，天天报会训练人闭眼放行）；`UNKEYED` 要看就去 M57 的「按单据」页签。
