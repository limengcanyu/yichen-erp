# 期初往来明细（M55）设计

> 版本：V1（2026-12-22）
> 前置：M34 期初余额（科目级）、M54 库存期初单、M50 账龄表、M38 往来账期、M47 客户额度
> 目标：把「开账三件套」补齐——科目余额（M34）✅ + 库存数量（M54）✅ + **往来明细（本文）**。

---

## 1. 为什么做

### 1.1 缺口不是「少一个功能」，是「报表自相矛盾」

M34 只录「科目级余额」：用户可以在期初凭证里写 `借 1122 应收账款 5,000`。但系统里另外三处都对这笔钱一无所知：

| 读的地方 | 取数表 | 只看科目余额时的结果 |
|---|---|---|
| 账龄表 `AgingService` | `fin_receivable` / `fin_payable` | 合计 **0**（"没有客户欠我钱"） |
| 客户信用敞口 `CustomerCreditQueryService` | `fin_receivable`（`status <> SETTLED`） | 敞口 **0**（新客户一上来就能把额度用满） |
| 应收页 / 核销 | `fin_receivable` 行 | **列表空白**，这笔欠款永远收不掉 |
| 资产负债表 | `fin_account` 余额 | 应收账款 5,000 ✓ |

前三处与第四处打架。用户开账第一天看到「应收账款 5,000，账龄表合计 0」，只能认为系统坏了。

### 1.2 对标口径

SAP FI-AR/AP 的期初 = **按客户/供应商逐笔录入未清项（open item）**，带 original invoice date 与 due date，之后正常参与账龄与清账（F-32/F-44）。用友/金蝶「应收应付期初」同构：录的是「客户 + 金额 + 单据日期」，不是「科目余额」。

所以本单的做法不是"再开一张表记期初往来"，而是**把期初往来直接落成未清项**，让它从第一天起就是"正常的一张应收/应付"。

### 1.3 定位

`docs/opening-balance-design.md` §7 的未做清单里，"期初往来明细"排第一。M54 交付时同样把它列为下一步。本文只做这一块，不动其它。

---

## 2. 真机现状核对（写设计前已实测）

```
fin_receivable: id/tenant_id/doc_no/customer_id(NOT NULL)/biz_type(NOT NULL)/biz_id(NOT NULL)
                /biz_no/amount(NOT NULL)/settled_amount(默认0)/due_date/status(默认'OPEN')
                /invoiced_amount(默认0)/biz_date/remark/审计字段/deleted
唯一索引: uk_fin_receivable_biz (tenant_id, biz_type, biz_id) WHERE deleted = false
```

| 消费方 | 过滤条件 | 期初行是否自动认得 |
|---|---|---|
| `AgingService.openLines` | `COALESCE(biz_date, created_time::date) <= asOf`，**无 biz_type 过滤** | ✅ 认得（按 `biz_date` 分档） |
| `CustomerCreditQueryService.openReceivables` | `customer_id = ? AND status <> 'SETTLED'`，无类型过滤 | ✅ 认得（计入敞口） |
| `ArapService.settle` | 按 `id` 取行，无类型过滤 | ✅ 认得（可核销） |
| `InvoiceService.create` | 手工开票，不强制绑定来源单据 | ✅ 不会被误开票 |
| `SalesCreditService.detail` | 复用 `openReceivables` | ✅ 明细里能看到（`bizNo = 期初-2026-12`） |

结论：**不需要改任何一处取数口径**。这也是 D1 选"落未清项"而不是"建新表"的实测依据。

---

## 3. 决策

