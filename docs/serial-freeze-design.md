# M68 序列号冻结生效（一物一码的「不可动用」）

> 对标 SAP 的 serial number status / Odoo `stock.lot` 的 blocked 状态：一串号被判定不可动用后，
> **任何出库路径都必须拒绝它**，而不是只在选择器里不展示。
> 目标仓：`yichen-erp`（MES 侧无改动，只是选号口自动继承）。

## 1. 现状核实（不是推测，逐条给了代码位置）

| 事实 | 位置 | 结论 |
|------|------|------|
| 序列号 = 数量恒为 1 的批次桶 | `V67__serial_number.sql` 头注释 | 冻结只要拦住「该桶出库」，不必改库存结构 |
| `base_serial.status` 只有 ACTIVE / FROZEN，`changeStatus` 只改状态 | `SerialService.changeStatus:136` | 有冻结入口，但**不记原因**，也不管谁改的（靠审计字段） |
| 出库总入口 `assertSerialOutbound` **只校验「必须给号」** | `InventoryService:797` | **不看 status** → 冻结的件照样能出 |
| 出库调用点：销售出库、采购退货、委外发料、开放平台写接口（MES 出库） | `SalesDeliveryService:282`、`PurchaseReturnService:372`、`SubcontractService:331`、`OpenApiWriteService:145` | 四条业务线都直连 `issueForLine` / `decreaseAtCostForLine` |
| 出库主链收口到 `doDecrease` / `decreaseAtCost` → `assertSerialOutbound` | `InventoryService:273`、`:306` | 销售/委外/退货/调拨/手工其他出库（`decreaseTx`）**全部**经过这里，一处可覆盖 |
| **但盘点盘亏不走上面那条**：`InvCheckService:235` 调 `inventoryService.adjustQtyTx` → `doAdjustQty`，**不调 `assertSerialOutbound`** | `InventoryService:545`、`:552` | 盘亏可以绕过件级守卫；且 SERIAL 物料传 `batch=DEFAULT` 也能直接改数量 → **必须单独挂第二处守卫** |
| M67 的选号查询已排除冻结 | `BaseSerialMapper.selectAvailableForIssue` 注释「额外信任 status='ACTIVE'」 | 选择器层面安全，但这是**展示**过滤，不是**业务**守卫 |
| 老接口 `options` / `selectInStockBatchNos` 未排除冻结 | `BaseSerialMapper:26` | 单据行选择器仍能把冻结件选出来 |
| 销售出库/退货已支持按号 | `SalesDeliveryService:183/282`、`SalesReturnService:540` | **上一轮我建议的「M68 销售出库按号」其实 M65 已做完**，本轮改做冻结 |

**问题一句话**：现在「冻结」只是档案上的一个标签，客户拿到的机器该发还是能发。

## 2. 设计决策

### D1 冻结的语义：不可动用（出库一律拒），但允许查询与解冻

| 动作 | 冻结件是否允许 |
|------|----------------|
| 销售出库、委外发料、采购退货（退给供应商）、MES 领用出库 | **拒绝**（30006，点名序列号与冻结原因） |
| 调拨出库、盘点盘亏、其他出库（报废） | **拒绝** |
| 销售退货回库（客户退回） | **允许**——货已经在客户手上，拒收会让账面与实物脱节；回库后仍是冻结态，待判定 |
| 采购入库、完工入库、期初入库 | 允许（`ensure` 遇到已存在的档案不改 status，冻结不会被入库顺手解冻） |
| 查询、追溯、打印、导出 | 允许 |
| 解冻 | 允许，须写原因 |

理由：冻结表示「这件东西现在不能动」，不是「这件东西不存在」。而**入库**是把东西收进来，不是动用。

### D2 守卫挂两处：出库公共闸 + 账实修正

**第一处 —— `assertSerialOutbound(materialId, batch)`（出库公共闸）**。出库有四条业务线、七八种单据，任一处在自己服务里写「查 status」都必然漏（M67 的 30043–30046 就是逐单据写的，幸而只有领料一条线）。这个方法是所有出库的最后一道公共闸：销售出库、委外发料、采购退货、调拨、手工其他出库（`decreaseTx`）都经过它。

**第二处 —— `doAdjustQty` 的负向分支（盘亏）**。它自己算差异、自己改账面，完全绕过上面那条（`InvCheckService:235`）。所以：
- 负向（盘亏）且物料是 SERIAL：`batch` 必须是具体的号（`DEFAULT` 报「序列号物料盘亏必须逐件指定号」），且该号 `status` 必须 ACTIVE；
- 正向（盘盈）且物料是 SERIAL：同样要求 `batch` 是号（否则会造出无号库存），允许建档（`ensure`），**冻结不影响盘盈**（东西确实多出来了，得先记上账）。

守卫顺序（与坑 154 一致：**先判「不可操作」，再判「字段没填」**）：

