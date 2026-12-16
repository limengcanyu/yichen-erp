# 采购申请（请购单）+ 开放平台接单（M11-B）设计

> 目标：给「需求」补上它在大厂系统里的第一张单据——**采购申请（PR）**，让 MES 算出来的净需求能变成一张可审批、可转采购订单的请购单，而不是一张只能看的报表。
> 对标：SAP 的 `EBAN`（采购申请）→ `EKKO/EKPO`（采购订单）、Oracle 的 Requisition → Purchase Order、用友/金蝶的「请购单 → 采购订单」、Odoo 的 RFQ。

## 1. 为什么要有独立请购单

现在 ERP 的采购链是「采购订单 → 采购入库」，起点就是 PO，隐含「谁要买」和「向谁买」是同一件事、同一个人决定的。真实中小企业不是这样：车间/计划说「我要 414 个纸箱」，采购再去挑供应商、谈价。

主流 ERP 都把这两件事拆成两张单，原因有三条，抄过来就够用：

1. **审核人不同**：请购由需求部门/生产经理批「该不该买」，采购订单由采购经理批「在哪买、什么价」；
2. **单据时点不同**：请购发生在需求确认时（可早于询价），PO 发生在供应商确定后；
3. **可追溯**：「这 414 个纸箱是谁提的、因为哪批工单」，只有请购单能回答（`external_no` 存 MES 需求批次号）。

Odoo 把 RFQ 当 `purchase.order` 的草稿态，是简化做法；SAP/用友/金蝶/Oracle 都有独立单据，本项目按后者，因为 MES 推过来的单子必须能与人工采购订单分开统计。

## 2. 数据模型（V22）

表名按模块前缀 `pur_`（`purchase_order` 是历史命名，早于本约定，不动它）。

**`pur_requisition`（请购单头）**

| 列 | 说明 |
|---|---|
| id / tenant_id / doc_no / status / version / 审计 / deleted / remark | BaseEntity |
| source_type | `MANUAL` 人工 / `MES` 系统推送 |
| external_no | 外部单号：MES 的需求批次号（人工单可空） |
| request_date | 需求日期（默认今天） |
| requested_by | 请购人（人工单取当前用户，MES 单为空） |
| total_amount | 金额合计 |
| auditor_id / audit_time | 审批人/时间 |
| converted_order_id / converted_order_no / convert_time | 转采购订单后的回链 |

**`pur_requisition_item`（请购单行）**：`requisition_id`、`line_no`、`material_id`、`quantity`、`price`（建议单价，可空）、`amount`、备注。

- 单号：`PR<yyyyMMdd>-<3 位流水>`，与 `PO` 一致；
- 索引：`uk_pur_requisition_doc_no (tenant_id, doc_no) WHERE deleted = FALSE`、`idx_pur_requisition_status`、`idx_pur_requisition_item_req`。

## 3. 状态机

```
DRAFT ──submit──> SUBMITTED ──approve──> APPROVED ──convert──> CONVERTED
  ↑                    │                     │                    │
  └──reopen── REJECTED <┘ reject              │                    │
                     │                        │                    │
                     └────────close───────────┴────────close───────┴──> CLOSED
```

- `DRAFT / REJECTED` 可改（改完回 `DRAFT`）、**可删**（M11-D：驳回单不用先回草稿也能删）；
- `SUBMITTED` 可审批（批/驳）、**可作废**（M11-D：未转单也能关闭，对标 SAP PR 删除标记、用友/金蝶关闭）；
- `APPROVED` 才能转采购订单；`SUBMITTED / APPROVED / CONVERTED` 均可 `close`；
- `CLOSED` 为终态，再关闭提示「已关闭」；
- `DRAFT` 不走关闭（直接删）、`REJECTED` 要求先回草稿或删除——避免「关掉的驳回单」这种无意义状态；
- **MES 推送直接落 `SUBMITTED`**：调用方是系统不是人，草稿没有意义，直接进审批队列。

