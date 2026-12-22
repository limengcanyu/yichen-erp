# 销售报价单（M48）设计

> 状态：设计已自审（Q1–Q14），待开发
> 对标：SAP SD 报价单 `VA21`/`QT`（有效期内 → 参考创建订单 `VA01`）、Odoo `sale.order` 的 `draft/sent` 报价阶段（`validity_date`）、用友/金蝶「销售报价单 → 转销售订单」。
> 目标：补齐销售链路的**商务前段**。当前系统只有「下单即成立」，报价只能靠线下 Excel，客户确认后重录一遍。

## 1. 缺口

现状：`sales_order` 一创建就是 `DRAFT`，提交后进审批、审核即成立合同（占信用额度、进 MRP 待交、可出库）。这中间少了一段：

- **报价不是合同**。报价单不占库存、不占信用、不进 MRP——它只是「给客户的价目意向」。
- **报价有有效期**。SAP 的 `VBAK-ANGDT`（报价有效期至）过期后不允许参考创建订单；现在系统没有这个约束载体。
- **价格谈成了要能一键转单**，而不是重录一遍明细（重录就会漏行、错价）。

M47 做完信用额度后，销售侧「风险事前拦」已到位；M48 补的是「商务前段」，两者天然衔接：报价阶段可以给销售一个额度提示，但**不拦**（还没成交）。

## 2. 三条规则

- **R1 报价不产生任何业务副作用**：不占信用额度、不进 MRP 待交行（`open-items`）、不碰库存、不生成应收、不生成凭证。它只有「单据状态」和「明细价格」两件事。
- **R2 有有效期**：`valid_until DATE`，`NULL` = 长期有效。过期（`valid_until < today`）后**不允许提交、不允许转单**，列表标「已过期」。
- **R3 转单只转一次、整单转**：`APPROVED → CONVERTED`，回写 `converted_order_id / converted_order_no / converted_time`；重复转单直接拒（`30002`）。生成的是 **`DRAFT` 订单**，任何调整（改价、改量、拆分）都在订单草稿上做，报价单作为快照不再变。

## 3. 状态机

```
DRAFT ──submit──> SUBMITTED ──approve──> APPROVED ──convert──> CONVERTED（终态）
  ^                   │
  │                   └──reject──> REJECTED ──reopen──> DRAFT
  │
  └── CLOSED（作废，DRAFT/SUBMITTED/APPROVED 均可）
```

- 只有 `DRAFT` / `REJECTED` 可编辑、可删除（与销售订单一致）。
- `CONVERTED` 是终态：不可编辑、不可关闭、不可删除（已产生订单，必须留痕）。
- **过期不落 `EXPIRED` 状态**：由 `valid_until < today` 动态判定，避免引入定时任务（SAP 也靠后台 job 扫，中小项目不划算）。展示层给红色「已过期 N 天」标签，转单按钮置灰。

## 4. 数据模型（V56）

### 4.1 `sales_quotation`

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | BIGINT PK | 雪花 |
| `tenant_id` / `version` / 审计 / `deleted` | | 继承 `BaseEntity` 的标准列 |
| `doc_no` | VARCHAR(32) | `SQ{yyyyMMdd}-{seq}` |
| `customer_id` | BIGINT NOT NULL | 必须选客户（账期、信用提示都要它） |
| `quotation_date` | DATE NOT NULL | 报价日期 |
| `valid_until` | DATE NULL | **NULL = 长期有效**（SAP `ANGDT` 为空同义） |
| `payment_days` | INT NULL | 报价含账期条件，转单时继承；NULL = 用客户账期（M38 口径） |
| `total_amount` | DECIMAL(18,4) NOT NULL DEFAULT 0 | 明细合计 |
| `status` | VARCHAR(16) NOT NULL DEFAULT 'DRAFT' | 六态 CHECK |
| `auditor_id` / `audit_time` | | 审批痕迹 |
| `converted_order_id` / `converted_order_no` / `converted_time` | | 转单留痕 |
| `remark` | VARCHAR(500) | |

