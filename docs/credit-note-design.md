# 红字发票（M46）设计：当月作废、跨月红冲

> 状态：**已交付**（M46，2026-12-22）。口径见 §5，自审见 §9，交付记录见 §12。

## 1. 为什么必须做

M43 / M44 在冲减应收/应付时都加了同一道守卫（`ArapService.reducePayable` / `reduceReceivable`）：

```
可冲减 = amount − settled − invoiced
```

超了就抛 `30002`，文案末尾写着「**需先红冲发票或反核销**」。反核销 M45 已补，**红冲发票至今没有入口**——这句话指向一个不存在的功能。今天用户遇到「退货了但原单已开票」只有两条路：

1. 用 `voidInvoice` 把发票作废（`ISSUED → VOID`，释放 `invoiced_amount` 与 `invoiced_qty`）；
2. 改库。

路 1 在系统里没有任何时间约束，**跨月也能作废**。但真实税务口径不是这样：

| 场景 | 正确动作 | 后果差异 |
|---|---|---|
| 当月开错 | **作废**（发票视为从未开具，原号码可重开） | 台账里这张票消失 |
| 跨月已申报 | **必须红冲**（原票保留，另开一张红字） | 台账里两张票都在，净额抵消 |

跨月直接作废会造成两个真实问题：

- **报税口径与账面分叉**：已申报的销项税/进项税在税局仍存在，账面把发票作废掉，月度对不上，只能线下补说明。
- **发票号码被释放**：`uk_fin_invoice_no` 是 `WHERE deleted = FALSE AND invoice_no IS NOT NULL`，作废后原号码可被另一张票复用。税务上「同一号码两张票」是硬错误，且系统不会拦。

所以 M46 补的是**跨月的正规出口**，同时给「作废」补上它一直缺的时间边界。

## 2. 对标

| 系统 | 当月纠正 | 跨月纠正 | 备注 |
|---|---|---|---|
| SAP | `MR8M` 取消发票凭证（要求与原凭证同期间） | `FB08` 反向凭证；SD 侧 `VF11` 贷项凭证（Credit Memo） | 跨期只能反向，不能取消 |
| Oracle EBS | Cancel Invoice | AR `Credit Memo` / AP `Debit Note`，必须引用原发票 | 都有独立单据类型 |
| 用友 / 金蝶 | 当月作废 | 红字发票（红字销售发票 / 红字采购发票） | 与金税口径一致 |
| Odoo | `account.move` 删除草稿 | `reversal`（Credit Note），`refund` 引用原单 | 有独立 `move_type` |

四家的共同形状：**红字是独立单据、必须引用原单、只冲金额不删原单、当月/跨月用不同动作**。本设计照这个形状做，不引入税率与价税分离（系统至今没有税率字段，见口径 ⑨）。

## 3. 业务规则（两条，其余都是实现细节）

1. **当月可作废**：`invoice_date` 与今天同属一个自然月 → 允许 `voidInvoice`。
2. **跨月只能红冲**：不同月份 → `voidInvoice` 直接拒，提示「跨月发票不能作废，请开红字发票」。

判断依据是 `invoice_date`（税局口径看开票日期），不是 `issued_time`、也不是会计期间。已关账月份不影响这两条——**开票/红冲都不生成凭证**（V13 起就是纯业务登记，收入与成本由出入库审核时记账），所以不碰会计期间，也就不需要 `periodService.requireOpen`。

**这是一次行为变更，要说清楚影响面**：守卫上线后，**存量历史发票（`invoice_date` 在往月）的「作废」入口全部关闭**，只能红冲。这正是税务上正确的行为，但对已经习惯了「随时作废」的用户是可见变化，前端文案必须写明白（`voidInvoice` 返回的错误消息里直接给出「请开红字发票」）。既有两个用到 `voidInvoice` 的测试（`InvoiceVerificationTest` / `PurchaseInvoiceTraceTest`）均以 `LocalDate.now()` 开票，落在当月，不受影响——已核对。

## 4. 数据模型（V54，一张迁移）

