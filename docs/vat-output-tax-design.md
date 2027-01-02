# M145 增值税（二期）：销售销项税与价税分离收口

> **已交付（M145，迁移 `V109`）**。真机数字取 `yichen_erp`、`2027-01-02`、Flyway **v109**。实测与反向验证见 §9。
> 目标：把销售侧的收入也拆成「不含税收入 + 销项税额」，销项税记进 `2221-02`；同时把 M140 销售毛利的收入侧换成净额——**M144 之后成本是净额、收入是含税，毛利被系统性高估一个税点，这个口径差不能长期存在**。

## 1 现状（真机证据）

**销项税一分没记过，收入全是含税口径**：

| 事实 | 真机值 |
|------|--------|
| `2221-02 应交增值税-销项税额` 凭证 | **借 0 / 贷 0**（M144 只建了科目，没有任何写入点） |
| 已审核销售出库 | 33 张 / 37 行，行金额合计 **20,005,540.0000** |
| 已审核销售退货 | 3 张，行金额合计 **400.0000** |
| `6001 主营业务收入` | 贷方净额 **11,380.0000**（其余已被期结转平） |
| `fin_receivable` | 合计 **16,548.0000**，已结 1,978.0000 |
| `sales_delivery_item` / `sales_order_item` / `base_customer` 的 tax 列 | **0 个**（`information_schema.columns` 三查全 0） |
| M144 已建成 | `base_material.tax_rate`、`2221-01` / `2221-02`、`TaxSplit`、`TAX_SPLIT_INCONSISTENT` 检查 |

**三个具体后果**：

1. **毛利高估一个税点**：`SalesGrossMarginMapper.outboundLines` 取 `COALESCE(d.amount, 0) AS revenue`（**含税**），`cost` 是 `cost_amount`（M144 起**净额**）。13% 税率下，一行含税 1130 / 净成本 1000 的生意，报表写「收入 1130、毛利 130、毛利率 11.5%」，真值是「收入 1000、毛利 0、毛利率 0」。M140 设计里那句「与经营利润表的毛利天然不相等」原本指的是期末成本调整，**M144 之后又多了一层口径差**。
2. **利润表少一块**：`6001` 记含税，`2221-02` 空着——利润表（M51）的营业收入虚高，与「资负表应交税费」对应不上（税金本该走负债，现在被混在收入里）。
3. **收入三处口径不一致**：`6001`（含税）、`fin_receivable.amount`（含税，正确——客户欠的就是含税总额）、毛利报表（含税）。只有应收是「对的」，因为它的语义就是含税总额。

## 2 对标

| 系统 | 做法 | 我们取哪一段 |
|------|------|--------------|
| SAP | `VKOA` 收入科目确定 + `MWSKZ` 税码，出库开票时 `BSX`/`WRX` 之外单列销项税行 | 只取「销售单据行带税码/税率，凭证单列销项税行」 |
| Oracle EBS | `AR` 发票行 `tax_rate_code`，`ZX` 税额行；价内/价外由 `tax_rate_code` 的 `tax_inclusive` 标志决定 | 取「价内标志」，但不做「一码多率」的税务引擎 |
| 用友 / 金蝶 | 销售发票「价税合计 / 不含税金额 / 税额」三栏，凭证 `贷 主营业务收入 净额 / 贷 应交税费-销项税额 税额 / 借 应收账款 合计` | **凭证三行结构完全照此** |
| Odoo | `sale.order.line` 有 `tax_id`，发票行 `price_subtotal` / `price_tax` / `price_total` 三列 | 取「三列并存」的数据形状（与我们 D3 相同） |

中小企业只需要「商品税率 → 单据快照 → 凭证拆三行 → 报表看净额」，不需要多税码、税目、免税备案、跨地区税率。

## 3 口径决策（D1~D14）

