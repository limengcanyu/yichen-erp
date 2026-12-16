# 请购单作废口径 + 净需求重复推送防呆（M11-D）设计

> 承接 M11-B（ERP 请购单 `pur_requisition` + 开放平台接单）与 M11-C（MES 净需求一键推单）。
> 起因：M11-C 真机验收时重复点了几次「生成请购单」，ERP 侧留下 `PR20261216-004/005/006` 三张悬挂单——`SUBMITTED` 既不能删（只允许 DRAFT）也不能关（只允许 APPROVED/CONVERTED），只能改库。

## 1. 对标

| 系统 | 未转单的采购申请怎么处理 |
|---|---|
| SAP MM | 采购申请（EBAN）未转 PO 时可删除；也可置「删除标记」，跑归档/清理时才真正处理；已转 PO 的部分只能关闭剩余 |
| Oracle EBS / Fusion | Requisition 行可 Cancel，Cancelled 行不参与自动创建 PO |
| 用友 U8 / 金蝶 K3 | 采购申请单可「关闭」，关闭后不能再下推采购订单 |
| Odoo | RFQ（询价单，等价采购申请）可 Cancel，任何未确认状态都能取消 |

共性：**只要还没形成采购承诺（未转 PO），就允许作废**；作废与删除是两个层次——作废保留单据痕迹，删除只针对还没进入流程的脏草稿。

## 2. 结论与边界

1. ERP 侧：`close`（作废/关闭）放开到 `SUBMITTED / APPROVED / CONVERTED`；`delete` 放开到 `DRAFT / REJECTED`。仍不允许删除 `SUBMITTED` 及以后——已提交的单据必须在台账里留痕。
2. MES 侧：同一筛选、同一明细快照、当天已成功推送过的，直接复用批次，不再新建单据。跨天不去重（第二天确实可能要补单）。

## 3. ERP 改动

### 3.1 状态机

```
DRAFT ──submit──► SUBMITTED ──approve──► APPROVED ──convert──► CONVERTED
                     │                     │                      │
                     ├──reject──► REJECTED ┘                      │
                     │              │                             │
                     │              └──reopen──► DRAFT             │
                     └──────────────close──────────────────────────┴──► CLOSED
```

- `close`：允许 `SUBMITTED / APPROVED / CONVERTED` → `CLOSED`；`DRAFT` 提示「草稿直接删除」、`REJECTED` 提示「先回草稿或直接删除」、`CLOSED` 幂等提示已关闭（统一 `30002 INVALID_DOC_STATUS`，文案区分）。
- `delete`：允许 `DRAFT / REJECTED`；`REJECTED` 删除同样级联删明细行。
- `convert` 仍要求 `APPROVED`：关闭后的单据无法再转单，天然被状态守卫挡住。
- 不新增列、不新增迁移：`CLOSED` 状态与 `audit_time` 语义复用现有字段；操作留痕走 `sys_oper_log`（控制器层切面已有）。

### 3.2 前端（`views/purchase/Requisition.vue`）

- `SUBMITTED` 行的「关闭」按钮上线（原来只给 `APPROVED / CONVERTED`），仍用 `purchase:requisition:convert` 权限，二次确认文案区分「作废」。
- `REJECTED` 行显示「删除」（原来只给 `DRAFT`）。
- 操作列按状态收敛，避免一行挤七个按钮：`SUBMITTED` 显示 审核/驳回/关闭。

## 4. MES 改动（重复推送防呆）

### 4.1 规则

`PurchaseRequisitionPushService.push(...)` 在 `pushNo` 为空时增加一步「同快照探测」：

1. 用本次将要推送的明细构造规范化载荷 JSON（`materialId` 升序、数量与单价按 4 位定标）；
2. 查「当天创建 + `status=SUCCESS` + `payload_json` 完全相同」的最近一条批次；
3. 命中 → 直接返回该批次的 `docNo / erpBizNo / erpStatus / lineCount / totalAmount`，`idempotent=true`，**不新建记录、不调 ERP**；
4. 未命中 → 走原流程（新建批次 + 调 ERP）。