索引：`uk_sales_quotation_doc_no (tenant_id, doc_no) WHERE deleted = FALSE`（与 `sales_order` 完全同构：**部分索引排除已删行**，所以单号生成用普通 `max(doc_no)` 查询是安全的，不需要坑 17 那种 include-deleted 自定义 `@Select`）、`idx_sales_quotation_customer (tenant_id, customer_id)`、`idx_sales_quotation_status (tenant_id, status, valid_until)`。

### 4.2 `sales_quotation_item`

| 列 | 类型 | 说明 |
|---|---|---|
| `quotation_id` | BIGINT NOT NULL | |
| `material_id` | BIGINT NOT NULL | |
| `quantity` | DECIMAL(18,4) NOT NULL | |
| `price` | DECIMAL(18,4) NOT NULL DEFAULT 0 | 标准单价（报价原价） |
| `discount_rate` | DECIMAL(5,2) NOT NULL DEFAULT 0 | 行折扣率 0~100（CHECK） |
| `unit_price` | DECIMAL(18,4) NOT NULL DEFAULT 0 | **折后单价，落库不重算** |
| `amount` | DECIMAL(18,4) NOT NULL DEFAULT 0 | `unit_price × quantity`，4 位 HALF_UP |
| `delivery_date` | DATE NULL | 预计交期，转单时继承为订单行交期 |
| `remark` | VARCHAR(500) | |

去重键 **`materialId`（物料级，不是物料+交期）**：销售订单的 `validateRequest` 就是物料级去重（采购侧 M24-F 才改成物料+交期，销售侧「刻意不动」），报价单若允许多行同物料，转单时订单创建必然报「同一物料不能重复出现多条明细」，报价单直接转不了。**这一条是复核时抓到的**：原稿照抄采购侧的 `materialId@deliveryDate`，会让 M48 的主功能在第一步就断。

### 4.3 `sales_order` 加两列

`source_quotation_id BIGINT`、`source_quotation_no VARCHAR(32)`（+ `idx_sales_order_source_quotation (tenant_id, source_quotation_id)`）。订单列表加「来源报价」列，详情抽屉显示「源自报价 SQ…」并可跳转。

### 4.4 权限种子（动态取号，坑 48）

`sales:quotation`（MENU `/sales/quotations`）、`sales:quotation:edit`（新增/修改）、`:submit`、`:audit`（审核/驳回）、`:convert`（转订单）、`:close`（作废）、`:delete`。ADMIN 全授。

## 5. 口径（最容易被改坏的八条）

1. **金额算法「先折单价、再乘数量」**：`unitPrice = price × (1 − discountRate/100)` 保留 4 位 HALF_UP，`amount = unitPrice × quantity` 保留 4 位 HALF_UP。**转单时把 `unitPrice` 原样写进订单行 `price`**，于是「报价单金额 ≡ 转单后订单金额」恒等（测试锁死）。若改成「先算金额、再除回单价」，两边必然差 0.0001，用户会问「为什么报价 20.00 转单变 19.9999」。
2. **报价单绝不进 `open-items`**：该接口只查 `sales_order.status='APPROVED'`，报价单不在表里，天然隔离——但**必须用测试锁住**（MES 的 MRP/ATP 全靠它，一旦有人「顺手」把报价单也当待交行，缺口会被未成交的报价撑大）。
3. **报价单不占信用额度**：敞口只算应收 + 已审核订单。报价页可以调 `GET /sales/credit/check` 做**黄色提示**（「该客户当前可用 ¥X，本单 ¥Y 会超」），但**不阻断保存与提交**——还没成交的单不能吃额度。
4. **过期判定看 `valid_until < today`，`NULL` 不判过期**；提交与转单两个入口都要校验，文案带具体日期（「报价已于 2026-12-20 过期，请修改有效期或重新报价」）。
5. **转单生成 `DRAFT` 订单**，不是 `APPROVED`：订单必须自己走 `submit → approve`，否则绕过审批链（SAP 参考创建也是生成未释放订单）。转单接口不碰审批引擎。
6. **转单只转一次**：`status='APPROVED'` 才允许，转完立刻置 `CONVERTED` 并回写订单 id/单号；并发下靠 `updateById` 返回行数判断（坑 52），0 行报「已被他人转单」。
7. **报价单不进承诺履约报表**：承诺日（`promised_date`）是订单侧概念，由 MES 对已审核订单回写。报价阶段没有承诺，别把 `sales_quotation_item.delivery_date` 当承诺日喂给 M29 的两个接口。
8. **`CONVERTED` 是终态**：不可编辑、不可关闭、不可删除；反之 `CLOSED` 的单不可转单。状态守卫文案要分开写（坑 18），统一一句「状态不允许」会让人无从下手。
9. **`valid_until >= quotation_date`**：建单/改单都要校验，否则一张单建出来就是「已过期」，销售还要问为什么提交不了。文案「有效期不能早于报价日期」。
10. **`onlyOpen` = 状态不在 `(CONVERTED, CLOSED)`；`onlyExpired` = `valid_until < today AND status IN (DRAFT, SUBMITTED, APPROVED, REJECTED)`**。两个筛选独立可叠（「未结且已过期」正是销售要追的那批）。