- **D1 历史不重算**：与 M144 一致。历史 `net_amount` / `tax_amount` 保持 NULL，读取侧兜底（`TaxSplit.ofRow`：税 0、净=合计）。反做 33 张出库 + 3 张退货 + 几百张凭证的代价远超收益。
- **D2 税率承载点 = `base_material.tax_rate`（M144 已建）→ 销售订单行快照 → 出库行继承订单行 → 退货行继承来源出库行**。**不新增客户级税率**：销项税率由商品决定（13% 货物 / 9% 运输 / 6% 服务），客户维度只影响「开不开票」，那是开票模块的事。报价单（M48）表不加税率列——转订单时统一走 `SalesOrderService.saveItems` 按物料快照，避免两处各存一份。
- **D3 `amount` 语义不变（仍含税）**，新增 `net_amount` / `tax_amount`，落在 `sales_order_item` / `sales_delivery_item` / `sales_return_item` / `fin_receivable` 四处。**「含税总额」这个语义是应收、账龄、信用、资金计划的共同基础，一分都不能动**（坑 54：履行口径与风险口径分开算）。
- **D4 价内拆分，直接复用 M144 的 `TaxSplit`**：`net = round(amount/(1+rate),4)`、`tax = amount − net`。**不新建工具、不重写公式**（同一件事写两遍必然分叉，坑 236/D12）。
- **D5 出库凭证拆成两组五行**（税率 0 时四行）：
  - 收入组：`借 1122 应收账款 含税` / `贷 6001 主营业务收入 净额` / `贷 2221-02 应交税费-销项税额 税额`
  - 成本组：`借 6401 主营业务成本 / 贷 1405 库存商品`（金额不变——M144 起 `cost_amount` 已是净额，本期不动）
  - 税额行同样要 `signum() > 0` 才加（坑 35）。
- **D6 退货凭证反向**：`借 6001 净额` / `借 2221-02 税额` / `贷 1122 含税`；成本回冲 `借 1405 / 贷 6401` 不变。税率取**原出库行快照**，不重取物料当前值（与 M144 退货同理，R5 反证锁）。
- **D7 `fin_receivable.amount` 仍含税，另加 net/tax 两列；退货必须同步回减净税**——这是 M144 真机踩过的坑 265（退货只冲 `amount`，`net + tax ≠ amount`，关账检查立刻报差）。本期**一次做对**：`ArapService.reduceReceivable` 加「净额 / 税额」两个可选参的 7 参重载，退货侧按**出库单粒度**汇总（`netByDelivery` / `taxByDelivery`）后一起回减。结算、账龄（M50）、信用敞口（M47）、资金计划（M143）读 `amount`，**一行不改**。
- **D8 发票模块不动**：本仓 `fin_invoice` 是**采购**发票校验（三单匹配 M12-L），销售发票不在本仓（在商城/开票模块）。D8 与 M144 对称。
- **D9 M140 销售毛利改用净额收入（本期核心收益）**：`SalesGrossMarginMapper` 两处 `revenue` 改为「优先 `net_amount`、NULL 兜底 `amount`」——出库行 `COALESCE(d.net_amount, d.amount, 0)`、退货行 `-COALESCE(r.net_amount, r.amount, 0)`。页面列名改「收入（不含税）」，说明里写明「M145 起为净额，历史行为含税兜底」。**只有这一处**：`SalesPromiseReportService`（履约分析 M141）不看金额、`CreditReleaseService`（M46）看 `amount`，都不动。
- **D10 数据完整性守卫**：沿用 `TAX_SPLIT_INCONSISTENT`，新增两个实现——`ReceivableTaxSplitInconsistentCheck`（查 `fin_receivable`）、`DeliveryTaxSplitInconsistentCheck`（查 `sales_delivery_item`）。**同 code 不同 module**（M144 已实证合并成一条展示），WARN、容差 0.01（坑 42）。它防的是「以后有人新增写入点忘了拆」，与 M144 的两个实现同族。
- **D11 页面不新增、不加权限码**：销售订单页加「税率」列（可填，留空按物料）、出库/退货详情加「含税金额 / 其中税额 / 不含税金额」、毛利页列名与说明调整。全是既有页面字段扩展。
- **D12 统一走 `TaxSplit`**（同 M144 D12）。
- **D13 与 M144 的对称边界**：`amount` 语义、`TaxSplit` 公式、历史兜底、关账检查四件事必须与采购侧**完全同构**——两边不一致会让「同一个物料买进卖出」的税额对不上，报税时最难看。差异只有一处：采购是**进项（借方）**、销售是**销项（贷方）**。
- **D14 一期仍只做价内拆分**：`amount` 视为含税总额。国内的销售报价习惯在中小企业里两种都常见（报价单不含税 + 税额另加也很普遍），但**一期只做价内**，理由与 M144 相同：一次只改一个维度，且价外模式会改变「单价」的语义（`销售订单页填的单价到底含不含税`），必须单独做「单据税率模式（价内/价外）」——留 M146。