| # | 决策 | 理由 / 备选被否原因 |
|---|---|---|
| **D1** | 期初应收落 `fin_receivable`、期初应付落 `fin_payable`，`biz_type = 'ARAP_OPENING'` | 账龄、核销、信用敞口、应收页四处零改动即认得（§2 实测）。建独立表 `fin_arap_opening` 要改四处取数，且会出现"两种未清项"——与坑 62 同一个错误（两套账龄给两个数字） |
| **D2** | `biz_id` = **该行自身 id**（插入前先 `setId` 再 `setBizId(id)`） | `uk_fin_receivable_biz (tenant_id, biz_type, biz_id)` 是**行级**唯一。一个账套有多行期初，`biz_id` 固定 0 会全撞；也没有来源单据可填。用自身 id 占位，语义是"这条期初就是它自己的来源" |
| **D3** | 期初往来**不出凭证** | 对方科目（实收资本 / 股东投入 / 以前年度损益调整 / 其他应付款）只能用户在期初凭证里定，系统猜不出——与 M54 D2 完全同构 |
| **D4** | 对账按**总额**：`Σ期初应收未结` vs 期初凭证 `1122 应收账款` 借方净额；`Σ期初应付未结` vs `2202 应付账款` 贷方净额。差额只做**提示**，不拦截保存 | 用户可能分几次录（先录大客户、后录小客户），一上来就拦截会让人没法干活；提示条写明差额让他自己决定 |
| **D5** | `biz_date` 可填（**原单据/原发票日期**），缺省 = 期初日 | 老账套迁入的欠款可能是三个月前开出去还没收的票。若强制定为期初日，账龄表会把它算成"0-30 天"，新账套第一天就看不出来谁逾期——SAP 的 opening item 同样允许填 original invoice date |
| **D6** | `due_date` 可填，缺省 = `biz_date + 客户/供应商 credit_days`（再缺 30） | 复用 M38 已落的 `base_customer.credit_days` / `base_supplier.credit_days` 字段，账龄 `basis=DUE_DATE` 时才有意义 |
| **D7** | **重建守卫**：任一期初行已有核销（`settled_amount > 0`，或存在 `fin_settlement.target_id = 该行`）→ 整单拒绝重建，报 `30002` 并点名"客户 X 的期初应收已核销 ¥N" | 重建 = 逻辑删除旧行再插新行，核销单的 `target_id` 会指向已删行 → 账龄/对账/明细全成孤儿，且 `fin_settlement` 里那笔款的去向追不出来。与 M39 坑 34 同类：**处置类动作把账面数定格之后，相关反做必须拦住** |
| **D8** | 一个账套**一张**往来期初，保存 = **全量重建**（先逻辑删旧 `ARAP_OPENING` 行，再按请求插） | 与 M54 D1 同构。整单重建天然幂等，不需要"增删改某一行"的复杂语义，也不会出现"某行改了、某行没改" |
| **D9** | 单号 `QC-YS-001` / `QC-YF-001`，按账套内期初行序号，**重建后从 001 重新起** | 不复用 `nextDocNo`：它按 `max(doc_no)` 生成，而行是逻辑删除、`BaseMapper` 查询带 `deleted=false`——删掉最大号后 max 回退，第二张单撞号（坑 17 原样复现）。`QC-` 前缀与业务单号（`YS2026...`）天然隔离 |
| **D10** | 校验：金额 `> 0`；对方（客户/供应商）必须存在且未删除；`direction ∈ {AR, AP}` | 金额 0 的未清项既还不了款也让账龄挂零（坑 45/60 同源）；对方不存在则账龄/额度全查不到名字 |
| **D11** | 允许**同一对方多行**（老账套多张发票） | 不做 `(客户, 金额)` 去重：整单重建已保证幂等，多行是真实场景（欠 3 张票）。前端只做"金额与上次相同"的轻提示 |
| **D12** | 期初行 `invoiced_amount = 0`，不可开票 | 老账套欠款通常已开过票，但本系统无法追溯美团/纸质发票号；填 0 等于"未开票"，只影响"未开票金额"这一个指标，不影响账面与账龄。明确列入不做 |
| **D13** | **零 DDL**：不加表、不加列、**不加权限码** | 复用 `fin:opening` / `fin:opening:write`，页面在既有 `/finance/opening` 加一个 tab（与 M52 在现金流量表加双 tab 同构）。按坑 62 判据：这是"把既有开账能力补全"，不是新报表——新开页面会多一套"期初往来"入口，用户还要再学一次 |

---

## 4. 数据落点

不建表。期初行与业务行同表，靠 `biz_type` 区分：

