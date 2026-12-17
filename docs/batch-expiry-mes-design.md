# 物料保质期与 MES 完工带效期（M17）设计方案

> M16-C 把批次从「编号」升级成「档案」，但效期字段只有手工在采购入库里填才有值。
> MES 完工入库带过来的成品批次只有批次号，`production_date / expiry_date` 全空 —— 成品批次永远排在
> 「无效期」档，FEFO 对它无效，过期也拦不住（因为不知道什么时候过期）。
> 本次把效期的**来源**补上：物料主数据给保质期，MES 给生产日期，ERP 算失效日期。

## 1. 目标与非目标

### 目标
1. 物料主数据支持「保质期天数」（`shelf_life_days`），为 0 或空表示不做效期管控
2. 入库时只要给出**生产日期**，ERP 按物料保质期自动推算失效日期（不用调用方自己算）
3. MES 完工入库把**实际完工日期**作为生产日期传过来
4. 两个仓库的 `StockWriteRequest` 字段完全对齐（M16-A 的坑：字段不同步 = 静默丢数据）

### 非目标
- MES 侧不维护保质期：保质期属于物料主数据，主数据归 ERP，MES 只报「哪天生产的」
- 不做保质期百分比检查点（SAP SLED 的「剩余 80% 时预警」），那需要按批次记「总货架寿命」并支持改期
- 不做批次序列号、不做批次拆分合并
- 不管「采购入库供应商给的失效日期与物料保质期冲突」——供应商给的优先，只补空缺（沿用 M16-C 的 fillBlanks 语义）

## 2. 对标（SAP / Odoo）

| 概念 | SAP | Odoo | 本项目 |
|------|-----|------|--------|
| 物料保质期 | 物料主数据 `MHDHB`（总货架寿命，天） | `product.template.expiration_time` | `base_material.shelf_life_days` |
| 生产日期 | 批次主数据 `HSDAT` | `stock.lot.create_date` / 手填 | `base_batch.production_date` |
| 失效日期 | 批次主数据 `VFDAT`，可由 HSDAT + MHDHB 推 | `stock.lot.expiration_date`，由 lot 的 reminder 推 | `base_batch.expiry_date`，由生产日期 + 保质期推 |
| 生产日期来源 | 生产订单完工入库时确定 | 制造订单完工时写入 lot | MES 工单完工回写 `productionDate` |

关键取舍：**推算放在 ERP 的批次服务里，不放在调用方**。MES、采购、手工建档三个入口都只说
「这批货是哪天生产的」，谁都不需要知道物料保质期是 180 天还是 365 天。规则一处改，全链路生效。

## 3. 表结构变更（V32）

```sql
ALTER TABLE base_material ADD COLUMN shelf_life_days INTEGER;
COMMENT ON COLUMN base_material.shelf_life_days IS '保质期天数（SAP MHDHB）：0 或空 = 不按效期管控';
```

只有一列，不需要索引：查询永远按 `material_id` 走主键/唯一索引，不会按保质期筛。

为什么不做 `shelf_life_days` 的默认值 0 而不是 null：两者都表示「不管效期」，
用 null 更贴近 SAP（未维护就是空），业务判断统一写 `!= null && > 0`。

## 4. 自动算失效日期的规则

在 `BatchService.normalizeDates()` 里已有这段逻辑（M16-C 写的，但一直没有数据来源）：

```
expiry_date == null && production_date != null && shelf_life_days > 0
  → expiry_date = production_date + shelf_life_days
```

本次补的是 `shelfLifeDays` 的取值优先级：

1. 调用方显式传的 `shelfLifeDays`（开放平台 `StockWriteRequest.shelfLifeDays`，给特殊批次用）
2. 物料主数据的 `shelf_life_days`
3. 都没有 → 不算（保持「不知道效期就不管」的保守语义）

调用方显式传失效日期时**不推算**（供方给的有效期优先，实测比按保质期算更准）。

### 三个入口各自的传参

| 入口 | batchNo | supplierBatchNo | productionDate | expiryDate | shelfLifeDays |
|------|---------|-----------------|----------------|------------|---------------|
| MES 完工入库 | 工单 `productBatchNo` | — | 工单 `actualEndTime` 的日期 | — | 物料主数据 |
| 采购收货 | 用户填 | 用户填（供方批号） | 用户填（可空） | 用户填（可空） | 物料主数据 |
| 手工建档 | 用户填 | 用户填 | 用户填 | 用户填 | 物料的默认值仅作展示提示，不写库 |

