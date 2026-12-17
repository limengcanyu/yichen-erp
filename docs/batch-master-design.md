# 批次主数据、效期与追溯（M16-C）设计方案

> M16 三期路线的最后一期。M16-A 打通「入口按批」，M16-B 打通「出口按批」，但批次目前只是台账上的一个字符串：
> 没有生产日期、没有失效日期、不知道供应商批号、也不能从「卖出去的这批」反查「哪次采购进来的」。
> M16-C 把批次从「编号」升级成「档案」，并让效期真正参与出库决策。

## 1. 目标与非目标

**做**

1. 批次档案 `base_batch`：物料 + 批次号的唯一主数据，承载供应商批号、生产/失效日期、保质期、检验状态、冻结状态
2. 入库自动建档：入库带批次时按需补建档案，已存在的只补空缺字段（不覆盖人工维护）
3. 效期参与出库：过期 / 冻结批次**禁止出库**；支持 FEFO（先到期先出）作为可选策略
4. 追溯：按批次查正反向流水（入库来源单 / 出库去向单），按出库单反查所用批次
5. 批次台账页：结存量、可用量、剩余天数、临期筛选

**不做**

- 批次序列号（单件管理）、批次拆分/合并、批次替换规则
- 自动生成批次号（规则各厂不同，仍由调用方传）
- 保质期百分比校验点（SAP 的 SLED 检查点，需要按物料配置最小剩余百分比，属配置化范畴）
- 与税控/海关的批次报关字段

## 2. 对标

| 概念 | SAP | Odoo | 用友/金蝶 | 本项目 |
|------|-----|------|-----------|--------|
| 批次主记录 | `MCH1`（含 `HSDAT` 生产日期、`VFDAT` 失效日期、`LICHA` 供应商批号） | `stock.lot`（`product_id` + `name` + `expiration_date`） | 批次档案 / 批号主档 | `base_batch` |
| 批次状态 | `ZUSTD`（限制/非限制/质检）| lot 上的 `use_date`/`removal_date` | 批号状态（可用/冻结） | `status` ACTIVE/FROZEN/EXPIRED |
| 出库策略 | FIFO / FEFO / LIFO 可选 | `removal strategy` = FEFO/FIFO/LIFO | 先进先出/近效期先出 | `strategy` FIFO（默认）/ FEFO |
| 批次追溯 | 批次使用清单（Batch Where-Used） | 追溯报表 | 批次收发存 + 追溯 | `inv_transaction` + 单据号 |

## 3. 数据模型（V31）

```sql
CREATE TABLE base_batch (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    doc_no            VARCHAR(64),                    -- 档案编号（BB+yyyyMMdd+3 位），仅内部用，界面不强调
    material_id       BIGINT       NOT NULL,
    batch_no          VARCHAR(64)  NOT NULL,
    supplier_batch_no VARCHAR(64),                    -- 供应商批号（SAP LICHA）
    production_date   DATE,                           -- 生产日期（SAP HSDAT）
    expiry_date       DATE,                           -- 失效日期（SAP VFDAT）
    shelf_life_days   INTEGER,                        -- 保质期天数；只有 production_date 时据此推 expiry_date
    inspection_status VARCHAR(16) DEFAULT 'NONE',     -- NONE/PENDING/PASSED/FAILED（与 MES 质检联动留位）
    source_type       VARCHAR(16),                    -- PURCHASE/PRODUCTION/ADJUST/MANUAL 首次建档来源
    source_doc_no     VARCHAR(64),                    -- 首次建档来源单号（可读，不做外键）
    status            VARCHAR(16) DEFAULT 'ACTIVE',   -- ACTIVE/FROZEN/EXPIRED
    version           INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP, updated_by BIGINT, updated_time TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_batch ON base_batch (tenant_id, material_id, batch_no) WHERE deleted = false;
CREATE INDEX idx_base_batch_expiry ON base_batch (tenant_id, expiry_date) WHERE deleted = false;
```