1. 物料不按序列号管理 → 直接放行（不查库）
2. 桶名叫 `DEFAULT` → 报「出库必须逐件指定序列号」（既有行为）
3. **查 `base_serial(tenant, material, serial_no = batch)`：不存在 → 报「该件没有档案，先建档或核对号」；`status = FROZEN` → 报 30006 + 冻结原因 + 冻结日期**
4. 放行，走原有扣减

这条决定了本里程碑的边界：**「冻结」要真正生效，必须同时堵住出库与账实修正两条路**——只堵一条，冻结件仍能被一张盘点单悄悄扣掉。

### D3 冻结与解冻必须带原因，落在档案上

`base_serial` 新增两列（不建历史表，见 D8）：

- `status_reason VARCHAR(200)`：当前状态的说明。冻结时是「为什么冻结」，解冻时覆写成「为什么解冻」——**只保留最近一次**，历史留给操作日志。
- `status_changed_at TIMESTAMP`：状态最后一次变化时间；改的人由 `updated_by` 承担（`updateById` 会填）。

接口改为带 body：`POST /base/serials/{id}/status` body `{status, reason}`，`reason` 冻结时**必填**（空白即 10001），解冻时选填。

**不留「无原因冻结」的兼容口子**：前后端同仓同批发布（`yichen-erp-ui` 就在本仓），不存在灰度窗口；保留 query 兼容等于保留一个能绕过「必填」的入口，那就白设计了。老 query 形式直接判 10001（提示改用新接口），前端同批更新。

### D4 选号接口统一排除冻结件

`options` / `selectInStockBatchNos` 加 `base_serial.status = 'ACTIVE'`（与 M67 的 `selectAvailableForIssue` 对齐：以 `inv_stock` 有量为准，再信任档案未冻结）。冻结件在 MES 选号弹窗里直接看不到，用户不需要「选了再被拒」。

**但业务守卫不能只靠这条**（D2 的冻结校验仍然必须做）：选择器是给人看的，接口参数可以被脚本直接传。

### D5 错误码 `30006 SERIAL_FROZEN`

ERP 现有业务码只用到 30005，新增 30006「序列号已冻结，不能出库」。文案要点名：序列号、冻结原因、冻结时间，让业务员一眼知道找谁解冻。

### D6 前端两个落点

1. `views/base/Serial.vue`：冻结/解冻改为弹窗填原因（冻结必填、解冻选填），列表「档案状态」列在冻结 tag 上加 tooltip 显示原因与时间。
2. 出库类页面的选号（`sales/Delivery.vue`、`purchase/Return.vue`、`purchase/Subcontract.vue`、`inventory/*`）：选择器由后端过滤，前端**不加额外文案**——看不到冻结件比看到一条"已冻结"更像正确的产品。

### D7 不做（明确排除）

1. **不建 `base_serial_status_history` 历史表**：状态变更的完整历史留给操作日志；本里程碑只为「当前为什么冻结」这一问服务。
2. **不做批量冻结/解冻导入**：真要批量，先有筛选再谈导入。
3. **不做「冻结件禁止报废」之外的锁定语义**（`locked_qty` 是数量维度的预留，与件级冻结是两件事，不合并）。
4. **不做质量状态（`inspection_status`）与冻结的自动联动**：检验不合格是否自动冻结是**流程**问题，应由质量模块决定，不在库存层硬编码。
5. **不做「冻结时长提醒/超期自动解冻」**：自动解冻比不冻结更危险。
6. **不做 MES 侧改动**：MES 选号走 `availableForIssue`，自动继承；MES 若绕过选号硬传号，由 ERP 出库守卫拦下（这正是 D2 的价值）。

## 3. 表结构与迁移（ERP V68）

```sql
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS status_reason VARCHAR(200);
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS status_changed_at TIMESTAMP;
COMMENT ON COLUMN base_serial.status_reason IS '当前状态的说明：冻结原因 / 解冻原因（只保留最近一次）';
COMMENT ON COLUMN base_serial.status_changed_at IS '状态最后一次变化时间';
```

不加索引（按主键与唯一键查询，无新增检索维度）。

## 4. 接口契约

| 方法 | 路径 | 变更 |
|------|------|------|
| POST | `/api/v1/base/serials/{id}/status` | 改为 body `{status, reason}`；冻结时 reason 必填（query 形式不再接受） |
| GET | `/api/v1/base/serials` | 返回体新增 `statusReason` / `statusChangedAt` |
| GET | `/api/v1/base/serials/options` | 只返回档案 ACTIVE 的在库件 |
| GET | `/api/v1/open/v1/inventory/serials` | 不变（M67 已只出 ACTIVE） |

错误码：

| 码 | 场景 |
|----|------|
| 30006 `SERIAL_FROZEN` | 出库命中冻结件（消息含序列号 / 原因 / 冻结时间） |
| 10001 | 冻结未填原因；该件没有档案 |