| 字段 | 期初应收（`fin_receivable`） | 期初应付（`fin_payable`） |
|---|---|---|
| `biz_type` | `ARAP_OPENING` | `ARAP_OPENING` |
| `biz_id` | 自身 `id` | 自身 `id` |
| `biz_no` | `期初-2026-12`（`OpeningPeriod` 的期间） | 同 |
| `doc_no` | `QC-YS-001` | `QC-YF-001` |
| `customer_id` / `supplier_id` | 客户 | 供应商 |
| `amount` | 录入金额（> 0） | 同 |
| `settled_amount` / `invoiced_amount` | `0` / `0` | 同 |
| `biz_date` | 录入值，缺省期初日 | 同 |
| `due_date` | 录入值，缺省 `biz_date + credit_days` | 同 |
| `status` | `OPEN` | `OPEN` |
| `remark` | 用户备注（可空） | 同 |

期初日 = 启用期间首日 − 1，复用 `com.yichen.common.OpeningPeriod`（M54 抽出）。

---

## 5. 接口

全部挂在 `FinanceController`，复用既有权限：

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| `GET` | `/api/v1/finance/opening/arap` | `fin:opening` | 只读视图 |
| `POST` | `/api/v1/finance/opening/arap` | `fin:opening:write` | 全量重建 |
| `GET` | `/api/v1/finance/opening/arap/partners?direction=AR` | `fin:opening` | 可选客户/供应商下拉（复用 base 模块查询，按 `status` 过滤已停用） |

### 5.1 `OpeningArapView`

```
exists            是否已有期初往来
period            期间，如 2026-12
openingDate       期初日
receivableTotal   期初应收合计（amount 汇总）
payableTotal      期初应付合计
glReceivable      期初凭证 1122 借方净额
glPayable         期初凭证 2202 贷方净额
arDifference      receivableTotal − glReceivable（正数=明细多录）
apDifference      payableTotal − glPayable
settledCount      已核销行数（> 0 时前端禁用"重建"按钮并提示，D7）
lines[]           { direction, partnerId, partnerName, amount, bizDate, dueDate, remark, docNo, settledAmount }
```

### 5.2 `OpeningArapRequest`

```
period   期间（必须与科目期初同一期间，用 OpeningPeriod.requireValid 校验）
lines[]  { direction(AR|AP), partnerId, amount, bizDate?, dueDate?, remark? }
```

---

## 6. 前端

`yichen-erp-ui/src/views/finance/Opening.vue` 由"单卡"改成 `el-tabs` 两页：

- **tab 1 科目余额**：现有内容整体搬进去，逻辑零改动。
- **tab 2 往来明细**：
  - 顶部信息条：期间、期初日、`Σ应收 / 1122` 与 `Σ应付 / 2202` 两组对账差额（差额非 0 时黄色提示，文案给出可能是"科目余额没录对应金额"）。
  - 内部 `el-radio-group` 切应收/应付，共用一张表：客户/供应商（选择器）、金额、原单据日期、到期日、备注、已核销（只读）。
  - 编辑态：`+ 添加一行`、行内删除；保存走全量重建。
  - `settledCount > 0` 时"保存"按钮变为禁用 + tooltip 说明（D7）。

API 封装加到 `yichen-erp-ui/src/api/finance.ts`。

---

## 7. 测试计划（`OpeningArapTest`，14 例）

| # | 用例 | 断言要点 |
|---|---|---|
| 1 | `saveThenView` | 2 应收 + 1 应付落库；`view` 合计与行数正确；`biz_type=ARAP_OPENING`、`settled=0`、`status=OPEN` |
| 2 | `bizIdIsSelfId` | 每行 `biz_id == id`，同账套多行不撞唯一索引 |
| 3 | `rebuildReplacesOld` | 连保存两次，期初行数不叠加，旧行为 `deleted=true` |
| 4 | `docNoRestartsAfterRebuild` | 单号 `QC-YS-001/002`，重建后仍从 001 起（不因逻辑删除回退撞号） |
| 5 | `settledBlocksRebuild` | 先核销一笔，再保存 → `30002`，消息含客户名与金额；旧行仍在 |
| 6 | `agingPicksUpOpening` | `asOf = 期初日 + 40 天`，账龄该客户落 31-60 档，金额 = 期初额 |
| 7 | `agingUsesOriginalBizDate` | 期初 `bizDate` 填 90 天前，`asOf = 期初日`，落 61-90 档（D5） |
| 8 | `creditExposureIncludesOpening` | 客户额度 1000、期初应收 600 → 敞口 600，再出库 500 被拦 |
| 9 | `settleOpeningWorks` | 对期初行核销 400 → `PARTIAL`；再核销剩余 → `SETTLED` |
| 10 | `dueDateFallback` | 客户 `credit_days=45`，`bizDate=2026-11-30` → `dueDate=2027-01-14`；无账期客户 → +30 |
| 11 | `nonPositiveAmountRejected` | 金额 0 / 负数 → `10001` |
| 12 | `unknownPartnerRejected` | 客户 id 不存在 → `10004` / 参数错 |
| 13 | `reconcileWithOpeningVoucher` | 期初凭证 1122 = 2000、明细合计 2000 → `arDifference=0`；改成 2500 → `arDifference=−500` |
| 14 | `savePostsNoVoucher` | 保存前后 `fin_voucher` 行数不变（D3） |