## 6. 落点

**后端（`yichen-erp-sales`）**

| 文件 | 动作 |
|---|---|
| `entity/SalesQuotation.java`、`SalesQuotationItem.java` | 新增 |
| `mapper/SalesQuotationMapper.java` | 新增（普通 `max(doc_no)` 即可，见 §4.1 索引说明） |
| `mapper/SalesQuotationItemMapper.java` | 新增 |
| `dto/QuotationRequest.java`、`QuotationResponse.java` | 新增（请求里 `items[].price/discountRate`，响应带 `unitPrice/amount/expired/expiredDays`） |
| `service/SalesQuotationService.java` | 新增：CRUD + submit/approve/reject/reopen/close + convert + `markApproved/markRejected`（供审批回调） |
| `controller/SalesQuotationController.java` | 新增 10 个端点 |
| `support/SalesApprovalCallback.java` | 加 `SALES_QUOTATION` 分支（onApproved → `markApproved`、onRejected → `markRejected`） |
| `entity/SalesOrder.java` | 加 `sourceQuotationId` / `sourceQuotationNo` |
| `service/SalesOrderService.java` | 加 `assignSourceQuotation(orderId, quotationId, quotationNo)`（转单后补两列；不塞进 `create`，避免创建路径耦合） |
| `controller/SalesCreditController.java` | `check` 的权限列表补 `sales:quotation`（报价页要调它做提示，只授报价权限不能 403） |

**两条同批约束（漏了就是启动/运行时故障）**

- `ApprovalBizType.ALL` 是**规则保存的白名单**（`ApprovalRuleServiceImpl:252` 校验），加进去之后规则页就能选「销售报价单」；但流程走到最后一步要靠 `ApprovalCallback` 落地，**回调分支必须与 `ALL` 同批上线**，否则审批到终点抛「没有回调」整单卡死。
- `sales_order` 的两列 **DDL 与实体字段必须同批**：`SalesOrder` 继承 `BaseEntity` 后默认查询 SELECT 全部映射列，先加字段后建列会 `Unknown column`（坑 15）。

**跨模块（3 处，各 1 行）**

- `common/spi/ApprovalBizType`：加 `SALES_QUOTATION` 常量 + `ALL`
- `workflow/support/ApprovalSupport`：`AUDIT_PERMISSION` → `sales:quotation:audit`、`BIZ_TYPE_NAME` → 「销售报价单」
- 前端 `api/workflow.ts` 的 `BIZ_ROUTES`：加 `/sales/quotations`（待办箱点单号能跳页）

**前端**

- `api/quotation.ts`（或并入 `api/sales.ts`）：10 个接口 + 类型
- `views/sales/Quotation.vue`：列表（搜索/状态/「只看未转单」/「只看已过期」/导出 CSV）+ 新建编辑弹窗（明细带折扣率、实时折后单价与金额）+ 详情抽屉 + 转订单确认弹窗
- `views/sales/SalesOrder.vue`：列表加「来源报价」列、详情显示来源
- `router/index.ts` + `views/layout/Index.vue` 的 `menus`：**三处齐改**（坑 49）