```sql
ALTER TABLE fin_invoice ADD COLUMN direction VARCHAR(8) NOT NULL DEFAULT 'NORMAL';
ALTER TABLE fin_invoice ADD COLUMN original_invoice_id BIGINT;
ALTER TABLE fin_invoice ADD COLUMN source_biz_type VARCHAR(16);   -- PUR_RET / SAL_RET，可空
ALTER TABLE fin_invoice ADD COLUMN source_biz_id   BIGINT;

ALTER TABLE fin_invoice ADD CONSTRAINT ck_fin_invoice_direction
    CHECK (direction IN ('NORMAL', 'RED'));
ALTER TABLE fin_invoice ADD CONSTRAINT ck_fin_invoice_red_original
    CHECK (direction = 'NORMAL' OR original_invoice_id IS NOT NULL);

CREATE INDEX idx_fin_invoice_original
    ON fin_invoice (tenant_id, original_invoice_id) WHERE deleted = FALSE;

-- 同一退货单对同一原发票只能红冲一次（防重复点、防前端重复提交）
CREATE UNIQUE INDEX uk_fin_invoice_red_biz
    ON fin_invoice (tenant_id, original_invoice_id, source_biz_type, source_biz_id)
    WHERE deleted = FALSE AND direction = 'RED' AND source_biz_id IS NOT NULL;

-- 权限 id 动态取（坑 48）；窗口函数必须放在外层 SELECT，不能塞进标量子查询
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       108, '发票红冲', 'fin:invoice:red', 'BUTTON', NULL, 3;

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.code = 'fin:invoice:red' AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
```

**权限 id 动态取，不写死**（坑 48：真机 `MAX(id)` 现在是 148，写死 149 在今天没撞，但下一张迁移就会撞）。`sys_role_permission.id` 也动态取，避免与既有 9000+ 段冲突。

表上不加 `red_amount` 之类的冗余列——已红冲金额按 `original_invoice_id` 现算（一张原发票的红字通常 1~3 张，量级完全不需要物化）。

## 5. 八条口径（最容易被改坏的地方）

**① 红字金额存正数，方向由 `direction` 表达，不存负数。**
`ck_fin_invoice_amount CHECK (amount > 0)` 原样保留。所有需要净额的地方统一写 `SUM(CASE WHEN direction = 'RED' THEN -amount ELSE amount END)`。存负数会同时破坏三处：CHECK 失效、单号/列表排序错乱、`ensureWithinLimit` 一类「金额必须为正」的判断全线失守。

**② 红字必须引用原发票，且原发票必须仍是 `ISSUED`。**
原发票已 `VOID` 时不能红冲——它本来就等于不存在，再红冲会变成 `invoiced_amount` 负数。守卫放在最前，报错点名原发票号。

**③ 红冲上限 = 原发票金额 − 已红冲累计。**
已红冲累计按 `original_invoice_id` 汇总、只算 `status = 'ISSUED'` 的红字（`DRAFT` 不占额度、`VOID` 不占）。再叠加一条防御：红字金额不得超过原发票所在往来单的 `invoiced_amount`（正常不会触发，用于兜住脏数据）。

**④ 红字开票 = `invoiced_amount` 减少 + `invoiced_qty` 回退。**
复用既有 `applyInvoicedQty(id, reverse = true)`（进项按入库行回退已开票数量），往来单仍走 `updateTargetInvoiced` 的 version 乐观锁 + `updated == 0` 抛 `10005`（坑 52：不能指望唯一索引或 `updateById` 自己抛）。

**⑤ `voidInvoice` 必须按 `direction` 分支加减。**
作废正常发票 → `invoiced_amount −= amount`（现状）；**作废红字发票 → `invoiced_amount += amount`**（把冲掉的加回来，`invoiced_qty` 同理走 `reverse = false`）。这一行写错等于「作废红字反而再冲一次」，是本次最容易翻的地方，测试用两个用例锁死。

**⑥ 跨月禁止作废（本组件新增的唯一拒绝路径）。**
`YearMonth.from(invoice.getInvoiceDate())` ≠ 当前 `YearMonth` → `30002`：「跨月发票不能作废，请开红字发票」。`invoice_date` 为空的草稿本来就不能作废（只有 `ISSUED` 可作废），不额外处理。

**⑦ 挂了退货单的红字，金额不得超过退货单金额；同一退货单 + 同一原发票只能红冲一次。**
`source_biz_type = 'PUR_RET'/'SAL_RET'`、`source_biz_id` = 退货单 id。金额校验靠 finance 侧注入 `common.spi` 的只读端口（purchase/sales 实现），拿不到端口时降级为「跳过该条校验」而不是报错——finance 不反向依赖业务模块。重复红冲靠上面的部分唯一索引兜底，撞索引转成 `30002` 友好提示。

