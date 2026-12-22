# M45 核销作废 / 红冲 — 设计文档

> 状态：**已交付**（M45，2026-12-22）。口径见 §5，交付记录与真机数字见 §10。
> 对标：SAP `FB08` 凭证冲销 / `F-28` 收款取消重置清账、Oracle `AR Receipts → Reverse`、Odoo `account.payment.action_cancel`（反向分录）、用友/金蝶「取消核销 + 红字收付款凭证」。

## 1. 为什么做

M37 把「核销」做成了**流水 + 凭证同事务**（`ArapService.settle`），M37 §9 当时明确留了一个口子：

> 核销作废 / 红冲（独立组件，见 Q9）

现在这个缺口在真机上已经能被踩到：

```text
收款核销填错金额 → 应收 settled_amount 记多 → 真的收回来的钱对不上
银行退票 / 客户撤销付款 → 这笔钱根本没到账，但账面已核销
```

目前只有一条「绕」的路：**再记一笔反向核销**（同一张应收再核销一次？不行，核销只能加不能减）。
真正能做的是「在另一张应收上核销」或者直接改库——两条都不可接受：

1. **反向核销是错的工具**：`settle` 的语义是「又收了一笔钱」，`settled_amount` 只会加不会减。
   想在账面上把已核销的钱退回去，只能靠业务上再发生一笔真实的退款，而退票不是退款。
2. **原核销凭证会一直挂着 POSTED**：账簿里的「借 1002 银行存款」是假的，现金流量表（M36 直接法）也会把它算成真实流入。
3. **改库**：`fin_settlement` / `fin_receivable.settled_amount` / `fin_voucher` 三处同时改，改漏一处就是账实不符。

所以需要一条正规动作：**作废一笔核销**。

## 2. 对标

| 系统 | 动作 | 关键口径 |
|---|---|---|
| SAP FI | `FB08` 冲销凭证（Reverse Document） | 生成反向凭证、原凭证保留；可选「反向记账（reversal posting）」或「负记账（negative posting）」；冲销日期可指定但**必须在开放期间** |
| SAP FI-AR | `F-28` 收款 → 重置清账（Reset Cleared Items） | 只回退清账关系、不动凭证；凭证作废走 `FB08` |
| Oracle EBS AR | Receipts → Reverse | 生成反向核销（`AR_RECEIVABLE_APPLICATIONS` 反向行），原行保留，状态 `REVERSED` |
| Odoo | `account.payment.action_cancel` | 生成一笔反向的 journal entry，原分录保留；payment 状态 → `cancelled` |
| 用友 / 金蝶 | 取消核销 + 红字凭证 | 核销记录打「已取消」标，凭证另出一张红字 |

**共同点（本设计采纳的三条）**：

1. **原凭证不删不抹，另出一道反向凭证**（红冲），账页上「正 + 负」成对出现，审计能追；
2. **核销记录状态置为已作废**，不物理删除；
3. **反向凭证的日期落在当前开放期间**，不能回到原核销日期所在的历史期间。

**本项目独有的约束**：只有「已记账凭证」这个概念，没有独立的「凭证冲销日期」字段，所以红冲凭证就是一张普通的新凭证（`bizType = SETTLE_REVERSAL`），靠 `bizType + bizId` 与核销单绑定。

## 3. 范围

### 3.1 做

- `POST /api/v1/finance/settlements/{id}/reverse`：作废一笔核销（红冲凭证 + 回退应收应付 + 状态置 `REVERSED`）；
- 权限复用 `fin:settle`（核销与作废是同一职责，不新增权限码）；
- 核销记录列表回填红冲凭证号与状态（`voucherDocNo` / `voucherStatus` / 新增 `reversalDocNo`）；
- 前端：应收/应付页「核销记录」抽屉加「作废」按钮（`NORMAL` 才可点）+ 状态列 + 红冲凭证号；核销弹窗与列表对已作废行灰显；
- 测试 `SettlementReversalTest`（约 10 例）。

### 3.2 不做（明确）

- **不做「反核销单」**（不新建单据类型）：核销本身不是单据（M37 的设计选择），作废也不需要单据；
- **不物理删除** `fin_settlement` 行、不改原核销凭证的 `status`（保持 `POSTED`）；
- **不允许作废红冲凭证本身**：要纠错就再核销一次，不搞「作废的作废」；
- **不支持部分作废**：一笔核销作废就是整笔，部分退钱请拆分核销；
- **不接审批流**（M37 已明确核销不在 M30 的 8 类单据内）；
- **不做银行退票单据 / 票据管理**（无 `1121` 科目体系，见 M37 §9）；
- **不做跨币种冲销**（单币种）。