## 7. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/sales/quotations` | `sales:quotation` | 分页；参数 `keyword/status/onlyOpen`（未转单）/`onlyExpired`/`customerId` |
| GET | `/api/v1/sales/quotations/{id}` | `sales:quotation` | 头 + 明细 + `expired/expiredDays` |
| POST | `/api/v1/sales/quotations` | `sales:quotation:edit` | 新建（草稿） |
| PUT | `/api/v1/sales/quotations/{id}` | `sales:quotation:edit` | 改单（仅 DRAFT/REJECTED） |
| DELETE | `/api/v1/sales/quotations/{id}` | `sales:quotation:delete` | 删（仅 DRAFT） |
| POST | `/{id}/submit` | `sales:quotation:submit` | 提交（校验有效期 + 起审批） |
| POST | `/{id}/approve` | `sales:quotation:audit` | 审批通过 |
| POST | `/{id}/reject` | `sales:quotation:audit` | 驳回（意见必填） |
| POST | `/{id}/reopen` | `sales:quotation:submit` | 驳回回草稿 |
| POST | `/{id}/close` | `sales:quotation:close` | 作废 |
| POST | `/{id}/convert` | `sales:quotation:convert` | 转订单，body `{orderDate?, remark?}`，返回 `{orderId, orderNo}` |

## 8. 与既有模块的边界

| 模块 | 关系 |
|---|---|
| 信用（M47） | 报价**不占额度**；页面只做提示，调既有 `check` 接口 |
| MRP / ATP（MES） | 报价**不进 `open-items`**，MES 零改动 |
| 承诺履约（M29） | 报价**不进**报表，承诺日是订单侧概念 |
| 审批（M30） | 接入，第 10 类单据；规则页选项由 `ApprovalSupport` 自动带出 |
| 销售订单 | 转单生成草稿，只写 `source_quotation_*` 两列，不改订单既有逻辑 |

## 9. 自审

**Q1 为什么不做「部分转单」（一张报价转多张订单 / 按行按量转）？**
会引入「行级已转量」这个累计列，与坑 51 同源：累计量 + 冲减量一旦混写，对账就说不清「这张报价到底成交了多少」。中小企业报价通常整体成交，真要分批就在订单侧拆（报价只做一次性快照）。**明确不做**，等有真实需求再加 `converted_qty`（那时按坑 51 的规矩：保留原量、另立已转量、净额算在读取侧）。

**Q2 为什么折扣只做行级、不做头级？**
头级折扣摊到行会引出「摊分尾差归谁」的问题（SAP 用条件技术 `KONV` 解决，太重）。行级折扣是销售报价的实际形态（不同物料让利不同）。头级整单折扣可以让用户在每行填同一折扣率，或转单后在订单里改价。

**Q3 折扣率上限为什么是 100 而不是更低？**
100% 折扣 = 赠送样品，业务上成立（`0.0000` 金额行）。但**金额为 0 的行会导致后续订单出库时「售价 0 成本 > 0」**——这正是 M47 之前记录的遗留缺陷（`ensureReceivable` 拒 0 金额）。所以：允许 0 金额行存在于报价单，但**转单后若订单金额为 0，出库审核会按既有缺陷报 `10001`**。处理方式：转单时不拦（报价端不该懂财务），但**在报价页保存时若整单金额为 0 给提示**；`ensureReceivable` 的 0 金额缺陷另开单修（不混进 M48）。

**Q4 过期为什么不做定时任务落状态？**
引入 job 就要引入调度、幂等、补跑；而「过期」在读取时算一次成本为零（`valid_until < today`）。定时任务唯一的价值是「过期自动通知客户」，那是营销功能，不是 ERP 核心。SAP 靠 `VBAK-ANGDT` + 后台作业，我们只保留前者。

**Q5 报价单要不要记「客户联系人 / 报价人」？**
`created_by` 已经是报价人；联系人在客户主数据里。加了联系人快照会让表多两列却没人维护（打印报价单属于后续「单据打印」话题）。**不做**。

**Q6 转单时能否改明细？**
不能，接口 body 只收 `orderDate` / `remark`。理由：任何明细调整都应该发生在**订单草稿**上（订单本身就支持编辑），否则「报价单是快照」这个前提就破了。用户的操作路径是「转单 → 在订单草稿里改 → 提交」。

**Q7 报价单被驳回后，还能改有效期再提交吗？**
能。`REJECTED → reopen → DRAFT` 后可编辑（含 `valid_until`），再 `submit`。这也是销售最常见的路径（「价格太高，降 5% 再报」）。