## 4 影响面

| 层 | 文件 |
|----|------|
| 迁移 | `V109__vat_output_tax.sql`：`sales_order_item` / `sales_delivery_item` / `sales_return_item` 各加 `tax_rate` / `net_amount` / `tax_amount`；`fin_receivable` 加 `net_amount` / `tax_amount`。**不加科目**（`2221-02` 已在 V108）、不加权限码 |
| 后端修改 | `SalesOrderService.saveItems`（税率快照 + 0~1 校验）、`SalesDeliveryService`（继承税率 + 收入组三行 + 应收 net/tax + 按净额汇总）、`SalesReturnService`（继承出库行税率 + 反向三行 + 按出库单粒度净税回减）、`ArapService.ensureReceivable`（落 net/tax）、`ArapService.reduceReceivable`（7 参重载）、`SalesGrossMarginMapper`（两处 revenue）、`SalesGrossMarginService`（口径说明常量） |
| 后端新增 | `finance/.../service/check/ReceivableTaxSplitInconsistentCheck.java`、`sales/.../service/check/DeliveryTaxSplitInconsistentCheck.java`、两个 mapper 各加 `@Select selectTaxSplitInconsistent()` |
| 前端 | `views/sales/Order.vue`（行税率可编辑 + 税额列 + 合计含税额）、`Delivery.vue` / `Return.vue`（详情三项）、`views/report/SalesGrossMargin.vue`（列名 + 说明）、`api/sales.ts` 类型、`styles/theme.css` 已备 `.doc-total__sub` / `.cell-sub` |
| 测试 | `SalesOutputTaxTest`（新建，预计 14~16 例）；受影响回归：销售出库 / 退货 / 毛利 / 履约 / 信用 / 账龄 / 资金计划 / 资负表 / 利润表 / 关账 / 核心业务流 |
| e2e | `e2e/m145-sales-output-tax.mjs` |
| 不做 | 价外税（M146）、销售发票与开票（不在本仓）、客户级税率、税务申报表、`MES` 侧（MES 不回执金额） |

## 5 判据（写完就要能过）

1. 价内拆分不变量：任意 `amount` / `rate` 组合都满足 `net + tax = amount`，且 `tax ≥ 0`；尾差样本 `99.99 @ 13% → tax 11.5033`（与采购侧同一断言值）。
2. `rate = 0` 或空 → `tax = 0`、`net = amount`，收入组**只有两行**（不产生 0 金额税额行）。
3. 出库审核凭证：收入组三行 + 成本组两行，`1122` 借 = `6001` 贷 + `2221-02` 贷，整体借贷平衡。
4. `fin_receivable.amount` 仍等于出库行 `amount` 之和（含税），`net_amount` / `tax_amount` 之和分别等于净额 / 税额。
5. 退货红冲后 `6001` 冲减**净额**、`2221-02` 冲减**税额**、`1122` 冲减**合计**，且**应付/应收行 `net + tax` 仍等于 `amount`**（坑 265 的正面断言）。
6. 历史行（`net_amount IS NULL`）在凭证、毛利、报表里按「税 0 / 净=合计」显示，不报错、不显示 `null`。
7. 关账检查 `TAX_SPLIT_INCONSISTENT` 在数据正确时 `passed`；人为改一行应收 / 出库行的 `tax_amount` → `failed` 并点单号。
8. 账龄（M50）、信用敞口（M47）、资金计划（M143）、结算（M101）数字与 M145 之前**完全一致**（它们读 `amount`）。
9. **M140 毛利在同一区间内的收入合计 = `6001` 该区间发生额（剔除 `PERIOD_CLOSING`）**，误差容差 0.01；改之前两者差一个税额（真机可用 M144 之后的出库单验证）。
10. `2221-02` 贷方余额进资负表「应交税费」，且 `totalAssets = 负债 + 权益` 仍成立、`unmapped` 为空。
11. 物料改税率不影响已下单行（快照生效）；无税率物料出库走两行收入组。
12. 存货估值与 `1405` 余额在 M145 前后**不变**（成本侧没动，本期只动收入侧）。