## 4. 数据模型（零迁移）

M45 **不建表、不建列、不建权限**。全部复用既有结构：

| 既有结构 | M45 怎么用 |
|---|---|
| `fin_settlement.status`（V12，默认 `NORMAL`） | 作废后置 `REVERSED`。该列此前只用于补账筛选（`backfill` 只挑 `NORMAL`），语义正好对齐 |
| `fin_settlement.method` | 红冲凭证的结算科目取原 `method`（`CASH→1001`、`BANK/OTHER→1002`），不取当天默认 |
| `fin_voucher.biz_type` / `biz_id` | 红冲凭证 `bizType = 'SETTLE_REVERSAL'`、`bizId = 核销单 id` |
| `uk_fin_voucher_biz (tenant_id, biz_type, biz_id) WHERE deleted=FALSE` | **天然的「一笔核销只能红冲一次」幂等锁**，无需应用层先查后插 |
| `fin_receivable.settled_amount` / `status` | 回退 `settled_amount -= amount`，状态重算 |

### 4.1 状态机

```text
fin_settlement.status
  NORMAL ──reverse()──▶ REVERSED      （终态，不可再作废、不可恢复）
```

| 动作 | 前置 | 结果 |
|---|---|---|
| `reverse` | `status = NORMAL` 且原凭证 `POSTED` 且红冲日期所在期间未关账 | 新增 `SETTLE_REVERSAL` 凭证 `POSTED`；`status = REVERSED`；应收/应付 `settled_amount` 回退、状态重算 |

## 5. 口径（改代码前逐条过）

### ① 红冲，不是 void

原核销凭证 `PZ...` 保持 `POSTED` 不动，另出一张借贷全反的凭证。**不能调 `FinanceService.voidVoucher`**，两条理由：

- `voidVoucher` 把原凭证置 `VOID`，账页上这张凭证直接「消失」了——不符合会计留痕规范（SAP/用友都是正负成对）；
- `voidVoucher` 会对原凭证日期做 `periodService.requireOpen` 校验，**原核销日期常在已关账月份**，物理上就冲不了。

### ② 红冲凭证日期取「作废当天」，不取原核销日期

这是红冲与「撤销」的本质区别：撤销 = 假装没发生（要改历史期间），红冲 = 今天记一笔反向分录（落在当前期间）。
与 M37 补账「凭证日期取原核销日期」**刻意相反**——补账是补历史漏记，红冲是新增一笔今天的业务。

若「今天」所在期间已关账（月初作废、期间还没开），抛 `30004`，人先反关账（M32 既有动作）。

### ③ 红冲凭证的科目与方向

| 原核销 | 原凭证两行 | 红冲凭证两行 |
|---|---|---|
| `RECEIVE`（收款） | 借 `1001/1002`，贷 `1122` | **借 `1122`，贷 `1001/1002`** |
| `PAY`（付款） | 借 `2202`，贷 `1001/1002` | **借 `1001/1002`，贷 `2202`** |

结算科目取**原核销的 `method`**（`settleSubject(s.getMethod())`），不取当次请求参数——红冲必须与原凭证科目完全对称，否则余额表会出现「1001 少了、1002 多了」。

摘要：`收款核销冲销 XS20261222-001`（原核销单号 + 被核销单号），`bizNo = 原核销单号`，`bizId = 核销单 id`。

### ④ 回退应收/应付：金额与状态一起回

```java
newSettled = settled - amount;                       // 不允许 < 0（防御性校验）
newStatus  = newSettled.signum() == 0 ? "OPEN"
           : newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL";
```

- 用 `updateById` 前**必须显式 set 全字段**：`settled_amount` 允许降到 0，`updateById` 跳过 null 但 0 会被写（`BigDecimal.ZERO` 不是 null），这点与坑 16 不同，但**状态必须一起重算**，否则会出现「金额回退了、状态还写着 SETTLED」；
- 乐观锁：读出来带 `version`，`updateById` 冲突（并发核销/作废）会更新 0 行 → 抛 `10005`「应收单已被他人修改，请刷新重试」（沿用 M30 的做法，见坑「更新 0 行报 30002」的写法，此处用通用错误码）。

### ⑤ 守卫：只作废「有凭证且凭证仍 POSTED」的核销