**Q8 审批规则没配时怎么办？**
与其它 9 类单据完全一致：`submit` 后停在 `SUBMITTED` 等人工审核，`approve` 时 `findRunning == null` 就直接 `markApproved`。**不特殊处理**——报价单不应该有「不需要审批」的特权，否则折扣失控。

**Q9 报价单和订单的单号会不会撞？**
不会。`SQ` 前缀在项目里未被占用（已核：SO/SD/XT/PT/PR/PO/CK/TR/ST/MI/MO/HZ/JX/YS/YF/PZ/XF 均已用）。

**Q10 报价单要不要参与「销售订单列表」的搜索？**
不要。两个页面各管各的，混在一起会让「待交行」这类口径含糊。报价单通过 `converted_order_no` 能反查订单，订单通过 `source_quotation_no` 能反查报价。

**Q11 `unit_price` 落库是否冗余？**
不冗余。它是「折扣的物化结果」，也是转单时唯一的价源。不落库就要在每次读取时重算，而重算一旦改了精度口径（HALF_UP → DOWN），历史报价金额全变——金额必须落库（与 `sales_delivery_item.cost_amount` 同思路，坑 51 后半段）。

**Q12 一张报价单转单后，订单被删了怎么办？**
订单只有 `DRAFT` 可删。转单生成的是 `DRAFT` 订单，用户完全可以删掉它——此时报价单已是 `CONVERTED` 且指向一个已删订单。**接受这个瑕疵**：报价单的 `converted_order_no` 是字符串快照，仍能回答「当时转成了哪张单」；要「重新转单」必须先把报价单 `reopen`（但那要求 `APPROVED`，`CONVERTED` 是终态 → 只能新建报价单）。这个取舍比「加一个反查订单是否存在的状态回滚」简单得多，而后者会让报价单状态依赖订单状态（跨单据状态联动，风险更大）。

**Q13 报价单要不要支持「从订单复制」？**
不做。复制按钮属于 UI 便利，等有用户提再说；现在「新建报价」手填 5 行明细的成本可接受。

**Q14 为什么 `converted_order_id` 与 `converted_order_no` 都存？**
`id` 用于跳转（精确），`no` 用于审计与导出（订单被删后仍可读）。这是本项目一贯做法（`sales_delivery` 也冗余 `order_no`）。

## 10. 测试计划（`QuotationTest`，约 17 例）

1. 新建：单号 `SQ` 前缀、状态 `DRAFT`、`total_amount` = 各行金额之和
2. 金额算法：`price=10, discount=33.33, qty=3` → `unitPrice=6.6670`、`amount=20.0010`（锁死「先折单价再乘量」）
3. 折扣 0 与折扣 100 两端（0 金额行允许存在）
4. 明细去重：同物料两行被拒（**物料级**，与销售订单一致，见 §4.2）
5. 只有 `DRAFT/REJECTED` 可编辑、`DRAFT` 可删除
6. `submit` 后不可编辑、不可删；状态 `SUBMITTED`
7. 审批无规则时 `approve` 直接落地 `APPROVED`
8. `reject` → `REJECTED`（意见记入），`reopen` → `DRAFT`
9. **过期报价 `submit` 被拒**（`30002` + 文案含日期）
10. 过期报价 `convert` 被拒；`valid_until = null` 可转
11. 转单成功：生成 `DRAFT` 订单、明细物料/数量/折后单价/交期全继承、`paymentDays` 继承、订单 `source_quotation_no` 有值
12. **报价单金额 ≡ 订单金额**（转单前后比 `total_amount`）
13. 转单后报价单 `CONVERTED` + `converted_order_id` 回写；再次转单拒 `30002`
14. `CONVERTED` 不可编辑/关闭/删除；`CLOSED` 不可转单
15. **报价单不进 `open-items`**：有已审核报价单时，`/open/v1/sales/open-items` 行数不变（关键口径②）
16. **报价单不占信用额度**：客户设额度 1000，建报价 5000 后 `check` 的 `exposure` 不变（关键口径③）
17. 汇总：`onlyOpen` 排除 `CONVERTED`/`CLOSED`、`onlyExpired` 只回过期未结单

## 11. 明确不做