回归范围：`OpeningBalanceTest`（M34）、`AgingTest`（M50）、`CreditLimitTest`（M47）、`ArapTest`/`SettlementTest`（M37/M45）、`InvoiceTest`（M46）——因为期初行与它们同表。

---

## 8. 自审

| # | 问题 | 回答 |
|---|---|---|
| Q1 | 期初行混进业务表，会不会污染按 `biz_type` 分支的地方？ | 逐个查过：`SalesApprovalCallback` 等 8 个回调只认自己的 `bizType`（枚举值 `ALL`），`PUR_RET/SAL_RET` 的 `ReturnAmountTrace` SPI 也只认自己。开票不强制绑来源。`AgingService` 无类型过滤——这是要的。**新增的枚举值必须登记进 `TRANS_TYPE_NAMES` 类的位置**：`Receivable.vue` 不显示 bizType 文本，只显示 `bizNo`（= `期初-2026-12`），可读性够，不需要新映射 |
| Q2 | 逻辑删除重建，会不会让 `fin_settlement` 成孤儿？ | D7 已挡：有核销就整单拒绝。反向也查了——`settle` 不允许金额 0、`reversal` 作废后 `settled_amount` 回退为 0，此时允许重建，孤儿风险消失（作废行的 `target_id` 仍在，但 `status=REVERSED` 不参与汇总，与坑 63 的处理一致） |
| Q3 | 会不会被当成"可开票应收"，在开票页被选中？ | `InvoiceService` 是手工开票、不强制来源单据；没有"从应收行生成发票"的入口。且 `invoiced_amount=0` 只用于统计"未开票额"，不触发任何流程 |
| Q4 | 期初行会不会让客户的 `overdueDays`/额度预检误拦出库？ | 会**正常计入**敞口——这是正确的（客户确实欠钱）。要让报错可读：`bizNo=期初-2026-12` 会出现在信用明细里。用例 8 锁死 |
| Q5 | 期初应付会和采购入库生成的应付混？ | 同表，`biz_type` 不同；`ArapService.ensurePayable` 幂等键是 `(bizType, bizId)`，期初行 `bizType=ARAP_OPENING` 与 `PURCHASE_RECEIVE` 不冲突 |
| Q6 | 为什么允许多张期初行同一个客户？会不会重复录同一笔？ | D11。真实场景：老账套欠 3 张票。整单重建保证不会"每保存一次多一批"，重复录是用户自己录入的内容，系统不应替他判重（比对 text 无意义） |
| Q7 | `biz_id = 自身 id` 需要两次写库吗？ | 不需要。MyBatis-Plus 在 `insert` 时按 `ASSIGN_ID` 生成 `id`——**但**为了 `biz_id` 有值，插入前手动 `long nextId = IdWorker.getId(); e.setId(nextId); e.setBizId(nextId);` 一次 insert 完成。这是本项目 `ArapService` 之外的惯例用法，无需改全局配置 |
| Q8 | 期初日之后已经有该客户的业务，重建会不会把账龄搞乱？ | 不会。期初行的 `biz_date` 缺省 = 期初日，永远早于业务；用户填更早的原发票日期只会让账龄更长。与 M54 的 `laterTxCount` 守卫不同：那里重建会改**台账数量**（影响库存），这里重建只改"哪几笔老账挂在账上"，不动已发生业务 |
| Q9 | 对账为什么只看总额不看未结？ | D4：`Σ期初应收 amount` 与 `1122 借方净额` 对。若用"未结额"对，用户核销一笔后 1122 已被收款凭证冲减、而期初行未结也减了——两个都在动，口径反而对不上。**期初明细与科目余额的对照就该在期初那一刻成立**，之后由正常业务改变两边 |
| Q10 | 期间与科目期初不一致怎么办？ | 单一来源：都取 `OpeningPeriod.requireValid(req.period)` 与 `OpeningBalanceService` 的当前期间。`save` 里若 `period` 与已有科目期初期间不同 → 报 `30002`，避免"科目期初在 11 月、往来期初在 12 月" |
| Q11 | 前端两个 tab 共用一个 `view` 请求？ | 分开：`GET /finance/opening` 与 `GET /finance/opening/arap` 各自独立，互不阻塞。科目余额页首屏不会因为往来查询变慢 |
| Q12 | 期初行的单号 `QC-YS-001` 会不会撞 `doc_no` 唯一索引？ | `fin_receivable` 没有 `doc_no` 唯一索引（§2 DDL 已确认），且 `QC-` 前缀与业务 `YS` 天然隔离。为了可读，序号在重建后重新从 001 起，可能出现两个已删行同号——无唯一索引，不报错 |
| Q13 | 需要 `fin_settlement` 表加 `source` 字段区分"期初核销"吗？ | 不需要。核销单本身有 `target_id` + `doc_no`，从应收行反查即可；期初行与业务行在核销路径上完全同构，加字段反而制造两种核销 |
| Q14 | 如果不做，用户能不能手工绕过？ | 能——直接进 psql 往 `fin_receivable` 插行，但 `biz_id` 撞唯一索引、`id` 要自己造雪花、`doc_no` 要自己编。等于让用户手工模拟本单，正是本单要消灭的活 |

