# M146 价税模式：单据级「含税 / 不含税」录入口径

> **已交付（2027-01-02，Flyway v110）**：§8 四项口径按推荐项全部采纳，实测见 §9。现状数字取 `yichen_erp`、`2027-01-02`、Flyway **v109**（交付前）。
> 目标：让业务员能按「**不含税单价 + 税额另加**」录入单据，而不是只能拿含税价倒算。这是 M144（进项税）/ M145（销项税）之后暴露的最后一个口径缺口——金额能拆对了，但**录入侧的单价到底含不含税，系统没有表达**。

## 1 现状（真机证据）

**全系统只有「价内」一种口径，且单价一律是含税单价**：

| 事实 | 真机值 |
|------|--------|
| `sales_order_item` 行数 / 有 `tax_rate` 的行 | **76 / 1**（唯一一行是 M145 真机造的样例），金额合计 **20,108,471.0010** 全含税 |
| `sales_delivery_item` 行数 / 有税率的行 | **38 / 1**，金额合计 **20,006,670.0000** |
| `purchase_order_item` 行数 / 有税率的行 | **87 / 2**，金额合计 **926,359.5400** |
| `purchase_receive_item` 行数 / 有税率的行 | **37 / 2**，金额合计 **66,455.3000** |
| `tax_mode` / `price_mode` 列 | **任何表都没有**（`sales_order` / `purchase_order` 头只有 `total_amount`） |
| 单价语义 | `amount = quantity × price`（`SalesOrderService:483`、`PurchaseOrderService:608`、`SalesDeliveryService:188`、`PurchaseReceiveService:181`）→ **`price` 是含税单价** |
| 拆分入口 | 全局唯一 `TaxSplit.of(amount, rate)`（`yichen-erp-common`），价内公式写死在注释里 |
| 价格来源 | `sal_price_agreement.price` / `pur_price_agreement.price` / `pur_quotation_item.price` / `base_material.sale_price` 均**无税率、无口径标记**，实际都是含税价 |

**结论**：现在若要按「净价 10.00 + 13% 税额」报价，业务员只能填 `11.30`，系统倒算出 `净 1000 / 税 130`。数字对了，但**录入的人没有一个地方能声称「我填的是不含税价」**，事后核对（尤其与客户对账、与供应商比价）时无法自证。

## 2 对标

| 系统 | 对应概念 | 本设计取舍 |
|------|---------|-----------|
| SAP | 条件类型 + 税码 `MWSKZ`；条件金额默认**净价**，税由税码单独算；单据层有「价格含税」标识（`PR00` 的 `KZBZG`） | 取「单据级开关」，不取条件类型体系 |
| Oracle EBS | `ZX` 税 regime + 价格列表带 `INCLUDE_TAX_FLAG` | 取「单据级」；价格列表的 flag 留到后续 |
| 用友 / 金蝶 | 单据头「报价含税」勾选，价税合计自动换算 | **主要对标对象**：中小企业最熟悉这个交互 |
| Odoo | `tax_included` 在产品/税上配置，单据继承并允许覆盖 | 取「允许单据覆盖」；不做到产品级双价 |

## 3 口径（D1~D12）

- **D1 `amount` 语义永不变**：任何模式下 `amount` 都是**含税合计**。这样应收 / 应付 / 账龄 / 信用敞口 / 资金计划 / 结算 / 凭证模板 / 毛利 / 资负表**一行代码都不用改**——M144/M145 建立的「`amount` 稳定、派生列只增不改」不变量继续成立。
- **D2 模式承载点 = 单据头 + 行快照**：`tax_mode VARCHAR(12)`，取值 `INCLUSIVE`（默认，含税）/ `EXCLUSIVE`（不含税）。
  - 单据头：`purchase_order`、`sales_order`（一张单一个口径）
  - 行快照：`purchase_order_item` / `sales_order_item` / `purchase_receive_item` / `sales_delivery_item` / `purchase_return_item` / `sales_return_item` / `pur_subcontract_receipt_item`
  - **行为什么也要存**：出库/入库行从订单行继承、退货行从来源行继承；只存头就得每次回查上游单据，上游被改/删就断链（与 `tax_rate` 快照同理，坑 267）。