规范化是关键：同一份净需求两次查询的 JSON 字段顺序必须稳定，否则永远命中不了。做法是渲染成固定字段序的对象数组后再序列化，而不是直接 `toString` 业务对象。

### 4.2 为什么用 `payload_json` 做指纹

- 已有字段就是推送快照，天然可比，不加列、不加迁移；
- 快照里带 `demandQty / onHandQty / netQty / purchasePrice`，意味着「库存变了 → 净需求变了 → 指纹变了」，用户确实想补单时不会被拦。

### 4.3 前端

`Requirement.vue` 的 `pushRequisition` 已有 `idempotent` 分支，把文案改成「今日已推送过相同明细，复用批次 RP…（ERP 请购单 PR…），未重复建单」，并用 `info` 级提示。

### 4.4 不做

- 不做并发双击的互斥锁（ERP 侧幂等键 + 本探测已覆盖绝大多数误点；真要严格，得上分布式锁，收益不匹配）；
- 不做跨天去重、不做「已推送但 ERP 已作废」的自动重推（作废是人的决定）；
- 不做部分推送与按供应商拆单（沿用 M11-B §9）。

## 5. 测试

| 仓库 | 用例 | 断言 |
|---|---|---|
| ERP | `SUBMITTED` 可关闭 | `close` 成功、状态 `CLOSED`；再 `convert` 抛 `30002` |
| ERP | `REJECTED` 可删除 | `delete` 成功、明细行一并删除；`SUBMITTED` 删除仍 `30002` |
| MES | 同快照复用 | 第二次 `push` 返回同 `docNo/erpBizNo`、`idempotent=true`、端口只调 1 次、`req_purchase_push` 仍 1 条 |
| MES | 明细变化新建 | 改库存使净需求变化后 `push` 新建批次、端口调 2 次 |

计数：ERP 49 → 51；MES 167 → 169。

## 6. 验收

1. 真机：把 `PR20261216-004/005/006` 逐张关闭（页面按钮），状态变 `CLOSED` 且不能再转单；
2. 真机：MES 页面连点两次「生成请购单」，第二次提示复用、ERP 不新增单据；
3. 浏览器：ERP 请购单页 `SUBMITTED` 行有「关闭」、关闭后按钮消失、状态列 `已关闭`；MES 页第二次推送出 `info` 提示；0 pageerror；
4. 文档：`docs/purchase-requisition-design.md`（ERP）补状态机、`docs/state-machine.md`（MES 侧只提推送状态）、两仓 `AGENTS.md` / `README.md`、本文件。

## 7. 真机验收记录（2026-12-16）

1. ERP 重启后 `POST /purchase/requisitions/{id}/close` 对 `PR20261216-003/004/005`（M11-C 重复点击留下的 `SUBMITTED` 悬挂单）全部返回 `code=0`，状态变 `CLOSED`；`PR20261216-006` 保持 `SUBMITTED` 作为 MES 复用目标。
2. MES 连点两次「生成请购单」：两次都返回 `RP20261216-004 / PR20261216-006 / idempotent=true`，ERP 单据数仍 6、MES 批次仍 4——防呆生效，没有新增单据。
3. 浏览器 14 条断言全绿（脚本 `/tmp/pw/browser-m30.cjs`）：
   - ERP：`CLOSED` 行仍在列表、状态显示「已关闭」、无「作废」与「转采购订单」按钮；新建一张人工单提交后「作废」按钮出现，确认框提示「不能再转采购订单」，作废后变已关闭且按钮消失；
   - MES：两次点击都提示「今日已推送过相同明细，复用批次 RP…（ERP 请购单 PR…），未重复建单」，推送历史条数不变；
   - 0 pageerror / console.error。
4. 顺带修复：加「驳回单可删」后，单号生成走 `BaseMapper` 看不到已删行，当天删单后下一张单撞 `uk_pur_requisition_doc_no`（`DuplicateKeyException`）。改为 `PurchaseRequisitionMapper.selectMaxDocNoIncludeDeleted` 自定义 `@Select`（含已删行），其它按 max 生成单号的服务同类隐患已记进 AGENTS。