- 部分转单 / 按行按量转（见 Q1）
- 头级整单折扣、数量阶梯价、价格表/客户协议价（SAP 条件技术 `KONV`，属定价主数据，单独立项）
- 报价单打印/PDF/邮件发送
- 报价单版本历史（改价即覆盖，靠审批记录留痕）
- 过期自动通知、自动关闭（Q4）
- 报价 → 订单的价格差异分析报表
- 报价单参与 MRP / ATP / 信用额度 / 承诺履约
- `ensureReceivable` 的 0 金额缺陷（Q3，另开单）

## 12. 交付记录（M48 已交付，2026-12-22）

### 12.1 改动文件

后端（`yichen-erp-sales` / `yichen-erp-common` / `yichen-erp-workflow` / `yichen-erp-admin`）：

| 文件 | 说明 |
|------|------|
| `db/migration/V56__sales_quotation.sql` | 建 `sales_quotation` + `sales_quotation_item`，`sales_order` 加 `source_quotation_id/no`，7 个权限（152~158，动态取号 + 逐条 INSERT） |
| `sales/entity/SalesQuotation.java`、`SalesQuotationItem.java` | 实体（`status/docNo/remark` 继承自 `BaseEntity`，不重复声明） |
| `sales/mapper/SalesQuotationMapper.java`、`SalesQuotationItemMapper.java` | 纯 `BaseMapper`；单号用普通 `max(doc_no)`（唯一索引带 `WHERE deleted = FALSE`，不需要坑 17 的 include-deleted 写法） |
| `sales/dto/QuotationRequest.java`、`QuotationResponse.java`、`QuotationConvertRequest.java`、`QuotationConvertResponse.java` | 请求 / 详情 / 转单入参与回执 |
| `sales/service/SalesQuotationService.java` | 12 个动作 + 金额算法 + 过期判定 + CAS 转单 |
| `sales/controller/SalesQuotationController.java` | 11 个端点（`/api/v1/sales/quotations`） |
| `sales/support/SalesApprovalCallback.java` | `bizTypes()` 与 `onApproved/onRejected` 加 `SALES_QUOTATION` 分支 |
| `common/spi/ApprovalBizType.java` | 常量 + **`ALL` 白名单**（规则页据此可配） |
| `workflow/support/ApprovalSupport.java` | `AUDIT_PERMISSION` = `sales:quotation:audit`、`BIZ_TYPE_NAME` = 销售报价单 |
| `sales/entity/SalesOrder.java`、`SalesOrderService.java` | 加两个来源字段 + `assignSourceQuotation(orderId, qid, qno)`（不塞进 `create`，避免创建路径耦合） |
| `sales/controller/SalesCreditController.java` | `check` 接口权限补 `sales:quotation`（报价页要画信用提示条） |

前端（`yichen-erp-ui`）：`api/quotation.ts`（11 个函数）、`views/sales/Quotation.vue`（列表 + 表单 + 抽屉 + 转单确认 + CSV）、`router/index.ts` 与 `views/layout/Index.vue` 加菜单（**坑 49 三处齐改**）、`views/sales/SalesOrder.vue` 加「来源报价」列 + 详情项 + CSV 列、`api/sales.ts` 补两个字段。

### 12.2 真机验收（11 步，全部通过）

| # | 动作 | 结果 |
|---|------|------|
| 1 | `V56` Flyway 迁移 | 表 / 索引 / CHECK / 7 权限（152~158）全就位，权限已授 ADMIN |
| 2 | 建报价单（`price=10, discount=33.33, qty=3` + `100×2`） | `SQ20261222-001`，`unitPrice=6.6670`、`amount=20.0010`、`total=220.0010`（与 §4 示例一致） |
| 3 | `valid_until < quotation_date` | `10001`「有效期不能早于报价日期」 |
| 4 | 同物料两行 | `10001`「同一物料不能重复出现多条明细」（与销售订单校验一致，见 §4.2） |
| 5 | 提交 | `SUBMITTED`（无审批规则时不自动通过，须点审核，与其它单据一致） |
| 6 | 批准 | `APPROVED`，`auditor_id/audit_time` 落库 |
| 7 | 转单 | `SO20261222-007`（`DRAFT`），`source_quotation_no=SQ20261222-001`、`total=220.0010`、`payment_days=30` 继承 |
| 8 | 订单行金额 | `price=6.6670`、`amount=20.0010` —— 与报价单行**恒等** |
| 9 | 二次转单 | `30002`「报价已转为销售订单 SO20261222-007，不能重复转单」 |
| 10 | 过期草稿（12-10 报、12-15 到期）提交 | `30002`「报价已于 2026-12-15 过期，请修改有效期或重新报价」 |
| 11 | 列表 `onlyExpired` / `onlyOpen` | 只回过期那张（`expired=true`、超期 7 天）/ 只回未结那张（已转单被排除） |