- **D3 单价语义随模式**：`price` = 该行录入单价，`INCLUSIVE` 时是含税价、`EXCLUSIVE` 时是不含税价。**不做「price 永远含税」的折中**——那样价外模式只是显示层把税额另加一次，业务员仍然填含税价，等于没做。
- **D4 拆分公式两套，恒等式同一**：
  - 价内：`net = round(amount / (1 + r), 4)`，`tax = amount − net`（现有 `TaxSplit.of`，不改）
  - 价外：`net = quantity × price`（4 位），`tax = round(net × r, 4)`，`amount = net + tax`
  - 两者都必须满足 `net + tax == amount`（坑 35：凭证每条分录要有唯一正数金额；坑 42：金额比较容差按界面精度 0.01）
- **D5 `TaxSplit` 只加不改**：新增 `ofExclusive(net, rate)`；`of(amount, rate)` 的语义与实现**保持原样**——它已被 M144/M145 共 30 例测试锁死，动它会连带影响已交付行为。
- **D6 历史数据零迁移**：`tax_mode` 列 `DEFAULT 'INCLUSIVE' NOT NULL`，历史单据自动落到价内口径（与真机 76/38/87/37 行全是含税价一致），读取侧不需要兜底分支。
- **D7 下游继承，不设二级开关**：入库/出库行 `tax_mode` 取来源订单行；退货行取来源入库/出库行；**委外收货固定 `INCLUSIVE`**（加工费报价习惯含税，且委外收货没有订单行可继承）。
- **D8 价格来源一期统一按含税价处理**：客户价格协议 / 供应商价格协议 / 报价单 / 最近采购价 / 物料参考价**一律视为含税价**（这是真机事实），价外单据取价时按行税率倒算净单价 `net = round(gross / (1 + r), 4)`；行上 `agreement_price` 保留原料含税快照，前端「来源」列在价外模式下标注「协议价（含税折算）」。**本期不给价格表加 `price_mode`**（要改 4 张表 + 4 个页面 + 取价器分支，收益不抵成本）。
- **D9 前端交互 = 单据级切换器 + 换算单价**：订单弹窗行区上方加「金额口径：含税 / 不含税」切换（默认含税）。**切换时换算单价、保持行金额不变**：100 × 11.30（含税）↔ 100 × 10.00（不含税），金额都还是 1130.00。合计条按模式换文案：含税模式「含税 ¥1,130.00 · 其中税额 ¥130.00」；不含税模式「不含税 ¥1,000.00 + 税额 ¥130.00 = ¥1,130.00」。
- **D10 校验**：`tax_mode` 只允许两个值（其它值报 `PARAM_ERROR`，提示含「价内」/「价外」）；行税率仍按 0~1 校验（沿用 M145）。
- **D11 关账检查不新增**：两个既有 `TAX_SPLIT_INCONSISTENT`（finance 查应收、sales 查出库行）判的是 `net + tax == amount`，价外模式同样满足；模式与上游不一致由「继承 + 快照」保证，手工改库的后果由这两个检查兜底。
- **D12 不做**：价格表 `price_mode`、产品级双价、行级混口径、税额手工覆盖、免税/简易计税等税收优惠、报价单自身加模式、MES 侧（MES 不含价格与税额）。

## 4 影响面

**要改（9 个后端 + 5 个前端 + 1 迁移）**

| 层 | 文件 | 动作 |
|----|------|------|
| 迁移 | `V110__tax_mode.sql` | 9 张表加 `tax_mode VARCHAR(12) DEFAULT 'INCLUSIVE' NOT NULL` |
| common | `TaxSplit` | 新增 `ofExclusive(net, rate)`，`of` 不动 |
| purchase | `PurchaseOrder` / `PurchaseOrderItem` / `PurchaseOrderRequest` / `PurchaseOrderService.saveItems` | 头 + 行落 `tax_mode`；拆分按模式分支 |
| purchase | `PurchaseReceiveService.create` / `PurchaseReturnService` | 行继承来源行模式；拆分按模式分支 |
| purchase | `PurSubcontractReceiptService` | 固定 `INCLUSIVE` |
| sales | `SalesOrder` / `SalesOrderItem` / `SalesOrderRequest` / `SalesOrderService.saveItems` | 同采购 |
| sales | `SalesDeliveryService.create` / `SalesReturnService` | 同采购 |
| ui | `views/purchase/PurchaseOrder.vue`、`views/sales/SalesOrder.vue` | 口径切换器 + 单价换算 + 合计条文案 |
| ui | `views/purchase/Receive.vue`/`Return.vue`、`views/sales/Delivery.vue`/`Return.vue` | 详情显示口径（「含税单价」/「不含税单价」标签） |
| ui | `api/purchase.ts`、`api/sales.ts` | 头 + 行类型加 `taxMode` |