## 4. 转采购订单规则

- 调用方必须给 `supplierId`：请购单按定义不带供应商（SAP 的 PR 也不带），转单时才指定；
- 每行单价：行上 `price`（MES 推净需求时带的是物料采购价）→ 为空取 `base_material.purchase_price` → 仍为空取 0；
- 数量：M12-F 起支持**部分转单**（行级 `converted_qty` 累加，剩余量可多次转，转满才 `CONVERTED`，详见 `requisition-partial-convert-design.md`）；不传行 = 各行剩余量全转；
- 复用现有 `PurchaseOrderService.create`（同一事务），生成的 PO 状态是 `DRAFT`，再走原有提交/审批；
- 回链写 `converted_order_id / converted_order_no / convert_time`，采购页能反查「这张 PO 是从哪张请购单来的」；
- 已是 `CONVERTED` 再转 → `30002`。

## 5. 开放平台写接口（MES → ERP）

`POST /api/v1/open/v1/purchase/requisitions`，scope `purchase:write`。

```json
{
  "idempotencyKey": "req-20261216-0001",
  "externalNo": "MES-REQ-20261216-01",
  "requestDate": "2026-12-16",
  "remark": "MES 净需求自动生成",
  "lines": [
    {"materialId": "2128703411653185538", "quantity": 414, "price": 3.2, "remark": "MAT-002"}
  ]
}
```

响应：`{bizNo: "PR20261216-001", externalNo, status: "SUBMITTED", lineCount: 1, totalAmount: 1324.8, idempotent: false}`

- 幂等完全复用 `sys_open_idempotency`：`appKey + idempotencyKey` 唯一，`requestHash = SHA256(body)`（签名过滤器已算好并通过 attribute 透传）；
- 命中 `SUCCESS` 直接回缓存结果（`idempotent=true`），不重复建单；
- 同一幂等键但内容不同 → `40001`（幂等键被挪作他用）；
- 幂等记录与请购单同事务：建单失败整单回滚，客户端可用同键重试；
- 单据号在幂等记录里也落一份（`doc_no = PR...`），跨系统按单号能对上。

## 6. 管理端接口

| 方法 | 路径 | 权限 |
|---|---|---|
| GET | `/api/v1/purchase/requisitions` | `purchase:requisition` |
| GET | `/{id}` | 同上 |
| POST | `/` | `purchase:requisition:edit` |
| PUT | `/{id}` | 同上 |
| DELETE | `/{id}` | `purchase:requisition:delete` |
| POST | `/{id}/submit` | `purchase:requisition:submit` |
| POST | `/{id}/approve`、`/{id}/reject` | `purchase:requisition:audit` |
| POST | `/{id}/reopen` | `purchase:requisition:audit` |
| POST | `/{id}/convert?supplierId=` | `purchase:requisition:convert` |
| POST | `/{id}/close` | `purchase:requisition:convert` |

权限种子 116–121（父节点 22 采购管理，`WHERE NOT EXISTS` 兜重复执行）。

## 7. 前端

采购管理新增「采购申请」`/purchase/requisitions`：

- 列表：单号 / 来源（人工/ MES）/ 外部单号 / 需求日期 / 金额 / 状态 / 创建时间；
- 筛选：关键字（单号、外部单号）、状态、来源；
- 新建/编辑抽屉：需求日期、备注、明细行（选物料带名称单位，数量、建议单价、自动算金额）；
- 操作：提交、审批、驳回、回草稿、转采购订单（弹窗选供应商）、作废/关闭、删除；`SUBMITTED` 行按钮文案是「作废」并带二次确认（说明作废后不能再转单），`REJECTED` 行可直接删除；
- 转单成功后用 `ElMessage` 提示带出 PO 单号，列表状态变 `CONVERTED`。

## 8. 测试（`PurchaseRequisitionTest`，号段 `88_0*`，9 例）

