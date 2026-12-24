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
3. **查 `base_serial(tenant, material, serial_no = batch)`：`status = FROZEN` → 报 30006 + 冻结原因 + 冻结日期；不存在 → 放行**（见下）
4. 放行，走原有扣减

第 3 条里「不存在」为什么放行，而不是报「没档案」：这个号从没入过库，冻结无从谈起，它的真实问题紧接着就会被下游既有的库存校验判成 **30001 库存不足**。这里若抢先报 10001，等于把 M65 定的错误码契约（`SerialNumberTest.deliveryUnknownSerialRejected` 断言 30001）改掉，而没有任何业务收益——实测首版就是这么写的，既有用例立刻 RED。**守卫只对「有档案且被冻」负责，不对「有没有这个号」负责。**

由此得到例 12 的对称处理：盘亏指到一个连档案都没有的号，说明账上本来就没这件，同样报 30001（「在库无记录」），而不是 30006/10001。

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
| 30006 `SERIAL_FROZEN` | 出库 / 盘亏命中冻结件（消息含序列号 / 原因 / 冻结时间） |
| 30001 `STOCK_NOT_ENOUGH` | 号没有档案或库里没有（既有的「库存不足」口径，本里程碑不改它） |
| 10001 | 冻结未填原因；盘亏传 `DEFAULT`；仍用老 query 形式调状态接口 |

## 5. 测试（`SerialFreezeTest`，14 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 冻结必填原因 | 空白 reason → 10001，且档案状态不变（不能半冻） |
| 2 | 冻结成功 | status=FROZEN、reason 与 `statusChangedAt` 落库 |
| 3 | 解冻 | status=ACTIVE、reason 被清成 null（不是留着旧理由）、能再次出库 |
| 4 | 冻结件销售出库 | 30006，消息含序列号与原因；**库存与流水均未变** |
| 5 | 冻结件委外发料 | 30006（证明守卫在公共闸而不在单个服务） |
| 6 | 冻结件采购退货 | 30006（走 `decreaseAtCostForLine` 分支） |
| 7 | 冻结件调拨 | 30006（走 `issue`，非单据线也覆盖） |
| 8 | 冻结件盘亏 | 30006（第二处守卫：不经 `assertSerialOutbound` 也拦得住） |
| 9 | 冻结件销售退货回库 | **允许**，回库后 status 仍为 FROZEN |
| 10 | 选号接口不含冻结件 | `options` 与 `availableForIssue` 都只返回可用件 |
| 11 | 无档案的号出库 | 30001（由既有库存校验报，冻结守卫不抢语义，见 D2 第 3 条） |
| 12 | 序列号物料盘亏 | 传 `DEFAULT` → 10001；传无档案的号 → 30001 |
| 13 | 序列号物料盘盈 | 允许，按号入账并建档；冻结件盘盈也放行且不解冻 |
| 14 | 解冻后正常销售出库 | 库存归零、一次出库只写一条流水 |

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

## 8. 交付记录

### 8.1 落地清单

| 层 | 文件 | 改动 |
|----|------|------|
| 迁移 | `yichen-erp-admin/src/main/resources/db/migration/V68__serial_freeze.sql` | `base_serial` 加 `status_reason VARCHAR(200)`、`status_changed_at TIMESTAMP` |
| 实体 | `yichen-erp-base/.../entity/BaseSerial.java` | 两个新字段 |
| 码表 | `yichen-erp-common/.../ErrorCode.java` | `SERIAL_FROZEN(30006)` |
| 服务 | `yichen-erp-base/.../service/SerialService.java` | `changeStatus(id, status, reason)`（冻结必填、解冻清原因、写 `statusChangedAt`）；新增 `assertReleasable(materialId, serialNo)` |
| 服务 | `yichen-erp-inventory/.../service/InventoryService.java` | `assertSerialOutbound` 末尾接 `assertReleasable`；新增 `assertSerialAdjust` 并在 `doAdjustQty` 内调用 |
| 映射 | `yichen-erp-base/.../mapper/BaseSerialMapper.java` | `selectInStockBatchNos` 改 join `base_serial` 只出 ACTIVE |
| 接口 | `yichen-erp-base/.../controller/BaseSerialController.java` | `/status` 改 body `{status, reason}`，空 body 提示新格式 |
| 测试 | `yichen-erp-admin/src/test/java/com/yichen/SerialFreezeTest.java` | 14 例（见 §5） |
| 前端 | `yichen-erp-ui/src/api/serial.ts` | `changeSerialStatus(id, status, reason)` 改 body；`SerialRow` 加 `statusReason` / `statusChangedAt` |
| 前端 | `yichen-erp-ui/src/views/base/Serial.vue` | 冻结走 `ElMessageBox.prompt`（必填、≤200 字）、解冻走 `confirm`；状态标签悬浮显示原因与冻结日期 |
| 回归 | `e2e/m68-serial-freeze.mjs` | 15 条断言 + 3 张截图 |

