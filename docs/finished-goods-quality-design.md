# 完工回写带质检状态（M8-F）

> 对齐 SAP：生产订单收货（101）与检验批（inspection lot）解耦，但收货凭证要能追溯到检验批结论；Odoo MRP 同理（quality check 关联 move）。本组件只做「结论随入库回写 + 可追溯」，不做质检库存维度。

## 1. 问题

`WO_COMPLETED` 现在只推「产出数量 + 成品批次号」到 ERP `inventory/inbound`。ERP 只看到「进了 N 件」，看不到这批货是：

- 终检**合格**（PASS）；
- **让步接收**（CONCESSION，有审批人和原因）；
- **不合格**（FAIL，已开 NCR）；
- 还是**根本没检验**（没有检验单 / 检验单未确认）。

这在 MES 里是完整闭环（M4 检验 + NCR），到了 ERP 就丢了。财务与仓库没法按质量状态筛选，后续不合格品处理也没有抓手。

## 2. 口径

取该工单**最新一张已确认（CONFIRMED）检验单**的判定：

| 检验单 | qualityStatus | 说明 |
|--------|---------------|------|
| `result=PASS` + `CONFIRMED` | `QUALIFIED` | 合格入库 |
| `result=CONCESSION` + `CONFIRMED` | `CONCESSION` | 让步接收（检验单上带审批人与原因） |
| `result=FAIL` + `CONFIRMED` | `UNQUALIFIED` | 不合格（NCR 已生成） |
| 无检验单 / 只有未确认的 | `UNINSPECTED` | 未检验 |

- 选单规则：优先 `inspectionType=FINAL`，没有终检再取该工单最新一张 `CONFIRMED`（按 `inspected_at`、`id` 倒序）。
- 复检（REINSPECTING → 新单）天然生效：新单确认后就是最新一张。
- **不阻塞完工**：结论只做标记，不合格也照常入库——实物已经产出来了，账必须先清，这是 SAP 里「收货到质检库存」的简化替代。

## 3. ERP 改动（`yichen-erp`）

1. `V21__trans_quality.sql`：`inv_transaction` 加 `quality_status VARCHAR(16)`、`inspection_no VARCHAR(64)`；测试 `schema.sql` 同步。
2. `InvTransaction` 实体加同名字段；`inventory` 模块新增 `QualityTag`（`status` + `inspectionNo`）。
3. `InventoryService.increase(...)` 加 `QualityTag` 重载，旧签名委托空标签；`writeTransaction` 落两列。出库/盘点等其它调用传空。
4. `OpenApiWriteService`：入库时从 `StockWriteRequest` 取 `qualityStatus / inspectionNo`，**白名单校验**（`QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED`），非法值报 `10001`；同时把结论拼进单据备注。
5. `StockWriteRequest`（openapi DTO）加两个字段。
6. 前端库存流水抽屉加「质量」列（`QUALIFIED` 绿、`CONCESSION` 黄、`UNQUALIFIED` 红、未检验不显示）。

## 4. MES 改动（`yichen-mes`）

1. execution 新增依赖倒置接口 `FinishedGoodsQualityPort`（返回 `FinishedGoodsQuality{status, inspectionDocNo}`）+ 默认 `NoopFinishedGoodsQualityPort`（返回 `UNINSPECTED`），保证 execution 独立可跑。
2. quality 模块提供实现 `QualityFinishedGoodsPort`：按第 2 节规则查检验单。
3. `WorkOrderServiceImpl.complete` 组装 `WO_COMPLETED` 载荷时带上 `qualityStatus / inspectionNo`。
4. `WorkOrderCompletedPayload`、`StockWriteRequest`（MES 侧）加同名字段；`WorkOrderCompletedHandler` 透传，备注加「质量：合格/让步接收/不合格/未检验（检验单号）」。
5. 工单页抽屉：完工后不需要新页面，质量结论通过 `WO_COMPLETED` 载荷与 ERP 流水可见；不加 UI（避免重复展示检验单信息）。

## 5. 测试

ERP 新增 `OpenApiQualityTagTest` 2 例：
1. 入库带 `qualityStatus=CONCESSION` + `inspectionNo` → 流水两列落库，备注含「让步接收」；
2. 非法 `qualityStatus=GOOD` → `10001`，且库存与流水都不变。

MES 新增 `FinishedGoodsQualityTest` 3 例：
1. 工单无检验单 → 载荷 `UNINSPECTED`、`inspectionNo` 为空；
2. 终检 PASS 确认 → 载荷 `QUALIFIED` + 检验单号；
3. 终检 FAIL 确认（自动生成 NCR）→ 载荷 `UNQUALIFIED`，`inspectionNo` 指向 FAIL 单。

## 6. 验收标准

- 两仓 `mvn test` 全绿（ERP 39→41、MES 110→113）；前端 `npm run build` 通过。
- 真机：造一张检验单判 PASS 并确认 → 工单完工 → ERP `inv_transaction` 新行 `quality_status=QUALIFIED`、`inspection_no=QI...`，库存增加；`sys_outbox` 载荷带上两字段。
- 浏览器：ERP 库存流水抽屉能看到「质量」标签；MES 无新增页面，回归工单完工链路 0 `pageerror`。

## 7. 不做

- 不做「质检库存 / 冻结库存」维度：需要给 `inv_stock` 加库存状态维度（SAP unrestricted / quality inspection / blocked），属库存状态重构，单独立项。
- 不做不合格品自动报废/退货：NCR 处置已在 MES 侧闭环，ERP 侧处置单等成本模块。
- 不问检验明细（检验项数值）：ERP 不需要 SPC 数据，只留结论与单号。

## 8. 真机验收（2026-12-16）

链路：新建 FINAL 检验计划 → 建工单 `WO202612160016`（2 台）→ 下达 → 派工/开工/报工 2 → 建检验单 `QI202612160001`（类型继承计划 = FINAL）→ 判定 PASS → 审核确认 → 工序完工 → 工单完工。

- `sys_outbox` 载荷：`{"docNo":"WO202612160016","producedQty":2.0000,"qualityStatus":"QUALIFIED","inspectionNo":"QI202612160001"}`
- 投递后 ERP `inv_transaction` 新行：`quality_status=QUALIFIED`、`inspection_no=QI202612160001`，`quantity=2.0000`；`sys_open_idempotency.remark = 外部单号:WO202612160016 质量:合格(QI202612160001) MES 工单完工入库`
- 库存：MES 成品仓 15 → 17，成本价不变
- 浏览器 8 条断言全绿 0 `pageerror`：ERP 库存台账流水抽屉出现「质量」列、显示「合格」标签、类型「MES 完工入库」、来源工单号；MES 工单页该单状态已完工
- 顺带修复：`InspectionServiceImpl.create` 原来不写 `inspectionType`，检验单类型永远为空（终检优先规则形同虚设），改为从检验计划继承并校验计划存在