| 用例 | 断言 |
|---|---|
| 建草稿 | 单号 `PR...`、金额 = Σ 数量×单价、明细行号连续 |
| 明细校验 | 同物料重复 → 10001；数量 ≤ 0 → 10001；物料不存在 → 10001 |
| 提交→审批→转 PO | 状态 `CONVERTED`、生成 1 张 PO（DRAFT）、行数量/单价一致、回链单号一致 |
| 未审批转单 | `30002`；无供应商 → 10001 |
| 驳回→回草稿→再提交 | `REJECTED → DRAFT → SUBMITTED`，审核痕迹清空 |
| MES 推送 | 落 `SUBMITTED`、`source_type=MES`、`external_no` 保存、金额正确 |
| 幂等 | 同键同内容第二次 `idempotent=true` 且只 1 张单；同键不同内容 → 40001 |

预计 ERP 42 → 49 个 `@Test`。

## 9. 不做（差距登记）

- ~~部分转单 / 行级剩余量反写~~（M12-F 已实现）、~~按供应商拆单~~（M12-C 已实现）；
- 审批流引擎（Flowable）与多级审批；
- 请购单与预测/MRP 净需求的批量合并（现在是 MES 一键推一张）；
- 价格审批、询价比价、供应商配额；
- 请购单邮件/消息通知。

## 10. 验收标准

1. `mvn -q clean package` 全绿（49 tests）；`cd yichen-erp-ui && npm run build` + `vue-tsc` 通过；
2. 真机：MES 应用加 `purchase:write` scope 后推进一张 414 的请购单 → ERP 页面看到 `SUBMITTED`；审批 → 转采购订单（选供应商）→ `CONVERTED` 且 PO 单据可打开、金额一致；重复推送同幂等键返回 `idempotent=true`；
3. 浏览器：列表/新建/提交/审批/转单/关闭全流程无 pageerror，12+ 断言；
4. `AGENTS.md` / `README.md` / 本文件同步。

## 11. 真机验收记录（2026-12-16）

| 步骤 | 结果 |
|---|---|
| MES 应用补 scope | `sys_open_app.scopes` 加 `purchase:write`（原 `inventory:write,base:read,inventory:read`） |
| 首次推送 | `POST /api/v1/open/v1/purchase/requisitions`，幂等键 `MES-NETREQ-20261216-B`，414 @ 3.2 → `PR20261216-001`，`SUBMITTED`，金额 1324.8 |
| 同键重放 | 返回同一单号且 `idempotent=true`，库中仅 1 张单 |
| 审批 | `ADMIN` 调用 `/approve` → `APPROVED`，`audit_time` 落库 |
| 转采购订单 | `/convert?supplierId=2132283858350010369` → `PO20261216-001`（DRAFT，明细 414 @ 3.2 = 1324.8），请购单 `CONVERTED` 且 `converted_order_no` 回链 |
| 状态守卫 | `SUBMITTED` 直接 `close` → `30002`；非草稿 `delete` → `30002` |
| 人工单 | 页面同款 payload 建 `PR20261216-002`（`MANUAL`，0 单价，金额 0）→ 提交成功 |
| 浏览器回归 | 21 条断言全 PASS（菜单/列表/来源标记/金额/转单号/详情抽屉/新建对话框/来源筛选/URL 同步/无控制台错误） |

### 期间修掉的坑

1. `pur_requisition_item` 迁移漏 `status` 列 —— 该实体继承 `BaseEntity`，MyBatis-Plus 默认查询会 SELECT 全列，真机转单报 `column "status" does not exist`；H2 测试因为 `schema.sql` 手写了该列而全绿，属于典型的「测试 schema 与迁移不同源」。
2. 修 V22 需要在本地回滚重放：`DROP TABLE` + `DELETE flyway_schema_history WHERE version='22'`。清理权限关联时 `DELETE ... USING sys_permission p` 漏写 `p.id BETWEEN 116 AND 121`，把 ADMIN 66 条权限关联全清空，已按 `MAX(id) + row_number()` 回填，并恢复 `MES_INTEGRATION` 的 3 条库存权限。