## 6 反向验证计划（每条都要实测变红再恢复）

- **R1 把 `TaxSplit.of` 写成价外（`tax = amount × rate`，收入侧复用同一个方法）**：`99.99 @ 13%` 的 `tax` 会变 13.00 而非 11.5033 → 判据 1 红。
- **R2 出库收入组仍按 `amount` 记 `6001`（不拆税行）**：`6001` 贷方 = 含税，判据 3/9 红（毛利收入与利润表收入同时虚高）。
- **R3 让 `tax = 0` 也生成销项税行**：`FinanceService.post` 以「每条分录必须有正数金额」抛错 → 判据 2 红（**断言异常不是静默**，与 M144 R2 同款）。
- **R4 退货不同步回减应收净税**：`reduceReceivable` 只冲 `amount` → 应收 `net + tax ≠ amount`、关账检查红（**M144 的真机缺陷在这里主动复现一次**，证明这条守卫真的会响）。
- **R5 退货行税率重取物料当前税率**（改物料税率 6% 后再退）→ 判据 5 红（`2221-02` 留残额）。
- **R6 `SalesGrossMarginMapper` 收入仍取 `amount`**：判据 9 红（毛利收入比 `6001` 多一个税额）。
- **R7 `TaxSplit.ofRow` 去掉 null 兜底** → 判据 6 红（历史行出现 `null` 或 NPE）。

恢复后一律 `mvn -o -q -Dmaven.test.skip=true install -pl <被测模块>` 再跑批量（坑 263）。

## 7 与既有里程碑的关系

- **M140 销售毛利**：本期把它从「成本净额 + 收入含税」改成两边都净额，**毛利率从此可按真值解释**；但仍不含期末成本调整（M105/M129 的差异不分摊到出库行），D8 的说明继续保留。
- **M141 销售履约分析**：只看数量与日期，不涉金额，不动。
- **M47 信用敞口 / M46 信用释放**：读 `fin_receivable.amount`（含税），**这是对的**——客户欠的就是含税总额，销售额度占用不该按净额放（与坑 54 同判据：风险口径不认净额）。
- **M50 账龄 / M143 资金计划 / M101 收付款批**：读 `amount`，不动。
- **M12-L 采购发票校验**：采购侧已完成（M144），本期不涉。
- **M144 采购进项税**：本期是它的镜像。两侧共同的判据是「`amount` 语义不变、派生列只增不改」。
- **M39 固定资产**：资产入账应不含税，仍未做（M144 已记遗留）。

## 8 待确认的口径（请拍板）

1. **税率承载点用物料税率**（D2）是否接受？备选是「客户级默认税率」（同一物料卖给不同客户不同税率），但那会让「税率跟商品走」的常识失效，且要新增客户字段与页面。
2. **一期仍只做价内**（D14）是否接受？如果你的销售报价单实际是「不含税单价 + 税额另加」，那本期应当先做「单据税率模式（价内/价外）」再做销项税，方向会不同。
3. **毛利改用净额**（D9）是否接受？这会让你现在看到的毛利率整体下降一个税点（同一批数据，历史行按含税兜底、新行按净额，会有一段时间「新旧混算」）——这是口径切换的必然，不是 bug。
4. **历史不重算**（D1）是否接受？重算代价是反做 33 张出库 + 3 张退货 + 全部凭证，并作废已出报表。