**⑧ 红字不生成凭证、不改原发票状态、不改退货单状态。**
开票与红冲都只是税务台账。原发票永远保持 `ISSUED`（这正是「红冲」与「作废」的本质差别）。退货引发的收入/成本/应收冲减由 M43/M44 的退货单负责，红字只负责让 `invoiced_amount` 回到正确值 —— 于是 M43/M44 的守卫**自然放行，不需要改一行代码**。

**⑨ 不做价税分离。**
系统至今没有税率字段（`fin_invoice` 只有 `amount`），红字同样只冲金额。将来要接金税或做税额台账，才需要加 `tax_rate` / `tax_amount` / `net_amount` 三列并回填历史——那是独立组件，不在 M46。

## 6. 实现落点

**后端（`yichen-erp-finance`）**

| 文件 | 改动 |
|---|---|
| `entity/FinInvoice.java` | +`direction` / `originalInvoiceId` / `sourceBizType` / `sourceBizId`；+`@TableField(exist=false) originalDocNo`（列表展示用） |
| `dto/RedInvoiceCreateRequest.java`（新增） | `originalInvoiceId` + 可选 `sourceBizType/sourceBizId` + 可选 `amount` + 可选 `items[{originalItemId, quantity, amount}]` + `remark` |
| `dto/InvoiceIssueRequest.java` | 不动（开票参数与红字相同） |
| `service/InvoiceService.java` | +`createRed(...)`、+`redSummaryByOriginal(ids)`、+`redLimitOf(invoice)`；`issue()` 按 direction 分支（NORMAL：`ensureWithinLimit` + `add`；RED：`ensureRedLimit` + `subtract`）；`voidInvoice()` 加跨月守卫 + 方向分支；`page()` 加 `direction` 条件与 `originalDocNo` 回填 |
| `service/InvoiceQueryService.java` | +`redInvoicesByBiz(bizType, bizIds)`：供 purchase/sales 回填「红字发票号」 |
| `controller/InvoiceController.java` | +`POST /api/v1/finance/invoices/red`（`fin:invoice:red`）；列表加 `direction` 参数 |
| `common/spi/ReturnAmountTrace.java`（新增） | `BigDecimal returnAmount(String bizType, Long bizId)`，purchase/sales 各实现一个，`ObjectProvider` 可选注入 |

**前端（`yichen-erp-ui`）**

| 文件 | 改动 |
|---|---|
| `src/api/finance.ts` | `Invoice` 加 4 字段；+`createRedInvoice`；`listInvoices` 加 `direction` |
| `views/finance/Invoice.vue` | 列表加「方向」列（正常/红字 tag，红字金额红色显示）+ 方向筛选；行内「红冲」按钮（`direction='NORMAL' && status='ISSUED' && hasPerm('fin:invoice:red')`）；红冲弹窗：原发票抬头只读 + 明细行可改数量/金额（默认整单全额）+ 合计 + 可选关联退货单 + 备注；作废按钮在跨月时仍可点（由后端拒绝并给出可操作文案），前端不重复实现月份判断 |

**不需要改**：`views/layout/Index.vue`（没有新页面，坑 49 不适用）、`router/index.ts`、M43/M44 任何代码。

## 7. 接口契约

```
POST /api/v1/finance/invoices/red
权限：fin:invoice:red

{
  "originalInvoiceId": 2135221829055401985,
  "sourceBizType": "SAL_RET",        // 可空：PUR_RET / SAL_RET
  "sourceBizId": 2135178934466129921, // 可空，与 sourceBizType 同时给或同时不给
  "amount": 100.00,                   // 可空，缺省 = 明细合计
  "items": [                          // 可空，缺省 = 按原发票行整单全额复制
    { "originalItemId": 123, "quantity": 1, "amount": 100.00 }
  ],
  "remark": "客户退货，红冲原票"
}
→ Result<FinInvoice>（status = DRAFT，doc_no = HZ{yyyyMMdd}-{seq}）

错误码：
10004 原发票不存在
10001 原发票非 ISSUED / 红冲金额超过可红冲额度（剩余 X）/ 明细与原行不匹配 / 退货单金额不足
30002 该退货单已就该原发票开过红字发票 / 发票号码已登记
10005 往来单已被其他操作修改，请刷新重试
```

`POST /invoices/{id}/issue` 与 `POST /invoices/{id}/void` 的路径与入参不变，行为按 §5 ⑤⑥ 调整。

## 8. 交付步骤