**不改**（这是 D1 的价值）：`ArapService`、账龄、信用敞口、资金计划、结算/核销、`ProductionVoucherPoster` 等所有凭证模板、毛利 SQL、资负表、两个 `TAX_SPLIT_INCONSISTENT` 检查、MES 全仓。

## 5 判据（验收时要能逐条指出来）

1. 同一笔业务两种录入**等价**：`100 × 10.00 @13%（价外）` 与 `100 × 11.30 @13%（价内）` 得到完全相同的 `net 1000 / tax 130 / amount 1130`。
2. 价外模式下 `net = quantity × price` 是**精确等式**（不带任何除法），`tax = round(net × r, 4)`，`amount = net + tax`。
3. 价内模式行为与 M144/M145 **逐位一致**（`SalesOutputTaxTest` / `PurchaseTaxTest` 30 例不许有任何一个数字变化）。
4. 历史单（`tax_mode` 落库为 `INCLUSIVE`）在任何页面上显示与改之前一模一样。
5. 部分出库不产生税额尾差累积：价外 100 件 @10.00 分两次各 50 → 两次 `tax` 各 65，合计 130，与整单一致。
6. 价外单的协议价来源可见：来源列显示「协议价（含税折算）」，`agreement_price` 仍是原料的 11.30。
7. 切换口径**不改变金额**：含税 11.30 → 切到不含税 → 单价 10.00、金额仍 1130.00、税额仍 130.00。
8. 非法 `tax_mode` 报 `PARAM_ERROR`，提示里含「价内 / 价外」。

## 6 反向验证计划（R1~R6，每条改一处 → install 模块 → 跑单方法 → 记录红 → 恢复 → 重装，坑 263/268）

| # | 改坏点 | 预期变红的用例 |
|---|--------|--------------|
| R1 | `ofExclusive` 把 `tax` 写成 `round(amount × r / (1+r))` 并让 `net` 不回填 | 恒等式用例（`net + tax != amount`） |
| R2 | 让价外单据仍走 `TaxSplit.of`（分支漏写） | 等价用例（净额变成 884.96） |
| R3 | 出库行不继承 `tax_mode`、总按 `INCLUSIVE` 拆 | 价外出库 `net` 用例 |
| R4 | 前端切口径时不换算单价（只改解释） | e2e「切换后金额不变」 |
| R5 | 退货行不继承来源行 `tax_mode` | 退货红冲金额用例 |
| R6 | 价外取价不折算（把含税协议价 11.30 当净价用） | 协议价来源 + 金额虚高 13% 的用例 |

## 7 与 M144 / M145 的关系

```
M144 采购进项税（价内拆分 + 2221-01）  →  M145 销售销项税（价内拆分 + 2221-02）  →  M146 价税模式（录入口径可切）
      ↑ amount 含税、net/tax 派生              ↑ 同一套 TaxSplit                     ↑ 只改「price 怎么解释」，amount 仍含税
```

M146 是「录入侧」的最后一块：前三步解决「钱拆得对不对」，这一步解决「业务员说的话系统听得懂吗」。做完之后增值税主线（税率承载 → 价税分离 → 进项/销项记账 → 录入口径）完整闭环，剩下的都是税收优惠类扩展（免税、简易计税、差额征税），不属于中小企业核心流程，不排期。

## 8 待确认的口径（已于 2027-01-02 按推荐项全部采纳）