| 检查 | 不通过时 | 理由 |
|---|---|---|
| `settlement` 存在 | `10004` | — |
| `status = NORMAL` | `30002`「该核销已作废，请勿重复操作」 | 幂等 + 语义 |
| 原凭证存在且 `POSTED` | `30002`「原核销凭证已冲销/未记账，无法作废核销」 | 凭证已被手工 void 时，账簿里这笔钱本就不在了，再回退应收就是双重否定 |
| 红冲日期期间开放 | `30004`（由 `FinanceService.post` 抛） | 与所有记账动作一致 |

**没有覆盖的场景（明确记录）**：应收单已被 `reduceReceivable`（退货冲减）改过 `amount`、导致 `amount < settled` 的情况在现状下不可能发生——`reduceReceivable` 的守卫是「可冲减 = amount − settled − invoiced」，`settled` 大于 `amount` 时它自己会拒。所以回退不会把 `settled` 打成负数。

### ⑥ 三个写操作同事务

红冲凭证 `post` + `fin_settlement.status` 更新 + 应收/应付 `settled_amount` 回退，全部在 `@Transactional` 内。任一失败整笔回滚：**绝不能出现「凭证红冲了、应收还显示已核销」或「应收回退了、凭证没红冲」**。
这条与 M37「核销与记账同事务」是同一条原则的正反两面。

### ⑦ 幂等的两道锁（注意 `post` 的内置幂等语义）

`FinanceService.post` **不是**「重复就抛唯一键异常」，而是**查得到就原样返回**：

```java
FinVoucher existing = voucherMapper.selectOne(eq(bizType, req.bizType).eq(bizId, req.bizId));
if (existing != null) return existing;      // 幂等返回，不新增
```

因此并发的实际行为是：

1. 两个请求都通过 ⑤ 的 `status = NORMAL` 检查；
2. 两者都尝试回退 `settled_amount`，**乐观锁**让后提交的一方 `updateById` 更新 0 行 → 抛 `10005` → 整笔回滚（含它刚 post 的那张凭证，同事务）；
3. `post` 的幂等查询保证「即使前一步没挡住，也不会多出一张红冲凭证」。

所以**不需要应用层先查凭证再插**，也不需要依赖 `DuplicateKeyException`。`uk_fin_voucher_biz` 仍然是有价值的最后一道保险（跨进程、非同一事务路径），但**不是本组件的幂等依据**——写代码时不要以「捕获唯一键异常」为主路径。

### ⑧ 对既有报表与补账的影响

| 环节 | 影响 |
|---|---|
| `backfillSettlementVouchers` | 只挑 `status = 'NORMAL'`，作废后不会被补账 ✅（M37 已写好） |
| 科目余额表 / 资产负债表 / 利润表 | 红冲凭证是 `POSTED`，正常计入反向发生额，自动平衡 ✅ |
| 现金流量表（M36 直接法） | 原凭证 `借 1002` 计入流入，红冲 `贷 1002` 计入**流出**。净额归零但「流入+流出」双增——这是红冲的固有代价，SAP 同理；不额外做「冲销匹配」剔除 |
| 存货成本对账 `bookedVariance` | 完全不涉及（不碰 `inv_transaction`、不碰 1405）✅ 真机需确认恒 −896.2 |
| 应收/应付汇总 | `settled_amount` 回退后自动一致 ✅ |

## 6. 实现落点

### 6.1 后端（`yichen-erp-finance`）

| 文件 | 改动 |
|---|---|
| `entity/FinSettlement.java` | 加展示字段 `reversalDocNo`（`@TableField(exist=false)`）与 `status` 的常量注释 |
| `service/ArapService.java` | 新增 `reverseSettlement(Long id)`（约 70 行）；`fillVoucherInfo` 同时回填 `SETTLE_REVERSAL` 凭证号；`postVoucherForSettlement` 抽出一个方向参数或新增 `postReversalVoucher(...)`（复用 `voucherLine`） |
| `controller/ArapController.java` | 新增 `POST /settlements/{id}/reverse`，`@PreAuthorize("hasAuthority('fin:settle')")` |

**不改**：`FinanceService`、`PeriodService`、`ArapService.settle` 主流程、报表模块。

### 6.2 前端（`yichen-erp-ui`）