1. V54 迁移（加列 + 约束 + 索引 + 权限种子，id 动态）
2. `FinInvoice` 实体 + `RedInvoiceCreateRequest` + `ReturnAmountTrace` 端口
3. `InvoiceService.createRed` / `issue` 分支 / `voidInvoice` 守卫与分支 / `page` 筛选
4. `InvoiceController` 新端点
5. `CreditNoteTest`（预计 12 例，见 §10）
6. 前端 `Invoice.vue` + `api/finance.ts`
7. 真机验收（当月作废拒 + 跨月红冲 + 退货守卫放行 + 红字作废回滚）
8. 浏览器回归（`m46-check.mjs`）
9. AGENTS 坑位 + progress-log + 设计文档回填 §10
10. 全量回归 → 提交推送

## 9. 自审 Q1–Q14

**Q1 为什么不直接把「作废」放开到跨月，非要做红字？**
作废让原票从台账消失、号码被释放（可重号），这与税务口径相反；红冲保留原票、另立单据、净额抵消。做成一个 flag 而不是两条路径，会让「这张票到底存不存在」无法回答。见 §1。

**Q2 红字存负数行不行？**
不行，理由见口径 ①。负数还会让 `ck_fin_invoice_amount` 直接拒绝插入。

**Q3 红冲要不要生成凭证？**
不生成。开票自 V13 起就是纯登记（收入/成本在出入库审核时已记账），红冲同理。若将来做「开票确认收入」模式，红字要跟着生成反向凭证——那时是另一个组件的口径变更，不在 M46。

**Q4 红字明细行必须带吗？**
进项必须（要回退 `purchase_receive_item.invoiced_qty`）；销项没有行级占用，可空。统一实现成「不传 items 就按原发票行整单复制」，进项自动有行、销项也保持行明细完整，前端只需一个「整单红冲」按钮。

**Q5 部分红冲怎么表达？**
`items` 里给 `{originalItemId, quantity, amount}`，每行校验 `quantity ≤ 原行 quantity − 该行已红冲量`。`amount` 允许与原行单价不一致（折让），但行合计必须等于头 `amount`（继承 `create` 现有的 0.01 容差校验）。

**Q6 一张原发票能红冲几次？**
多次，累计 ≤ 原金额。但「同一退货单 + 同一原发票」只能一次（唯一索引）——一张退货单对一张票重复红冲没有业务含义，一定是误操作。

**Q7 红字发票能作废吗？**
能，但同样受「当月」限制；作废后 `invoiced_amount` 加回（口径 ⑤）。

**Q8 红字能不挂退货单吗？**
能。开票金额填错、抬头错、税率调整（本系统无税率，但金额折让存在）都可能需要红冲而不涉及退货。`source_biz_*` 可空，此时只校验原发票上限。

**Q9 原发票被作废时，它下面已开的红字怎么办？**
拒绝作废原发票：`voidInvoice` 先查 `original_invoice_id = id AND direction = 'RED' AND status = 'ISSUED'`，存在则抛 `30002`「该发票已开红字发票 HZ…，不能作废」。否则会出现「原票没了、红字还挂着」，`invoiced_amount` 变成负数。

**Q10 红字金额能大于退货单金额吗？**
不能（口径 ⑦）。退货单冲应收 100，红字冲 150，两者口径打架，报表解释不清。降级策略：拿不到 `ReturnAmountTrace`（模块未部署）时跳过该校验并记 warn 日志，不让 finance 因缺模块而无法开红字。

**Q11 列表与报表怎么算净额？**
`fin_invoice` 列表加「方向」列，金额列对红字显示负号；任何按发票汇总的地方（如「已开票金额」）**继续读往来单的 `invoiced_amount`**，不要从发票表重算——两套口径并存必然分叉（坑 41 的同源问题）。

**Q12 会不会影响 M43/M44 的守卫？**
不影响，也不需要改。红字把 `invoiced_amount` 减下去，`reducePayable/reduceReceivable` 的 `available` 自然变大。这正是本设计的收益：**上游守卫一行不用动，缺口从「无出口」变成「有正规出口」**。

**Q13 红字行留在 `fin_invoice_item` 里（数量为正），会不会被别处 SUM 成「开票了」？**
已核查，不会。`FinInvoiceItem` 目前只在 `InvoiceService` 内部使用（`create` 写入、`listItems` 读明细、`applyInvoicedQty` 累加/回退）；所有对外只读口径（`InvoiceQueryService.invoicedAmountByReceiveIds`、采购订单的「已开票金额」）读的都是 **`fin_payable.invoiced_amount` / `purchase_receive_item.invoiced_qty` 这两个物化字段**，不从发票行重算。**这条必须保持**：将来谁要写「按发票行汇总已开票数量」，必须带 `JOIN fin_invoice i ON i.id = item.invoice_id AND i.direction = 'NORMAL'`，否则红字会被算成正向（同源问题见坑 41「两套口径并存必然分叉」）。