推荐全部采纳推荐项（与 M144 完全对称），这样采购与销售两侧的税额才能对上。

> **2027-01-02 已采纳**：用户以「继续」默认采纳上述四项推荐项（物料承载税率、一期只做价内、毛利改净额、历史不重算），未提异议，故 D1~D14 按推荐口径落地，无方向反转。

## 9 实测（2027-01-02，V109）

### 9.1 单元与集成测试

`SalesOutputTaxTest` **16 例全绿**：`TaxSplit` 复用与尾差（`99.99 @ 13%` → `net 88.4867 / tax 11.5033`）、订单行快照、显式税率优先与 0~1 校验（`PARAM_ERROR`，提示含「0~1」）、出库行继承（物料事后改 6% 不影响既有行）、出库凭证五行、应收含税 + 净税、零税率物料四行凭证、退货三行红冲 + 来源税率、退货应收 `791/700/91` + 关账绿、物料改税率后退货仍 13%、毛利收入净额 + 历史行兜底 1130、篡改应收税额后关账红、历史行三列 NULL 不误报，以及两条兜底用例 `legacyDraftDeliveryFallsBackToZeroTax`（M145 前建单、M145 后首次审核 → `ofRow` 兜底出四行凭证）与 `legacyDeliveryReturnFallsBackToZeroTax`（历史出库行退货按税 0 兜底，应收 `791/661/130`）。

### 9.2 反向验证（R1~R7，每条改一处 → install 模块 → 跑单方法 → 记录红 → 恢复 → 重装）

| # | 改坏点 | 变红的用例 | 报错摘要 |
|---|--------|-----------|---------|
| R1 | `TaxSplit.of` 换成价外公式 | `taxSplitReusedFromCommon` | 净额 = 113/1.13 与期望不等 |
| R2 | 收入组 `6001` 记含税 `revenue` | 两例在 `fixture` | `借贷不平衡：借 2130 贷 2260` |
| R3 | `if (salesSplit.hasTax() \|\| true)` | `zeroRateMaterialProducesTwoRevenueLines` | `每条分录的借方或贷方必须有且仅有一个正数金额`（坑 35） |
| R4 | `reduceReceivable` 传 `null,null` | 两例 | `净额同步冲到 700` / `净额 1000 − 339`（坑 265 销售侧复现） |
| R5 | 退货税率写死 0.06 | 两例 | 税率快照 0.13 失败 / `6001` 净额 300 失败 |
| R6 | 毛利 SQL 取 `d.amount` | `grossMarginRevenueIsNet` | 收入回到含税 1130 |
| R7 | 删 `TaxSplit.ofRow` 的 null 兜底 | `legacyDraftDeliveryFallsBackToZeroTax` | `NullPointerException: "net" is null` |

R7 第一次**打错层**（打在退货路径上仍绿，因为该路径走 `of` 不走 `ofRow`，且当时 sales jar 还是 R5 版本未重装），恢复后另补一条走 `ofRow` 的用例才得到干净红色——教训见坑 268。

### 9.3 真机链路（18080 / V109）

物料 `TAX-E2E-001`（税率 0.13、库存 140 @ 成本 10、仓 `WH-E2E2`）、客户 `CUS-E2E`。建单 100 × 11.30（含税 1130）：

| 环节 | 数值 |
|------|------|
| 订单行 | `taxRate 0.1300 / qty 100 / price 11.3000 / amount 1130 / net 1000 / tax 130` |
| 出库行 | 同订单行（继承快照） |
| 出库凭证 `PZ20270102-001` | 五行：`1122 借 1130 / 6001 贷 1000 / 2221-02 贷 130 / 6401 借 1000 / 1405 贷 1000` |
| 应收 | `amount 1130 / net 1000 / tax 130` |
| `2221-02` 余额 | **−130**（贷方余额按「贷−借」列示为负） |
| 退货 30 件 | 行 `0.13 / 30 / 339 / net 300 / tax 39 / 成本 300` |
| 退货凭证 | 五行：`1405 借 300 / 6401 贷 300 / 6001 借 300 / 2221-02 借 39 / 1122 贷 339` |
| 退货后应收 | `791 / 700 / 91`（`net + tax == amount` ✓） |
| `2221-02` 余额 | **−91** |
| 关账检查 | `TAX_SPLIT_INCONSISTENT = PASS`（共 14 项，无 WARN 来源本检查） |
| 资负表 | `balanced true / diff 0.0`，应交税费 **−91**（进项 182 借 − 销项 91 贷） |
| 毛利报表 | `totalRevenue 700 / totalCost 700 / gross 0`，与两张凭证的 `6001` 净额（1000 − 300）一致 |