| 文件 | 改动 |
|---|---|
| `api/finance.ts` | `reverseSettlement(id)` |
| `views/finance/Receivable.vue` | 核销记录抽屉：状态列（`NORMAL`/`REVERSED` 标签）+ 红冲凭证号列 + 行内「作废」按钮（`v-if="hasPerm('fin:settle') && row.status === 'NORMAL'"`，`ElMessageBox.confirm` 二次确认，文案写明「会生成红字凭证并把已核销金额退回」） |
| `views/finance/Payable.vue` | 同上 |
| `views/finance/VoucherList.vue` | 来源筛选 + `BIZ_LABELS` 加 `SETTLE_REVERSAL → 核销冲销`（坑：来源筛选是手写映射，漏了就查不到） |

### 6.3 测试（`yichen-erp-admin/src/test/java/com/yichen/SettlementReversalTest.java`）

| # | 用例 | 断言重点 |
|---|---|---|
| 1 | 全额收款核销后作废 | `status=REVERSED`；应收 `settled=0 / status=OPEN` |
| 2 | 部分核销后作废 | 应收 `settled` 回到剩余值、`status=PARTIAL` |
| 3 | 全额核销两笔、作废后一笔 | 只回退一笔，状态仍 `SETTLED` |
| 4 | 红冲凭证科目与方向（RECEIVE） | 借 `1122` / 贷 `1002`，金额 equals 原核销 |
| 5 | 红冲凭证科目与方向（PAY） | 借 `1002` / 贷 `2202` |
| 6 | 重复作废被拒 | `30002` |
| 7 | 原凭证已 void 时作废被拒 | `30002` |
| 8 | 已关账期间作废 | `30004`，且**整笔回滚**：`status` 仍 `NORMAL`、应收未回退、无红冲凭证 |
| 9 | 作废后 `backfill` 不重复补账 | `posted=0`，红冲凭证仍 1 张 |
| 10 | 科目余额表净额为 0 | 作废前后 `1002` / `1122` 的「借贷净额」不变（正负抵消） |

### 6.4 真机验收（8 步）

1. 真机库 `docker start yichen-postgres`，确认 V53；
2. 找一张有 `settled_amount` 的应收（M44 的 `YS20261221-002` = 100，或新造一笔）；
3. 作废该应收的一笔核销 → 查 `fin_settlement.status`、`fin_receivable.settled_amount/status`；
4. 查 `fin_voucher`（`biz_type='SETTLE_REVERSAL'`）+ 行表科目方向；
5. 科目余额表 / 资产负债表平衡不变；
6. 存货估值 `bookedVariance` 恒 −896.2；
7. 浏览器回归：核销记录抽屉展示、作废按钮、二次确认、作废后灰显与红冲凭证号；
8. 重复作废报错文案验证。

## 7. 迁移与权限

**零迁移**。V53 为最新，M45 不新增版本号。
权限复用 `fin:settle`（`sys_permission.id = 107`）。前端 `hasPerm('fin:settle')` 已有。

## 8. 接口契约

```http
POST /api/v1/finance/settlements/{id}/reverse
Authorization: Bearer <token>          # 需要 fin:settle
Content-Type: application/json
（无请求体）
```

| 场景 | code | message |
|---|---|---|
| 成功 | `0` | `操作成功` |
| 核销不存在 | `10004` | `核销记录不存在` |
| 已作废 | `30002` | `该核销已作废，请勿重复操作` |
| 原凭证已冲销/缺失 | `30002` | `原核销凭证已冲销或未记账，无法作废该核销` |
| 期间已关账 | `30004` | `会计期间已关账：yyyy-MM` |
| 并发冲突 | `10005` | `应收单已被他人修改，请刷新重试` |

响应 `Result<Void>`（前端刷新列表即可）。

## 9. 自审

**Q1：为什么不直接 `voidVoucher` 原凭证，再回退金额？**
A：一是 `voidVoucher` 要求原凭证日期所在期间开放，而核销往往发生在已关账月份，物理上冲不了；二是 void 让凭证从账页「消失」，违反留痕。红冲正负成对，两条都解决。

**Q2：红冲凭证日期用今天，会不会让「上个月的核销作废」跑到本月，导致上月报表错误？**
A：这正是会计规范要求的：上月已结账的账不能改，冲销落在本月。上月报表保留当时的真实状态（那笔钱当时确实核销了），本月报表体现「纠正」。若要求上月干净，需要反关账、作废、再关账——那是 `PeriodService` 的既有能力，不在本组件。

**Q3：为什么不给 `fin_settlement` 加 `reversal_voucher_id` 列？**
A：靠 `(biz_type='SETTLE_REVERSAL', biz_id=核销单 id)` 反查就够，且 `uk_fin_voucher_biz` 天然保证唯一。加列等于把同一事实存两处，容易出现「列有 id、凭证被删」的不一致。零迁移也降低了上线风险。