**Q14 红字继承哪些字段？**
`targetId` / `partnerId` / `invoiceType` / `sourceNo`（来源入库/出库单号）全部从原发票继承，`partnerId` 不允许改；`items` 的 `materialId` / `price` / `receiveItemId` / `orderItemId` 从原行继承，只有 `quantity` / `amount` 可由请求覆盖。这样红字在「按订单追溯」「按往来单位统计」两个维度上都与正常票同构，不需要额外映射表。

## 10. 测试计划（`CreditNoteTest`，预计 12 例）

| # | 用例 | 断言要点 |
|---|---|---|
| 1 | 销项跨月红冲全额 | 红字 `ISSUED`、原票仍 `ISSUED`、`invoiced_amount` 归 0、原票号码未释放 |
| 2 | 销项部分红冲 | 红字 40、`invoiced_amount` 100→60、可再红 60 |
| 3 | 红冲超过上限 | `10001`，提示剩余额度 |
| 4 | 原票 `VOID` 后红冲 | `30002` 点名原票号 |
| 5 | 原票已有红字时作废原票 | `30002` 点名红字号 |
| 6 | 当月发票作废（成功） | `VOID`、`invoiced_amount` 减 |
| 7 | 跨月发票作废（拒绝） | `30002`，文案含「请开红字发票」 |
| 8 | 红字作废 → 金额加回 | 红字 `VOID`、`invoiced_amount` 回到原值 |
| 9 | 进项红冲回退 `invoiced_qty` | 入库行 `invoiced_qty` 归 0、可再开票 |
| 10 | 同一退货单重复红冲同一原票 | 唯一索引冲突转 `30002` |
| 11 | 红字金额 > 退货单金额 | `10001` |
| 12 | 红冲后 M43/M44 守卫放行 | 造「已开票」应付 → 红冲 → `reducePayable` 成功（端到端验证口径 ⑧） |

## 11. 明确不做

- 价税分离（税率 / 税额 / 不含税金额三列）
- 对接金税或电子发票平台、红字信息表
- 红字审批流（现有单据审批链不接发票）
- 反核销（M45 已交付，语义不同）
- 红字与凭证联动（口径 ⑧）
- 发票号码被作废后重新启用（跨月禁止作废已消除大部分风险；当月作废重开属于正常业务）
- 按发票行的部分红冲追溯（行级只有 `quantity/amount`，没有「该行已红冲」的物化列，靠 `original_invoice_id` 现算）

## 12. 交付记录（2026-12-22）

### 12.1 改动文件

| 类型 | 文件 | 说明 |
|---|---|---|
| 迁移 | `V54__invoice_direction.sql` | `fin_invoice` 加 4 列 + `fin_invoice_item.original_item_id`、2 个 CHECK、3 个索引、`fin:invoice:red` 权限（id 动态取号，落到 **149**） |
| 实体 | `finance/entity/FinInvoice.java` | `direction` / `originalInvoiceId` / `sourceBizType` / `sourceBizId` / 展示字段 `originalDocNo`、`isRed()`、两个方向常量 |
| 实体 | `finance/entity/FinInvoiceItem.java` | `originalItemId` |
| DTO | `finance/dto/RedInvoiceCreateRequest.java`、`RedInvoiceItemRequest.java` | 红冲请求（原票 + 可选退货单 + 可选按行数量/金额） |
| SPI | `common/spi/ReturnAmountTrace.java` | 退货单金额只读（finance 不反向依赖 purchase/sales） |
| 实现 | `purchase/service/PurchaseReturnAmountTraceImpl.java`、`sales/service/SalesReturnAmountTraceImpl.java` | 各自只认 `PUR_RET` / `SAL_RET` |
| 服务 | `finance/service/InvoiceService.java` | `createRed`；`issue` / `voidInvoice` 按 direction 分支；`page(direction)`、`originalDocNo` 回填；`redLimitOf` / `redItemUsedQty` / `redItemFrom` / `trimToNull` |
| 接口 | `finance/controller/InvoiceController.java` | `POST /finance/invoices/red`；列表加 `direction` |
| 测试 | `CreditNoteTest`（13 例） | 见 §10 实际落地 |
| 前端 | `api/finance.ts`、`views/finance/Invoice.vue` | 方向筛选/列、红冲弹窗（按行改数量）、跨月作废禁用 + tooltip、红字金额红色带负号、原发票列 |