## 12. 执行进度回查（M12-A，只读）

MES 推完请购单后要回看进展，ERP 增加一个只读批量接口（不改表、不改状态机）：

`GET /api/v1/open/v1/purchase/requisitions/status?docNos=PR…,PR…`，`SCOPE_purchase:read`，最多 20 个单号。

| 字段 | 口径 |
|---|---|
| `status` | PR 状态；查不到（已删/跨租户）给 `MISSING`，与「未转单」区分 |
| `orderNo` / `orderStatus` | `converted_order_id` 反查 PO，未转单为 null |
| `requestedQty` | PR 全部行 `quantity` 合计 |
| `receivedQty` | 对应 PO 中**与 PR 行同物料**的 `received_qty` 合计 |
| `closed` | `status == CLOSED` |

**为什么按物料对齐**：一张 PR 未来可能部分转多张 PO，用 PO 总量会错配；按物料取交集，多转一张也不虚增。

测试（`PurchaseRequisitionTest` +2，共 11 例）：状态流转（SUBMITTED → CONVERTED 带 PO 号、MISSING）与按物料对齐（干扰物料入库 100 不计入）。真机：`PR20261216-006` 审核转单得 `PO20261216-002`，真实部分收货 100 件后接口回 `CONVERTED / PO20261216-002 / 100.0000`。

## 13. 采购在途回读（M12-B，只读）

MES 算建议采购量要扣「已下单未到货」，ERP 提供按物料批量查在途：

`GET /api/v1/open/v1/purchase/in-transit?materialIds=…`，`SCOPE_purchase:read`，最多 50 个物料，只返回有在途的物料。

| 字段 | 口径 |
|---|---|
| `purchaseOrderQty` | `purchase_order.status=APPROVED` 且行 `quantity > received_qty` 的差额合计（草稿/驳回/关闭不算） |
| `requisitionQty` | `pur_requisition.status ∈ (SUBMITTED, APPROVED)` 的行数量（已转单交给 PO，不重复） |
| `inTransitQty` | 两者相加 |
| `openOrderCount` | 涉及采购订单张数 |

实现细节：先按状态取 PO/PR 头 id，再按行 `in(orderId) + in(materialId) + apply("quantity > COALESCE(received_qty,0)")` 聚合——不手写 join SQL，租户拦截器照常生效。

测试（`PurchaseInTransitTest` 2 例，号段 `88040*`）：PO 部分收货 414/100 → 314、第二张 PO 再 6 → 320 且张数 2；SUBMITTED PR 12、APPROVED PR 7 各算一次；草稿 PO、CLOSED/CONVERTED PR、已收满行都不算；无在途物料不返回。真机：`PO20261216-002` 订 414 收 100 → `purchaseOrderQty=314.0000`。

## 14. 按默认供应商拆单转单（M12-C）

详细设计见 `docs/requisition-auto-convert-design.md`。要点：

- 物料档案加 `default_supplier_id`（`V23`）；请购单加 `converted_order_nos` 记拆单后的全部 PO 号，`converted_order_id/no` 记首张（兼容旧数据与旧查询）
- `POST /api/v1/purchase/requisitions/{id}/convert-auto`（权限同 `convert`）：按物料默认供应商分组，一张 PO 一个供应商；任一行没有默认供应商就整体拒绝并点名物料编码——少买比报错更难发现
- 进度回查（第 12 章）改为按 `converted_order_nos` 聚合全部关联 PO 的入库量，多单不丢量
- 测试：`PurchaseRequisitionTest` +3（拆单 / 缺默认供应商拒绝 / 进度多单聚合），共 14 例；真机 `PR20261216-008` 拆成 `PO20261216-003`（20@0.5）+ `PO20261216-004`（10@3.2），各收 12 / 4 后进度回 `16 / 30`、`orderNo="PO20261216-003,PO20261216-004"`