全库 `6001` 累计 4860 是历史含税口径，不能与净额口径直接对比（历史不重算，D1）。

### 9.4 浏览器回归与视觉缺陷

`e2e/m145-sales-output-tax.mjs` 最终 **26 OK / 0 FAIL**（含「税率改 6% 后税额联动 63.96」这条反证，坑 266 口径）。

首轮 21/26 通过，5 条失败全部集中在新建弹窗：脚本按 `input` 序号取输入框，把物料 `el-select` 的搜索框当成了数量框（明细行 td 顺序为 `#0 / 物料1 / 数量2 / 单价3 / 交期4 / 税率5 / 金额6 / 来源7 / 操作8`），改用 `td.nth(2/3/5).locator('input')` 后全绿。

**截图复核发现四处超宽（e2e 只断言 `innerText`，看不到列被挤出可视区）**，全部按「定宽列合计 ≤ 容器可用宽度」重算：

| 位置 | 原值 | 修正后 |
|------|------|--------|
| 销售订单新建弹窗 | 880px，明细 930px（「来源」「操作」被挤出、「交期」截成 `2027-01-d`） | **1020px**，明细 904px |
| 销售订单详情抽屉 | 600px，9 列 804px（右侧单价/金额/税额全在可视区外） | **860px**，9 列 810px（金额列 118px 让「¥1,130.00 / 净 1,000.00」不再折三行） |
| 出库详情抽屉 | 560px，5 列 600px（金额列被挤出） | **720px**，5 列 610px |
| 退货详情抽屉 | 640px，8 列 709px（成本金额被裁） | **920px**，8 列 848px |

顺带把毛利表「毛利率」列 90 → 112px（历史脏数据 `-1150.00%` 原本折成两行）。修正后重跑回归仍 26 OK / 0 FAIL，四张详情截图逐列复核无裁切。

### 9.5 落地文件

后端：`V109__vat_output_tax.sql`、`TaxSplit`（复用）、`SalesOrderItem` / `SalesDeliveryItem` / `SalesReturnItem` / `FinReceivable` 加 `tax_rate` / `net_amount` / `tax_amount`、`SalesOrderRequest`、`SalesOrderService`（`saveItems` 快照）、`SalesDeliveryService`（`create` 继承 + `approve` 收入组三行）、`SalesReturnService`（红冲三行 + `SUBJECT_OUTPUT_TAX`）、`ArapService`（`ensureReceivable` 落净税、`reduceReceivable` 7 参重载）、`FinReceivableMapper`、`SalesDeliveryItemMapper`、`SalesGrossMarginMapper`（两处 revenue 取 `COALESCE(net_amount, amount, 0)`）、`SalesGrossMarginService`、`ReceivableTaxSplitInconsistentCheck`、`DeliveryTaxSplitInconsistentCheck`。

前端：`api/sales.ts`、`SalesOrder.vue`（税率列 / 金额税副行 / 合计税额 / 详情净额税 / `taxOf` `formTax` `detailTax` `rateText` / `refillPrice` 带出物料税率 / 弹窗与抽屉宽度）、`Delivery.vue`（含税·其中税额·不含税三项 + 行税率与税额副行）、`Return.vue`（「含税 · 其中销项税」+ 行净额/税额列）、`SalesGrossMargin.vue`（「收入（不含税）」+ 口径说明加 M145 段）。