采购收货的语义：供应商给了失效日期就落它；只给了生产日期 → 按物料保质期算；都没给 → 空（不管效期）。

## 5. MES 侧改动

### 5.1 `StockWriteRequest` 字段对齐

MES 同名类补 5 个字段，与 ERP 完全一一对应：

```java
private String supplierBatchNo;
private LocalDate productionDate;
private LocalDate expiryDate;
private Integer shelfLifeDays;
private String strategy;   // 出库用，入库忽略
```

**不补的后果**：Jackson 默认忽略未知字段，ERP 收到完工入库请求时 `productionDate` 直接丢失，
接口 200、库存入账、日志无痕迹，只是批次档案没效期 —— 与 M16-A 踩过的坑完全同型。

### 5.2 完工载荷带生产日期

`WorkOrderCompletedPayload` 加 `completedDate`（`LocalDate`）：

- `WorkOrderServiceImpl.writeOutbox` 填 `order.getActualEndTime()` 的日期
- `actualEndTime` 为空（历史数据/异常路径）时用 `LocalDate.now()` 兜底
- `WorkOrderCompletedHandler` 把它 `setProductionDate(...)`

为什么用 `actualEndTime` 而不是 `planEndTime`：批次的生产日期是「事实发生的日期」，
计划日期只是意图；返工/延期的工单用计划日期会把效期算早，等于人为缩短货架寿命。

### 5.3 MES 不管效期

MES 不调 ERP 的物料接口拿保质期，也不自己算失效日期 —— 两个系统各存一份「180 天」迟早会不一致。
MES 只报生产事实，效期规则是 ERP 的责任。

## 6. 前端改动（ERP）

- 物料管理页：表单加「保质期(天)」数字输入（`min=0`，提示「0 或留空 = 不按效期管控」），列表加一列
- 批次档案页：无需改动，已有「生产/失效日期」「剩余天数」
- 采购收货明细：`shelfLifeDays` 不暴露给用户（它是主数据，不是单据字段）；只保留「生产日期/失效日期」，填了生产日期没填失效日期时，审核后档案会自动算出来

## 7. 测试计划

### ERP（`BatchMasterTest` 补 3 用例）

| 用例 | 断言 |
|------|------|
| 物料保质期 + 只给生产日期 | 档案 `expiry_date = production_date + shelf_life_days` |
| 物料无保质期 + 只给生产日期 | `expiry_date` 为空，且出库不被效期拦 |
| 显式失效日期优先于推算 | 传 `expiryDate` 与 `shelfLifeDays` 冲突 → 落显式值 |

### MES

| 用例 | 断言 |
|------|------|
| 完工写 Outbox | payload 含 `completedDate`，且等于 `actualEndTime` 的日期 |
| 完工投递 | `StockWriteRequest.productionDate` 非空，值等于 payload 的 `completedDate` |

### 真机

MES 工单完工 → ERP 批次档案自动出现生产日期 + 失效日期（按物料 180 天推算）→ 批次列表剩余天数正确 →
FEFO 出库挑中该批（如果它最早到期）。

## 8. 风险

- **物料保质期填错会让整类货被误判过期**：物料是主数据，改一次影响所有批次。但保质期只影响「新建档」的批次，已有档案的失效日期不会被覆盖（fillBlanks 只补空缺），所以填错只能靠人工改档案
- **MES 与 ERP 的时钟不一致**：生产日期取 MES 的 `actualEndTime`，若 MES 机器时间偏差一天，效期就偏一天。中小企业单机部署无此问题，跨机部署应统一 NTP
- **历史工单补投**：`actualEndTime` 为空时用当天兜底，会让历史批次的效期从「补投日」起算，偏晚。可接受——这批货本来就没人管效期

## 9. 后续

- 保质期预警（剩余 30/60 天）已有 `expiryStatus=NEAR_EXPIRY`，可扩成按物料配置预警天数
- 批次拆分/合并（一炉多包、多批混一包）需要 `base_batch` 加父子关系
- MES 侧「成品批次」与 ERP「库存批次」的双向追溯页面（当前只能从 ERP 侧按批次查）