### 12.2 真机验收（2026-12-22，库 `yichen_erp`）

造数：从 `YF20261221-002`（100 元）按入库行开一张 2 件 × 50 = 100 的进项票 `JX20261222-001`，开票日期 **2026-11-15**（跨月）。

| 步骤 | 动作 | 结果 |
|---|---|---|
| 1 | 开跨月票 | `JX20261222-001` ISSUED / 2026-11-15；应付 `invoiced_amount` 100；入库行 `invoiced_qty` 2 |
| 2 | 浏览器点「红冲」，把数量从 2 改成 1 | 弹窗「本次红冲」¥50.00 实时更新 |
| 3 | 生成红字草稿 | `HZ20261222-001` DRAFT / -¥50 / 回填原票号 |
| 4 | 开票 | ISSUED；应付 100 → **50**；入库行 2 → **1**；原票仍 ISSUED |
| 5 | 方向筛选 | 「红字票」只剩 HZ 行、「正常票」不含 HZ 行 |
| 6 | 作废红字票（当月） | 成功，应付 50 → 100、入库行 1 → 2（**方向没写反**） |
| 7 | 重复 2~3 两轮 + 每轮作废 | 额度每次都准确回到 100，累计 3 张 VOID 红字 |
| 8 | 最后留一张 ISSUED 红字 `HZ20261222-004`（50） | 终态：应付 **50**、入库行 **1**、原票 ISSUED、红字可继续部分红冲 |

### 12.3 交付中发现的真问题

1. **`ObjectProvider.getIfAvailable()` 在同类 SPI 有多个实现时直接抛 `NoUniqueBeanDefinitionException`**（`purchase` 与 `sales` 各注册了一个 `ReturnAmountTrace`）。`CreditNoteTest` 4 例因此报错，症状是「红冲挂退货单」路径整体 500。改成 `returnAmountProvider.orderedStream()` 遍历、取第一个返回非 null 的实现（两个实现内部各自按 `bizType` 过滤）。—— 已记入 `AGENTS.md` 坑 53。
2. **总额开票（无明细行）的原票红冲会算出 0 金额**：销项老流程只存 `amount`，`items` 为空时按行复制得到 `total = 0` → 被「红冲金额必须大于 0」拦住。补一条分支：明细为空时直接沿用原票金额（进项侧本来就被「原票必须有行」守卫拦住，不受影响）。
3. 浏览器回归脚本自身两处误判（非产品缺陷）：① 用「不含原单号」判断红字筛选结果——红字行的「原发票」列本来就带原单号；② `el-table` 的 `fixed="right"` 操作列会额外渲染一份只有固定列的表体，`allInnerTexts()` 取到它导致 `every()` 失败。判据改为「只取主体 `.el-table__body` 第一份 + 每行含 `HZ` 前缀」。

### 12.4 测试结果

`CreditNoteTest` **13 例全绿**（23.56 s）：跨月全额红冲 / 部分红冲冲完 / 超额度被拒且不落库 / 原票 VOID 后拒红冲 + 红字不可再红冲 / 原票有红字时拒作废 / 当月作废成功 / 跨月作废拒（`30002` + 引导红冲）/ 红字作废加回额度 / 部分红冲后重开可开票行 / 同退货单同原票重复红冲拒 / 红字超退货单金额拒 / 端到端「全额开票占满可冲减 → 退货审核被拒 → 红冲 20 后审核通过」/ 销项总额票红冲回退应收。累计 **50 类 / 418 例**。

### 12.5 浏览器回归（`yichen-drama/e2e/m46-check.mjs`，Edge headless）

**25 项全过**，无 `pageerror` / `console.error` / 接口非 0 返回。覆盖：工具栏 3 个筛选、表头「方向」「原发票」列、跨月「作废」禁用（tooltip）+「红冲」入口、红冲弹窗原票信息与明细行、改数量实时重算、生成草稿、列表红字行（红色 -¥、原票号回填）、方向双筛、红字开票、红冲后原票仍 ISSUED 且仍可继续红冲。

截图：`docs/images/m46-cross-month.png`（跨月作废禁用）、`docs/images/m46-red-dialog.png`（红冲弹窗）、`docs/images/m46-red-list.png`（红字行 + 原票号）。