---

## 9. 明确不做

- 期初**预收/预付**明细（它们是负债/资产科目，走期初余额；做成"负应收"会让账龄表出现负数分档）
- 期初往来**按发票号/合同号**管理、按币种分行（多币种整块未做，见 M53 不做清单）
- `invoiced_amount` 回填（D12：无法追溯原发票）
- 期初往来**导入 Excel**（与 M54 一致）
- 期初往来单**审批流**
- 期初往来**按批次/按项目**辅助核算
- 账龄表**新增"期初"列**区分来源（用户看 `bizNo=期初-2026-12` 即可辨认）
- 期初**固定资产卡片**导入（M39 的下一块，另立组件）

---

## 10. 交付记录

### 10.1 落地文件（10 个）

| 文件 | 内容 |
|------|------|
| `yichen-erp-finance/.../dto/OpeningArapRequest.java` | `period` + `lines[{direction, partnerId, amount, bizDate, dueDate, remark}]` |
| `yichen-erp-finance/.../dto/OpeningArapView.java` | `exists / period / openingDate / receivableTotal / payableTotal / glReceivable / glPayable / arDifference / apDifference / settledCount / lines[]` |
| `yichen-erp-finance/.../service/OpeningArapService.java` | `view()` / `save()` + 私有 `validate` / `requirePartnersExist` / `requireSamePeriodAsBalanceSheet` / `guardSettled` / `glBalance` / `defaultDueDate` / `partners` |
| `yichen-erp-finance/.../controller/FinanceController.java` | `GET|POST /api/v1/finance/opening/arap`（`fin:opening` / `fin:opening:write`） |
| `yichen-erp-common/.../spi/PartnerRef.java` | record 加 `Integer creditDays`（默认账期用） |
| `yichen-erp-base/.../support/PartnerDirectoryImpl.java` | 两处构造传 `getCreditDays()` |
| `yichen-erp-admin/src/test/.../OpeningArapTest.java` | 14 例 |
| `yichen-erp-ui/src/api/finance.ts` | `OpeningArapLine` / `OpeningArapView` / `OpeningArapPayload` + 两个调用 |
| `yichen-erp-ui/src/views/finance/Opening.vue` | 重写为 `el-tabs` 双页（tab1 科目余额原逻辑零改动，tab2 往来明细） |
| `docs/opening-arap-design.md` | 本文件 |

**零 DDL、零新迁移、零新权限码**（复用 `fin:opening` 一族，页面就地加 tab —— 坑 62 判据：不新开第二个「期初」入口和第二个账龄数字）。