- **唯一键是「物料 + 批次号」**，不是「批次号」全局唯一：不同物料可以用同一个批号（现实中常见，如按日期编批）
- `DEFAULT` 桶**不建档案**：它表示「不按批次管理」，建档会让它在批次列表里变成一个假批次，还会被 FEFO 排序误伤
- `expiry_date` 与 `shelf_life_days` 二选一给全即可：只给生产日期 + 保质期时由服务端推算失效日期（SAP 同样按 `MHDRZ` 推算 `VFDAT`）

## 4. 自动建档与字段维护

入库（采购入库 / 开放平台入库 / 调拨转入 / 盘盈）带批次时调用 `BatchService.ensureBatch(...)`：

1. 已存在 → **只补空缺字段**（生产日期、失效日期、供应商批号、保质期），**绝不覆盖已有值**：人工维护过的日期是审计依据，被入库单顺手改掉就无法解释
2. 不存在 → 建档案，`source_type` 由 `transType` 推断（`PUR_IN`→PURCHASE、`MES_IN`→PRODUCTION、`TRANSFER_IN`→沿用源批、`CHECK_IN`/`ADJUST`→ADJUST、其余 MANUAL），`source_doc_no` 记当次单据号
3. 建档失败**不能让入库回滚**（除唯一键并发冲突时重查一次）：档案是辅助信息，账实是主线。唯一键并发冲突 → 捕获后重查返回已有档案

为什么不在入库时**强制**校验档案存在？中小制造常见「货先到、档案后补」，强校验会把收货卡在系统里，现场只会绕开系统。**校验点放在出库**（见 §5），因为出库才是风险真正产生的地方。

## 5. 效期与出库守卫

- **过期判定**：`expiry_date < 今天` → 档案 `status` 视为 `EXPIRED`（查询时计算，不依赖定时任务改状态；定时任务无租户上下文，本项目一贯避开）
- **出库守卫**（`InventoryService.issue` 内，按批次逐条检查）：
  - 状态 `FROZEN` → 10001「批次 X 已冻结，禁止出库」
  - 已过期 → 10001「批次 X 已于 yyyy-MM-dd 过期，禁止出库」
  - **只对「显式指定批次」生效**：自动分配时 FEFO/FIFO 会把过期批次排到最后；若最终仍要动用过期批次，说明可用量本来就不够，这时报的是「满足不了数量」，比「批次过期」更接近事实
- **分配顺序是「三档优先级 + 档内策略」**，不是单纯的效期排序：
  - **档 0（优先）**：有档案、有效期、未过期、未冻结
  - **档 1（兜底）**：无效期（`DEFAULT` 桶、历史批次、档案未填效期）——不受时效约束，但也享受不到「先到期先出」的优先
  - **档 2（垫底）**：已过期或已冻结——**只能作为最后手段被动用**（真的只剩这些货时仍允许出，避免业务流程死锁），但绝不能被任何策略主动挑出来
  - 档内：FEFO 按 `expiry_date ASC`，FIFO 按 `created_time ASC, id ASC`
- **这条是验收时被打回来的**：首版 FEFO 直接按 `COALESCE(expiry_date,'9999-12-31') ASC` 排，真机出库 3 件、仓里有 38 件效期正常货，却选中了已过期批次——等于系统主动优先生成「发过期料」，比不排序更糟。过期/冻结必须先分组垫底，再谈档内顺序；`BatchMasterTest.fefoNeverPrefersExpiredBatch` / `fifoAlsoDeprioritizesExpiredBatch` 两个用例锁死该语义
- **FIFO 保持 M16-B 行为**：`DEFAULT` 优先 → `created_time` → `id`
- 策略来源：`issue(..., strategy)` 重载，默认 `FIFO`；开放平台出库请求可带 `strategy`，管理端出库单可勾「按效期优先」

> 为什么默认不是 FEFO：M16-B 刚上线，默认策略一变，所有历史出库行为都会变，验收基线就没法比。FEFO 先做成**可选**，等有真实业务方明确要求再考虑改默认。

## 6. 追溯（零跨模块依赖）

`GET /api/v1/inventory/batches/{id}/trace` 返回：