**Q4：作废后能不能「恢复」？**
A：不能。要恢复就重新核销一次（生成新的核销单 + 新凭证）。这样每次资金动作都有独立凭证，符合「凭证不可逆」原则。

**Q5：作废后应收状态如果从 `SETTLED` 回到 `PARTIAL`，会不会影响 `reduceReceivable`（退货冲减）的守卫？**
A：会变宽松（可冲减额度变大），方向正确：核销被撤销后，这笔应收确实又变成「可冲减」的了。

**Q6：红冲凭证的 `bizNo` 用原核销单号还是新单号？**
A：用原核销单号。红冲凭证不是独立业务，是原核销的从属动作；凭证列表按 `bizNo` 搜索时，正反两张能一起被搜出来。

**Q7：`settle` 里 `record.setRemark(docNo)` 把被核销单号拼在备注里，红冲时还需要吗？**
A：不需要解析备注。`targetId` + `settleType` 就是完整指向，红冲时据此查应收/应付单。

**Q8：并发「作废 + 新核销」同时发生会怎样？**
A：两条路径都改 `fin_receivable.settled_amount`，都带 `version` 乐观锁，后提交的一方 `updateById` 更新 0 行 → 抛 `10005`，整笔回滚（含它已 post 的凭证）。金额不会算错（坑 16 的 `updateById` 跳过 null 在这里不适用，写的都是非 null 值）。**注意 `updateById` 更新 0 行不会自动抛异常**（MyBatis-Plus 只返回影响行数），实现里必须自己检查返回值再抛。

**Q9：现金流量表会不会因为「流入+流出」双增而失真？**
A：净额正确（+100 与 −100 相抵），但「经营活动现金流入」与「流出」两个总数都会多算一笔。这是红冲的固有代价，SAP 的 `FB08` 反向记账同样如此。若要精确，需要引入「冲销匹配」标记并在报表侧剔除——本组件不做（列入 §3.2）。**至少不会让报表不平衡**，这是底线。

**Q10：为什么不支持部分作废？**
A：核销是「一笔钱对应一笔核销」，部分退钱在业务上是「退了一部分」——那应该作废原核销、再按实际金额重新核销一次，账目更清楚。部分作废会让一条核销记录同时是「部分有效」，状态无法用二元表达。

**Q11：前端要不要显示原凭证状态？**
A：要。核销记录表已有 `voucherStatus`（M37 加的），作废后原凭证仍 `POSTED`、红冲凭证也是 `POSTED`，两列都显示才能让人看懂「一正一反」。若原凭证被手工 void，`voucherStatus=VOID` 也应显示红字标签。

**Q12：有没有可能作废后 `settled_amount` 变成负数？**
A：不会。`settled` 只会因 `settle` 增加、因 `reduceReceivable` 间接减少 `amount`（不碰 settled）。回退前仍加 `newSettled.signum() < 0` 的防御性校验，抛 `10005` 并点名单号，绝不写负数进库。

## 10. 交付记录

### 10.1 改动文件（10 个，零迁移）

| 文件 | 改动 |
|---|---|
| `yichen-erp-finance/.../entity/FinSettlement.java` | 加展示字段 `reversalDocNo`（`@TableField(exist=false)`）+ `STATUS_NORMAL/STATUS_REVERSED` 常量 |
| `yichen-erp-finance/.../service/ArapService.java` | 新增 `reverseSettlement`（作废主流程）、`revertTarget`、`reverted`、`revertedStatus`、`requireUpdated`、`postReversalVoucher`；常量 `BIZ_TYPE_SETTLE_REVERSAL`；`fillVoucherInfo` 扩展回填红冲凭证号（一次 `in` 查三类凭证，无 N+1） |
| `yichen-erp-finance/.../controller/ArapController.java` | 新增 `POST /settlements/{id}/reverse`（`fin:settle`） |
| `yichen-erp-admin/src/test/java/com/yichen/SettlementReversalTest.java` | **新建**，10 例 |
| `yichen-erp-ui/src/api/finance.ts` | `Settlement` 加 `status` / `reversalDocNo`；新增 `reverseSettlement(id)` |
| `yichen-erp-ui/src/views/finance/Receivable.vue` | 核销记录抽屉 560→830px、加状态列/红冲凭证列/作废按钮 + 二次确认 + 底部说明；`openHistory` 抽 `reloadHistory` |
| `yichen-erp-ui/src/views/finance/Payable.vue` | 同上 |
| `yichen-erp-ui/src/views/finance/VoucherList.vue` | 来源筛选加 `RECEIPT` / `PAYMENT` / `SETTLE_REVERSAL`，`BIZ_LABELS` 加三条中文名 |
| `docs/settlement-reversal-design.md` | 本文档 |
| `AGENTS.md` / `docs/progress-log.md` | 坑 52 + M45 进度段 |