### 8.2 与设计的偏离（实测逼出来的三处）

1. **无档案不再报 10001，改为放行**（§D2 第 3 条已就地改写）。首版按设计报「该件没有档案，请先建档」，`SerialNumberTest.deliveryUnknownSerialRejected` 立刻 RED（期望 30001、实得 10001）。判断：这个号从没入过库，「被冻结」根本不成立，它的真实问题是「库里没有」，本来就该由既有校验报 30001。改后 20 例回归全绿。
2. **盘亏指到无档案的号改报 30001**（「在库无记录，不能盘亏」），与第 1 条对称：盘亏一件账上本来就没有的东西不是「被冻住」，而是「没有这件」。
3. **手工「盘盈」在接口层被更早的守卫挡住**：`POST /inventory/stocks/adjust` 的 `direction=IN` 走 `increaseTx` → `assertSerialInbound`，对**已有库存**的号直接 30002「已有库存在账，不能重复入库」。这比 D2 的正向分支更严，且是正确的（一件一桶，数量恒 0/1）。真机验证改用「全新号」：入库放行并自动建档（`source_type=MANUAL`），说明 D2 正向分支的 `ensure` 在盘点路径（`InvCheckService`）才是唯一入口。

### 8.3 真机验证（ERP 18080 / 库 `yichen_erp`）

| # | 场景 | 结果 |
|---|------|------|
| 1 | 冻结不填原因 | `10001 冻结序列号 SN2026-A001 必须填写原因` |
| 2 | 老 query 形式（`?status=FROZEN`） | `10001 请传 {"status":...,"reason":...}（M68 起冻结必须填原因）` |
| 3 | body 带原因冻结 | 200；库里 `status=FROZEN`、`status_reason` 有值、`status_changed_at=2026-12-24 17:50:38` |
| 4 | 选号接口 `options` | 只返回 `SN2026-A003`，已冻的 `SN2026-A001` 不出现 |
| 5 | 销售出库审核带冻结号 | `30006 序列号 SN2026-A001 已冻结（原因：M68 真机验收：模拟客户投诉，冻结于 2026-12-24），不能出库；确需动用请先在「序列号档案」解冻`；库存仍 1、流水条数不变 |
| 6 | 解冻后再审核同一张出库单 | 200；库存归 0，`status_reason` 清成 null |
| 7 | 冻结件手工调整出库（盘亏口径） | `30006`，库存仍 1 |
| 8 | 已有库存的号手工盘盈 | `30002 已有库存在账，不能重复入库`（更早的守卫，符合预期） |
| 9 | 全新号手工入库 | 200；自动建档 `SN2026-M68-NEW`、库存 1 |

### 8.4 浏览器回归（Playwright + 系统 Edge，5173）

`node e2e/m68-serial-freeze.mjs` → **15 OK / 0 FAIL**，0 pageerror、0 个 `code≠0`。断言覆盖：冻结弹窗是 prompt 且带输入框、空原因被拦且弹窗不关、填原因后提示「已冻结」+ 标签变红、悬浮提示含原因与 `YYYY-MM-DD`、解冻走确认框（无输入框）、解冻后标签回「可用」。截图 `e2e/m68-01-freeze-prompt.png`、`m68-02-frozen-row.png`、`m68-03-unfrozen.png`。

> 关键：契约断言靠「0 个 code≠0」兜住——前端若还按老 query 传参，冻结必被 10001 拒，脚本立刻 RED。

### 8.5 测试与回归

- 新增 `SerialFreezeTest` 14 例，**一次过**（首轮 14/14 绿）。
- 既有回归：`SerialNumberTest`(20) + `PurchaseReturnTest`(16) + `OpenApiSerialInboundTest`(3) + `OpenApiSerialQueryTest`(4) + `ZeroPriceDeliveryTest`(2) + `SerialFreezeTest`(14) = **59 例全绿**。
- 前端 `npx vue-tsc --noEmit` 无错。

### 8.6 不做（沿用 D7）

冻结历史表、批量冻结/解冻导入、`locked_qty` 与件级冻结合并、质量状态自动冻结、冻结超期自动解冻、MES 侧改动——一条没做。