## 5. 测试（`SerialFreezeTest`，14 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 冻结必填原因 | 空白 reason → 10001 |
| 2 | 冻结成功 | status=FROZEN、reason/时间落库、`updated_by` 非空 |
| 3 | 解冻 | status=ACTIVE、reason 覆写、可再次出库 |
| 4 | 冻结件销售出库 | 30006，消息含序列号与原因；**库存与流水均未变** |
| 5 | 冻结件委外发料 | 30006（覆盖第二条业务线，证明守卫在公共闸而不在单个服务） |
| 6 | 冻结件采购退货 | 30006（走 `decreaseAtCostForLine` 分支） |
| 7 | 冻结件调拨 | 30006（走 `issue` → `doDecrease`，证明非单据线也覆盖） |
| 8 | 冻结件盘亏 | 30006 |
| 9 | 冻结件销售退货回库 | **允许**，回库后 status 仍为 FROZEN |
| 10 | 选号接口不含冻结件 | `availableForIssue` 与 `options` 都不返回它 |
| 11 | 无档案的号出库 | 10001，提示先建档 |
| 12 | 冻结件盘亏 | 30006（覆盖 `doAdjustQty` 第二处守卫：不经 `assertSerialOutbound` 也拦得住） |
| 13 | 序列号物料盘亏传 `DEFAULT` | 10001「盘亏必须逐件指定号」（否则可用盘点绕过件级管理） |
| 14 | 序列号物料盘盈 | 允许，按号入账并建档；盘盈不因冻结被拒 |

受影响既有测试必跑（类名已按仓库实有文件核对，共 75 个测试类的子集）：`SerialNumberTest`、`PurchaseReturnTest`、`SubcontractTest`、`SalesReturnTest`、`ZeroPriceDeliveryTest`、`CreditLimitTest`、`PaymentTermTest`、`BatchStockTest`、`BatchOutboundTest`、`InventoryCostLedgerTest`、`StockAdjustVoucherTest`、`TransScopeTest`、`OpenApiSerialInboundTest`、`OpenApiSerialQueryTest`、`OpenApiReturnCostTest`。

## 6. 自审（Q1–Q8）

- **Q1 冻结件在客户手里，客户要退货怎么办？** 允许回库（D1），回库后仍是冻结态待判定——这正是「退货回来要先看是不是我们的问题」的真实流程。
- **Q2 守卫放在最底层，报错时能给出足够上下文吗？** 能：`assertSerialOutbound` 手里有 materialId 与 batch(=号)，查档案即可拿到原因与时间，消息可精确到件。
- **Q3 会不会把「入库」也拦掉？** 不会，`assertSerialOutbound` 只被出库路径调用；入库走 `increase` / `assertSerialInbound`，互不相干。盘盈按 D2 属于入库侧，只要求给号、不判冻结。
- **Q4 历史数据里有没有「没档案的号」？** 可能有（M65 之前用手工批次串的物料后来改成 SERIAL）。校验会拦下它们——这是**正确**的：改档后出库必须能对上件，训练用户补档。文档与报错文案要写清「先建档」。
- **Q5 MES 会不会突然发不出料？** 只会对真被冻结的件发不出，且 MES 选号器本来就不列冻结件（D4）。若 MES 拿着旧号硬传，会被 ERP 拦——正是想要的。
- **Q6 解冻后 re-冻结要重填原因吗？** 要（冻结永远必填）。
- **Q7 冻结需要权限吗？** 复用 `base:serial:edit`，不新开权限码（坑 62 的教训：能复用就不新开，省掉改路由/侧栏/角色授权三处）。
- **Q8 为什么不干脆在 `issue` 里把冻结件当「数量不足」？** 因为两者的处理人不同：数量不足找仓库补货，冻结找质量/业务解冻。用同一个 30001 会让业务员走错门。

## 7. 影响面

| 区域 | 影响 | 必跑测试 |
|------|------|----------|
| 库存出库公共闸 | 新增两条拒绝（冻结、无档案），调拨/其他出库全部受影响 | `BatchStockTest`、`BatchOutboundTest`、`InventoryCostLedgerTest` |
| 账实修正 `doAdjustQty` | 序列号物料必须给号；负向拦冻结 | `StockAdjustVoucherTest`、`SerialNumberTest` |
| 四条业务线出库 | 传号路径新增 30006 | `ZeroPriceDeliveryTest`、`CreditLimitTest`、`PurchaseReturnTest`、`SubcontractTest`、`SalesReturnTest` |
| 序列号档案 | 新增两列、冻结带原因 | `SerialNumberTest`、`OpenApiSerialInboundTest`、`OpenApiSerialQueryTest` |
| 前端 | 冻结弹窗、列表 tooltip | 浏览器回归 `m68-serial-freeze.mjs` |

## 8. 交付记录（待填）