1. **模式放在单据级（一张单一个口径），不放行级**——是否接受？行级更灵活，但会让「同一张单混口径」出现，对账与报表解释成本陡增，且 SAP/用友默认也是单据级。
2. **价格表统一按含税处理、价外单取价时折算（D8）**——是否接受？备选是给 4 张价格类表加 `price_mode`，成本和风险都翻倍，且真机 76/87 行单价全是含税，看不出需要。
3. **切换口径时换算单价、金额不变（D9）**——是否接受？另一种是「单价数字不动、金额跟着变」，那会让误点切换直接改掉订单金额，我不推荐。
4. **委外收货固定含税、不开开关（D7）**——是否接受？委外收货没有订单行可继承，且加工费报价在国内习惯谈含税。

推荐全部采纳推荐项。若第 2 项你希望「价格表也带口径」，本期会拆成 M146（单据模式）+ M147（价格口径）两轮，不要混在一轮里。

## 9 交付实测（2027-01-02）

### 9.1 单元测试：16 例全绿

`yichen-erp-admin/src/test/java/com/yichen/TaxModeTest.java`

| 分组 | 用例 | 锁住的判据 |
|------|------|-----------|
| 1 算术 | `exclusiveSplitMath`、`exclusiveAndInclusiveAreEquivalent`、`exclusiveNetEqualsQtyTimesPrice`、`invalidModeRejected` | 判据 1 / 2 / 8 |
| 2 销售链路 | `exclusiveOrderNetAndTax`、`exclusiveDeliveryVoucherAndReceivable`、`partialDeliveryKeepsTaxExact`、`returnInheritsExclusiveMode` | 判据 1 / 5，D5 / D6 |
| 3 采购链路 | `purchaseExclusiveReceiptVoucherAndPayable`、`purchaseReturnInheritsMode` | 判据 1，D6 |
| 4 历史兼容 | `legacyOrderFallsBackToInclusive` | 判据 4 |
| 5 自动取价折算（D8） | `exclusiveAutoPriceConvertsGrossToNet`、`exclusiveManualPriceNotConverted`、`inclusiveAutoPriceKeepGross`、`purchaseExclusiveAutoPriceConvertsGrossToNet` | D8 |

与 M144/M145 合并回归 **46 例全绿**（`TaxModeTest` 16 + `SalesOutputTaxTest` 16 + `PurchaseTaxTest` 14），判据 3 成立。

**历史行兜底**：M144 之前的行 `tax_rate IS NULL` 时按「无税」拆（`net = amount`、`tax = 0`、全额进收入），`legacyOrderFallsBackToInclusive` 锁死 —— 不去物料表现取税率，否则历史单据金额会随物料税率漂移。

### 9.2 反向验证 R1~R6：六条全部实测变红并恢复复绿

| # | 改坏点 | 实测变红用例 |
|---|--------|-------------|
| R1 | `TaxSplit.ofExclusive` 的 `net` 返回含税总额、`tax` 用内含除法 | `exclusiveSplitMath`、`exclusiveAndInclusiveAreEquivalent` |
| R2 | 销售 `saveItems` 价外分支漏写（恒走 `TaxSplit.of`） | `exclusiveAndInclusiveAreEquivalent`、`exclusiveNetEqualsQtyTimesPrice` |
| R3 | `SalesDeliveryService` 行口径固定 `INCLUSIVE` | `exclusiveDeliveryVoucherAndReceivable`、`partialDeliveryKeepsTaxExact` |
| R4 | 前端 `onModeChange` 不换算单价（只切模式） | e2e 3 条：`切不含税：单价换算成 10.0000`（→11.3）、`切不含税：金额仍 1,130.00`（→**1,276.90 / 税 146.90**，即价外金额虚高 13%）、`价外合计条` |
| R5 | `SalesReturnService` 行不继承来源行口径 | `returnInheritsExclusiveMode`（`expected EXCLUSIVE but was INCLUSIVE`） |
| R6 | 销售/采购取价折算同时按 `false` | `exclusiveAutoPriceConvertsGrossToNet`、`purchaseExclusiveAutoPriceConvertsGrossToNet` |

### 9.3 真机验收（后端 18080 换 M146 jar，Flyway v110）