### 10.2 实现期修正（4 处，都是写测试/真机才暴露的）

1. **`view()` 的期间不能取自期初凭证**：原实现从期初凭证读 `period` / `openingDate`，未录科目期初时二者皆 null（`saveThenView` 报 `expected 2026-12 but was null`）。改为**优先由往来行自己的 `biz_no`（`期初-YYYY-MM`）反推**，无往来行才回退期初凭证，`openingDate` 由 `OpeningPeriod.openingDate(period)` 推。
2. **D7 的守卫边界**：测试原断言「全部核销（SETTLED）后允许重建」，与 D7 冲突。判定**实现正确、测试错**——SETTLED 行仍可能因其核销单日后作废而要回退 `settled_amount`，删行即孤儿。测试改为断言被拒（`30002`）。
3. **`BigDecimal` 不可变**：早版 `view()` 用 `view.getReceivableTotal().add(...)` 累加，静默无效；改为局部变量累加后 `set`。
4. **砍掉设计 §5 的 `/opening/arap/partners` 端点**：前端复用既有 `GET /base/customers|suppliers`（`pageSize:50`）做 remote 搜索，少一个端点、少一份分页逻辑；`PartnerDirectory` 只保留服务端校验与名称回填。

### 10.3 测试

- 新增 `OpeningArapTest` **14 例**全绿（44s）。
- 回归 **115 例**全绿，分三批跑（规避同机并发，AGENTS 坑 50）：`OpeningBalanceTest, ArapAgingTest, CreditLimitTest` 36 例；`SettlementVoucherTest, SettlementReversalTest, CreditNoteTest, PaymentTermTest, PurchaseReturnTest` 58 例；`SalesReturnTest, InvoiceVerificationTest` 21 例。

### 10.4 真机验收（2026-12-22，数据已清理回基线）

基线：期初凭证 `2026-12`、`1122` 借方 8,000、`2202` 贷方 28,000、期初往来 0 行（`arDifference −8,000`、`apDifference −28,000`）。

| 动作 | 结果 |
|------|------|
| 造客户 `M55-QC-C1`（账期 45）/ 供应商 `M55-QC-S1`（账期 15） | — |
| 保存 AR 8,000（单据日期 2026-09-23）+ AP 28,000 | `receivableTotal 8000` / `payableTotal 28000`，两个差额归 0；`QC-YS-001` 到期日 `2026-11-07`（=9-23+45）、`QC-YF-001` 到期日 `2026-12-15`（=11-30+15），名称回填正确 |
| 账龄表 | 该客户 8,000 落 **61-90 档**，`maxOverdueDays 45` |
| 核销 1,000 | 行状态 `PARTIAL`、`settledCount 1`、账龄未结 7,000 仍在 61-90 档；生成凭证 `PZ20261222-008`（`RECEIPT` / `HX20261222-003`） |
| 尝试重建 | `30002 期初往来已被核销，不能重建…客户 M55验收客户 的期初应收 QC-YS-001 已核销 ¥1000.0000` |
| 期间填 2026-11 | `30002 科目期初的启用期间是 2026-12…` |
| 清理后 | 期初往来 0 行、两差额回到 −8,000 / −28,000、应收账龄未结合计回到 2,610（4 个客户，无验收客户） |

### 10.5 浏览器回归

`yichen-drama/e2e/m55-check.mjs` **29 项**全绿：两个 tab 都在、科目余额 tab 未被带坏（28,000.00）、切 tab 触发接口、未录入进编辑态、remote 搜索客户/供应商（可见下拉过滤，坑 33）、编辑态合计 3,000/2,000、编辑态差额提示、保存后只读视图（期间/期初日/两个合计/两个单号/名称/默认到期日 = 期初日+账期）、重建按钮、差额文案「明细少 ¥5,000.00」、无权限错误、无前端异常。截图 `e2e/m55-opening-arap.png`。

**回归期修掉的一个文案缺陷**：差额原样输出 `差 ¥-5000.00`（负号糊在金额上、且本地 `money()` 用 `toFixed(2)` 没有千分位，与表格里 `$money` 两副面孔）。改为 `diffText(明细, 总额)` 报「明细少 ¥5,000.00 / 明细多 …」，本地 `money()` 改 `toLocaleString('zh-CN')`。