```json
{
  "batch": { "batchNo": "...", "materialId": ..., "materialName": "...", "expiryDate": "..." },
  "inbound":  [ { "transTime": "...", "docNo": "MI20261217-007", "bizType": "MES_WORK_ORDER", "bizNo": "WO-1", "qty": 10, "unitCost": 8 } ],
  "outbound": [ { "transTime": "...", "docNo": "...", "bizType": "SALES_DELIVERY", "bizNo": "SD20261217-001", "qty": -5, "unitCost": 8 } ]
}
```

- 数据全部来自 `inv_transaction`（M16-A/B 已保证每条流水都带 `batch_no` 与 `biz_no`）
- **不 join 采购/销售表**：inventory 不能依赖 purchase/sales，否则模块环（与 `common.spi.PurchaseOrderTrace` 同一个坑）。返回 `bizType + bizNo`，前端按类型跳对应列表并带 `keyword`——项目里已有这套范式（M12-I/J 的来源列）
- 反向追溯（按出库单查批次）：出库单明细已回写 `batch_no`（M16-B），直接看单据详情即可，不另开接口

## 7. 前端

- 新页 `/base/batches`「批次档案」：批次号 / 物料 / 供应商批号 / 生产日期 / 失效日期 / 剩余天数（<0 红、≤30 橙）/ 检验状态 / 状态 / 结存量 / 可用量 / 结存金额；筛选：批次号（模糊）、物料、效期状态（已过期 / 30 天内到期 / 正常）、状态
- 新建 / 编辑抽屉：物料、批次号、供应商批号、生产日期、失效日期、保质期、备注；**批次号与物料只允许在新建时填**（改它等于换一个批次，会让历史流水失去归属）
- 行内「追溯」抽屉：批次摘要 + 入库流水表 + 出库流水表，`bizNo` 点击按 `bizType` 跳采购入库 / 销售出库 / 状态转移列表
- 库存台账页「批次」列改为可点击 → 跳批次档案并带 `keyword`
- 权限：`base:batch`（菜单 126）、`base:batch:edit`（127）、`base:batch:delete`（128）；ADMIN 角色自动授予

## 8. 测试计划（`BatchMasterTest`）

| 用例 | 断言 |
|------|------|
| 入库自动建档 | 档案存在、`source_type=PURCHASE`、`source_doc_no` = 入库单号、生产/失效日期落库 |
| 再次入库同批只补空缺 | 已有人工维护的失效日期不被覆盖，空缺的供应商批号被补上 |
| 只给生产日期 + 保质期 | 失效日期 = 生产日期 + 天数 |
| 过期批次禁止出库 | 指定该批次出库 → 10001，文案含日期；库存不变 |
| 冻结批次禁止出库 | status=FROZEN → 10001 |
| 过期批次仍可自动分配兜底 | 唯一有货的是过期批次、未指定批次 → 允许出库（报的是数量不够才拒绝） |
| FEFO 先到期先出 | 两批不同效期，FEFO 出库先扣早到期那批；FIFO 仍按建账顺序 |
| 无效期批次排最后 | FEFO 下有效期批次先于无效期批次 |
| 追溯正反向 | 入库两条 + 出库一条，`bizNo` 与数量对齐 |
| 临期筛选 | `expiryStatus=NEAR_EXPIRY` 只回 30 天内到期的档案 |

## 9. 风险与后续

- **性能**：`issue` 的 FEFO 分支要 join `base_batch` 排序，批次量大时按 `idx_base_batch_expiry` 收敛；`DEFAULT` 桶没有档案也不进 join
- **一致性**：档案与台账是两套事实（档案管属性、台账管数量），不会自动互校。报表页把两者 join 展示，出现「有台账无档案」（历史批次）时按「未建档」灰字提示，不报错
- **历史批次**：M16-A/B 期间产生的真实批次没有档案，`expiry_date` 为空、不会被 FEFO 提前选中，也不阻止出库——符合「不知道效期就不做效期管控」的保守处理
- **后续可做**：MES 检验结论回写 `inspection_status`（M15 已拿到 `inspectionNo`，只差落档案）、临期预警工作台面板、批次收发存报表（按批次 × 期间）