| 单据 | 输入（价外） | 结果 |
|------|-------------|------|
| `SO20270102-002` | 100 × 净价 10.00 @13% | 行 `price 10.0 / amount 1130 / net 1000 / tax 130 / mode EXCLUSIVE`，头 `total 1130 + taxMode EXCLUSIVE` |
| `SO20270102-003`（对照） | 100 × 含税 11.30 @13% | `price 11.3 / amount 1130 / net 1000 / tax 130 / mode INCLUSIVE` —— 与价外单**逐位相同**（判据 1） |
| `SD20270102-002` | 由价外单出库 | 凭证 `PZ20270102-004` 五行：1122 借 1130 / 6001 贷 1000 / 2221-02 贷 130 / 6401 借 1000 / 1405 贷 1000；应收 1130 = 净 1000 + 税 130 |
| `PO20270102-001` | 50 × 净价 10.00 @13% | `total 565`、`mode EXCLUSIVE` |
| `RK20270102-001` | 由价外采购订单入库 | 凭证 `PZ20270102-005` 三行：1405 借 500 / 2221-01 借 65 / 2202 贷 565；`inv_stock.cost_price = 10.0000`（**存货按净单价入账**，判据 2） |
| D8 折算 | 物料 `sale_price = purchase_price = 11.30`，价外开单**不传价** | 行 `price 10.0 / source MATERIAL / net 1000 / tax 130 / amount 1130`；验后已复位为 `NULL` |

价外出库建单时曾因库存仅剩 70 报 `30001 库存不足`，用 `POST /api/v1/inventory/stocks/adjust`（IN 200 @10.00）补足后审核通过 —— 与口径无关，记录以免误判。

### 9.4 浏览器回归：28 断言全绿

`e2e/m146-tax-mode.mjs`（Playwright + Edge headless，1560×1000，不写库）：

- 销售订单弹窗：默认「含税」→ 100×11.30@13% 金额 1,130.00 / 税 130.00 → 切「不含税」**单价换算成 10**、金额不变、单价列表头变「单价(不含税)」、合计条变「单价不含税 · 不含税 ¥1,000.00 + 税额 ¥130.00」→ 切回含税单价回到 11.30、金额仍 1,130.00（判据 7）
- 详情抽屉：价外单 `单价(不含税)` + `净 1,000.00` + 税额 130.00；出库详情标签「单价不含税」（出库/入库/退货**头表没有 `tax_mode` 列**，口径只能读行快照）；价内退货 `XT20270102-001` 标签仍是「单价含税」（不许被误标）
- 采购订单弹窗同构：11.30 → 切不含税 → 10.0000、金额仍 1,130.00
- 接口对账：头 `taxMode=EXCLUSIVE`、行 `1000 + 130 = 1130`、`net = quantity × price`、`tax = net × 13%`
- 页面报错 0、接口 `code≠0` 0

### 9.5 落地文件清单

| 层 | 文件 |
|----|------|
| 迁移 | `V110__tax_mode.sql`（`purchase_order` / `sales_order` 头 + 8 张行表共 10 处 ALTER，2 个 CHECK） |
| 公共 | `common/util/TaxMode.java`（新增，`INCLUSIVE`/`EXCLUSIVE`，`normalize` 大小写不敏感、非法抛 `IllegalArgumentException`）、`common/util/TaxSplit.java`（新增 `ofExclusive`，`of` 未改） |
| 实体 | 销售 `SalesOrder` / `SalesOrderItem` / `SalesDeliveryItem` / `SalesReturnItem`；采购 `PurchaseOrder` / `PurchaseOrderItem` / `PurchaseReceiveItem` / `PurchaseReturnItem` / `PurSubcontractReceiptItem` |
| DTO | `SalesOrderRequest`、`PurchaseOrderRequest`（头级 `taxMode`） |
| 服务 | `SalesOrderService`（含 D8 折算）、`SalesDeliveryService`、`SalesReturnService`、`PurchaseOrderService`（含 D8 折算）、`PurchaseReceiveService`、`PurchaseReturnService`、`SubcontractService`（委外固定 `INCLUSIVE`） |
| 测试 | `TaxModeTest`（16 例） |
| 前端 | `views/sales/SalesOrder.vue`、`views/purchase/PurchaseOrder.vue`（口径切换器 + 单价换算 + 动态列名）、`views/sales/{Delivery,Return}.vue`、`views/purchase/{Receive,Return}.vue`（详情口径标签）、`api/{sales,purchase}.ts`（类型） |
| e2e | `e2e/m146-tax-mode.mjs`（28 断言，截图落 `e2e/m146/`） |