**没动**：`FinanceService`（`post` 的幂等语义直接复用）、`FinPeriodService`、`ArapService.settle` 主流程、任何报表服务、任何迁移脚本。

### 10.2 真机验收（2026-12-22）

基线：应收 `YS20261221-002`（华东贸易有限公司，100 元，M44 退货冲减后 OPEN 0 已核销）。

| # | 步骤 | 结果 |
|---|---|---|
| 1 | 核销 60（BANK） | `HX20261222-001` 落库，凭证 `PZ20261222-002` 借 1002 60 / 贷 1122 60，应收 PARTIAL |
| 2 | 核销 40（CASH） | `HX20261222-002`，凭证 `PZ20261222-003` 借 1001 40 / 贷 1122 40，应收 **SETTLED 100** |
| 3 | 作废第二笔（40） | 核销 `REVERSED`、应收回 **60 / PARTIAL**、红冲凭证 `PZ20261222-004` 借 1122 40 / **贷 1001 40**（取原 CASH，不是当天默认 1002） |
| 4 | 原凭证仍在 | `PZ20261222-003` 保持 **POSTED**（未被 void） |
| 5 | 重复作废 | `30002 该核销已作废，请勿重复操作` |
| 6 | 核销记录接口 | `status=REVERSED`、`voucherDocNo=PZ20261222-003`、`voucherStatus=POSTED`、`reversalDocNo=PZ20261222-004` |
| 7 | 科目余额（12-01~12-22） | 1001 **借 40 / 贷 40 → 期末 0**（正负抵消）；1122 贷方含 40 被借方 40 抵平 |
| 8 | 资产负债表（12-22） | assets 82,551.4317 / liab 89,747.8 / equity −7,196.3683 / **diff 0 / balanced true** |
| 9 | 存货估值 | `758 / 66,145.1317 / unbooked 0.00 / gl 65,248.9317 / **bookedVariance −896.2 不变**` |
| 10 | 浏览器作废第二笔（60） | 前端完整链路：二次确认 → `PZ20261222-005` 生成 → 两行都显示「已作废」→ 应收回 **未核销 ¥0.00** |

### 10.3 真问题（1 个）

**`updateById` 更新 0 行不抛异常**。设计时以为唯一键会兜住并发，读代码发现 `FinanceService.post` 是「查到既有凭证就原样返回」的幂等语义（不是抛 `DuplicateKeyException`）；同时 `updateById` 返回 0 行也只是静默。两条合起来意味着：并发作废时后提交的一方**什么都没挡住**，会把应收回退两次。补了 `requireUpdated(rows, label)` 显式检查，见 §5-⑦ 与 §9-Q8。这是「读代码推翻设计假设」的一例，写进 AGENTS 坑 52。

### 10.4 测试（`SettlementReversalTest`，10 例全绿）

全额作废回 OPEN / 部分作废回 OPEN / 两笔只撤一笔保 PARTIAL / CASH 走 1001 / 付款作废借 1002 贷 2202 / 重复作废 30002 / 原凭证 VOID 时拒绝 / 关账整笔回滚 / 作废后 backfill 不重复补账 / 科目余额净额归零。

### 10.5 回归与浏览器

- 全量回归：52 类分批跑（5 类一批 + 失败自动重跑），**全部 OK**；
- 浏览器回归 `yichen-drama/e2e/m45-check.mjs`：**21/21 全 OK**，零 `pageerror` / `console.error` / API `code≠0`。截图 `/tmp/m45-settlement-history.png`、`/tmp/m45-confirm.png`、`/tmp/m45-reversed.png`、`/tmp/m45-receivable-after.png`、`/tmp/m45-voucher.png`。

### 10.6 明确没做

反核销单、物理删除核销行、作废红冲凭证本身、部分作废、审批流、银行退票单据、多币种、现金流量表的「冲销匹配剔除」（净额正确，流入+流出双增是红冲固有代价，SAP `FB08` 同理）。

