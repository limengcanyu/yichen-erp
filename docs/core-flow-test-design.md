# 核心业务链路集成测试设计

## 1. 要解决什么

现有 20 个 `@Test` 里，真正串起"单据状态机 → 库存数量 → 财务凭证"的用例一条都没有：

- 状态机只有 `ReopenOrderIntegrationTest` 覆盖了「驳回回草稿」这一条分支，其余流转靠 9 个 shell 脚本，脚本不在 CI/Maven 里，改坏了没人拦得住；
- 库存只有 `StockDailySnapshotTest` 直接往表里塞数据算快照，没走过真实的入库/出库；
- 财务凭证**完全没有 Java 测试**，测试用的 `schema.sql` 里连 `fin_account` / `fin_voucher` / `fin_voucher_line` 三张表都没有，借贷平衡这条最该被守住的规则是裸奔的。

本次补一组服务层集成测试（H2 + 真实 Spring 容器），把「采购订单 → 入库 → 库存 → 凭证 → 应付」整条链路串起来，并顺带补齐测试库缺的 6 张表/列与科目种子。

## 2. 测试库补建（`yichen-erp-admin/src/test/resources/schema.sql`）

按真库（PG 15432）DDL 对齐，只补测试真正走到的表：

| 表/列 | 用途 |
|-------|------|
| `base_warehouse` | 入库单必须校验仓库存在且启用 |
| `purchase_order_item.received_qty` | 入库审核回写已收数量（V5 加的列，测试库一直缺） |
| `purchase_receive` / `purchase_receive_item` | 入库单头/明细 |
| `fin_account` | 凭证科目校验（不存在/停用会 10001） |
| `fin_voucher` / `fin_voucher_line` | 凭证头/分录 |

科目种子只放本组用例用到的四个：`1405 库存商品`、`2202 应付账款`、`6001 主营业务收入`、`6401 主营业务成本`（后两个为将来销售流程留位）。

## 3. 用例清单（`CoreBusinessFlowTest`）

固定测试数据：供应商 `880001`、物料 `880002`、仓库 `880003`，均 `ENABLED`；每个用例 `@BeforeEach` 清掉这些 ID 关联的单据、库存、凭证、应付，互不干扰。

### A. 采购订单状态机

1. 新建 → `DRAFT`，单号匹配 `^PO\d{8}-\d{3,}$`；
2. 草稿直接审核 → `30002`（非法流转），状态仍 `DRAFT`；
3. `submit` → `SUBMITTED`；`reject` → `REJECTED` 且写入审核人/时间；
4. `reopenToDraft` → `DRAFT`，审核痕迹被清空（null）；
5. `submit` + `approve` → `APPROVED` 且 `auditTime` 非空；`close` → `CLOSED`；
6. 已关单再 `delete` → `30002`；草稿 `delete` 成功（第二次覆盖）。

### B. 库存增减（走真实采购入库）

7. 未审核订单生成入库单 → `30002`；
8. 入库 10@10 审核 → 库存 `10 / 成本 10.0000`，流水 `PUR_IN` 一条且 `biz_no = 入库单号`，订单行 `received_qty = 10`；
9. 再入库 10@20 审核 → 库存 `20`，移动加权成本 `(10×10+10×20)/20 = 15.0000`；
10. **先审先得**：订单 10，两张草稿各 6，先审 A 成功、再审 B → `10001`（超收），库存只 +6，B 仍是 `DRAFT`；
11. 出库：`decrease(4)` 后 `6`；`decrease(100)` → `30001` 且库存不变。

### C. 凭证借贷平衡

12. 入库审核自动记账：`biz_type=PURCHASE_RECEIVE` 的凭证只有 1 张，`total_debit == total_credit == 入库金额`，两张分录分别借 `1405`、贷 `2202`；
13. 幂等：同 `bizType + bizId` 再 `post` 一次，返回同一张凭证，库中仍 1 张；
14. 不平账：借 100 / 贷 90 的新凭证 → `30003`；
15. 应付联动：`fin_payable` 生成 1 条 `OPEN`，金额等于入库金额，`biz_id` 指向入库单。

## 4. 验收口径

- `mvn -q -pl yichen-erp-admin -am test -Dtest=CoreBusinessFlowTest` 全绿；
- 全量 `mvn -q -pl yichen-erp-admin -am package` 仍全绿（原 26 个用例不回归）；
- 新增/改动的表列在 `schema.sql` 与 `AGENTS.md` 里留痕；
- 不新增生产代码——这轮只补测试与测试库，若测试暴露出真实缺陷再单独修。