补充：`GET /sales/credit/check` 敞口仍为 ¥1,560.00（报价与 `DRAFT` 订单都不占额度），报价单不出现在 `open-items`。

### 12.3 交付中发现的真问题

1. **设计期**（第二轮复核）：明细去重键必须与销售订单一致（物料级），否则转单必然被「同一物料不能重复出现」拒——主功能第一步就断。已写进 §4.2 与 AGENTS.md 坑 57。
2. **设计期**：`ApprovalBizType.ALL` 与回调分支必须同批（坑 55）；`sales:quotation` 要加进 `/sales/credit/check` 权限（否则报价页信用条 403）。
3. **实现期**：6 条 BUTTON 权限最初写成一条 `INSERT ... SELECT FROM (VALUES ...)`，`MAX(id)+1` 每行重复求值 → 全部同号撞主键（坑 56），改逐条 INSERT。
4. **回归期（4 处纯 UI 列宽，全是「定宽列装不下内容」）**：
   - 表单「原价」104px 把 `25.0000` 裁成 `25.000(`；「折扣%」88px 裁成 `10.0C`；「交期」128px 把日期裁成 `2026-12-2:`。最终 **原价 120 / 折扣 102 / 交期 148 / 物料 192**。
   - 抽屉 620px 装 7 列时「金额」整列被挤出可视区，且折扣 `33.33%`、折后价 `100.0000`、交期 `2026-12-30` 三列换行 → **抽屉 760→780px**，列宽定稿 `44 + 150 + 60 + 88 + 76 + 96 + 112 + 92 = 718`（可用 740）。
   - 与坑 38/43 同款：`min-width` 不会自动压缩定宽列，必须自己算总和。
5. **回归脚本 3 处断言错**（非功能缺陷）：抽屉里显示客户**名称**不是编码；转单确认按钮文案是「确认转单」不是「确定」；`getByText('转订单')` 会命中状态标签「已转订单」的子串，必须 `getByRole('button', { name: '转订单', exact: true })`。

### 12.4 测试结果

`QuotationTest` **18 例全绿**（1 min 05 s，真实 PostgreSQL 18 Testcontainers）。覆盖：建单 / 折扣算法 / 折扣边界 / 同物料拒 / 编辑与删除守卫 / 无规则审批 / 驳回回草稿清审批痕 / 过期不能提交 / 空有效期永不过期 / 转单全继承 / 报价总额 ≡ 订单总额 / 只能转一次 / 转单守卫 / 终态 / 不出现在 open-items / 不占信用 / 列表筛选 / 入参校验。

累计 **52 类 / 451 例**。

首轮曾 3 例 ERROR（`TRUNCATE ... I/O error`、`CannotGetJdbcConnection`），查明是同机并发（`jxf-boot/asura-test` 与 `yichen-pay` 同时跑 Testcontainers，坑 50），等对方结束后原样重跑即全绿，代码未改。

### 12.5 浏览器回归

`yichen-drama/e2e/m48-check.mjs`，**43 项全 OK**：侧栏「销售报价单」入口（坑 49 三处齐改的验证点）、列表 9 个列头、已转单行显示订单号与「已转订单」、过期行「过期 7 天」红标签、「只看未结」与「只看已过期」两个布尔筛选、详情抽屉（客户名 / 转单号 / 明细折扣列）、新建弹窗（信用软提示含「报价不占用信用额度」、折后单价 22.5000 与金额 ¥90.00 自动算）、保存 → 提交 → 批准 → 转订单全链路、二次转单按钮消失、订单页「来源报价」列显示报价单号；**0 `pageerror`、0 接口 `code≠0`**。

截图：`docs/images/m48-list.png`、`m48-form.png`、`m48-detail.png`、`m48-order-source.png`。
