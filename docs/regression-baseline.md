# 全量回归基线（M75）

> 本文件记录 `yichen-erp` 后端集成测试的**全量回归基线**与执行方式。
> 目的：M43 之后一直是「一次只跑新模块那几个类」，全量久未执行，沉睡的失败会静默积累。
> 每次全量回归后更新第 4 节结果表；第 5 节的沉睡清单按「最后修改日期」重算。

## 1. 为什么需要这份基线

- 每个里程碑的常规回归只跑「本次改动相关的类」，`-Dtest=A,B` 两三个类，几十秒就绿。
- 但**跨类的断言依赖**（`KEEP_TABLES` 里跨类不清的 `fin_account` / `sys_role`，见 AGENTS.md 坑 74）、
  **新增的聚合项**（关账检查项 `ALL_CODES`、凭证业务类型字典、`BOOKED_TRANS_TYPES`）都会让
  「早期写死的计数断言」悄悄失真，而这些类**不在本次改动范围内，因此不会被跑到**。
- M74 收尾已经踩到两次：`ChartOfAccountsTest` 科目数落后于 M73 的种子（坑 74 反面情形）、
  `PeriodCloseChecklistTest` 的 WARN 计数落后于 M73 新增的检查项（坑 135）。两次都是「批量才暴露」。

## 2. 执行方式

```bash
# 脚本在 /tmp 下（不入库，因为它的唯一价值就是这一次的批处理）
# 关键参数：-Dtest 必须用逗号分隔（坑 46）；每批 5 个类（坑 50）
/Users/rock/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn -o test \
  -pl yichen-erp-admin -Dtest=ClassA,ClassB,ClassC,ClassD,ClassE
```

- **禁止与任何其它 `mvn` 并发**：同一台机器两个 testcontainers 构建会互相销毁容器，
  表现为「整类 error、报错长相各不相同」（坑 50）。本次执行途中并发跑了一次单类，
  立刻得到 15 例 error —— 不是代码问题，停了就恢复。
- 每批跑完立刻清容器，**只清本项目**：
  `docker rm -f $(docker ps -aq --filter "label=org.testcontainers=true" --filter "ancestor=postgres:18-alpine")`。
- 全部 82 个类约 55 分钟（17 批，单批 2~5 分钟；`PeriodCloseChecklistTest` / `YearClosingTest`
  这类要跑完整关账链的最慢，单批能到 5 分钟）。

## 3. 类清单口径

`yichen-erp-admin/src/test/java/com/yichen/*.java` + `.../workflow/*.java`，共 **82 个类**
（`support/` 下的 `PostgresIntegrationTest` 是基类，不单独跑）。除 admin 外没有其它模块带测试。

## 4. 基线与结果（2026-12-25，commit `5133f8a` 之后）

82 类 / **864 例**；16 批绿、1 批红。

| 批次 | 类 | 例数 | 结果 |
|------|----|------|------|
| 1 | ApprovalEngine, ApprovalIntegration, ArapAging, AuthIntegration, BalanceSheet | 57 | PASS |
| 2 | BatchMaster, BatchOutbound, BatchStock, CashFlowIndirect, CashFlow | 56 | PASS |
| 3 | ChangePasswordIntegration, ChartOfAccounts, ContextLoad, CoreBusinessFlow, CostAdjust | 35 | PASS |
| 4 | CreditLimit, CreditNote, FinPeriodClose, FixedAsset, InventoryCostLedger | 66 | PASS |
| 5 | InventoryImpairment, InvoiceVerification, Ledger, MaterialSafetyStock, OpenApiCost | 55 | PASS |
| 6 | OpenApiInboundPrice, OpenApiProductionCost, OpenApiQualityTag, OpenApiReturnCost, OpenApiSalesItems | 21 | PASS |
| 7 | OpenApiSerialInbound, OpenApiSerialQuery, OpenApiStockSummary, OpeningArap, OpeningBalance | 33 | PASS |
| 8 | OperLog, OrgIntegration, OverheadAllocation, PaymentTerm, **PeriodCloseChecklist** | 53 | **FAIL 1** |
| 9 | Prepayment, ProductionVoucher, ProfitStatement, ProfitTransfer, PurchaseDelivery | 51 | PASS |
| 10 | PurchaseInTransitDated, PurchaseInTransit, PurchaseInvoiceTrace, PurchaseQuotation, PurchaseRequisition | 55 | PASS |
| 11 | PurchaseReturn, QualityRelease, Quotation, ReopenOrderIntegration, RequisitionWriteDeliveryDate | 52 | PASS |
| 12 | SalesOrderDeliveryDate, SalesPromiseAttainment, SalesPromiseWrite, SalesReturn, SalesTraceability | 48 | PASS |
| 13 | SerialDisposal, SerialFreeze, SerialInspection, SerialNumber, SerialTraceReport | 85 | PASS |
| 14 | SettlementReversal, SettlementVoucher, StockAdjustVoucher, StockAging, StockDailySnapshot | 60 | PASS |
| 15 | StockOpening, StockStatus, SubcontractInvoice, SubcontractLedger, SubcontractSettlement | 65 | PASS |
| 16 | Subcontract, TransScope, UserManagementIntegration, VoucherGap, WorkOrderCost | 60 | PASS |
| 17 | YearClosing, ZeroPriceDelivery | 12 | PASS |

**修复后复跑**：`PeriodCloseChecklistTest` 15 例全绿 → 全量口径为 **82 类 864 例 0 失败**。

## 5. 沉睡清单（按最后修改日期）

以下 13 个类自 **2026-12-16** 起未再改动（本次回归前最久 9 天没跑过），本次全部通过，
说明它们依赖的口径在这 9 天里没有被无声改坏：

| 类 | 覆盖的东西 |
|----|-----------|
| AuthIntegration / ChangePasswordIntegration / UserManagementIntegration | 登录、改密、用户管理 |
| ContextLoad | 上下文能否启动（最便宜的一根烟） |
| OperLog / OrgIntegration | 操作日志、组织树 |
| OpenApiInboundPrice / OpenApiQualityTag / OpenApiReturnCost | 开放平台三类回调 |
| PurchaseDelivery | 采购到货 |
| ReopenOrderIntegration | 已完工订单重开 |
| SalesTraceability | 销售追溯 |
| StockDailySnapshot | 库存日快照 |

其余类按日期集中在 12-17 ~ 12-25，都是各自里程碑刚落地的。

## 6. 本次修复

| 类 | 断言 | 原因 | 处理 |
|----|------|------|------|
| `PeriodCloseChecklistTest.unknownTypeAndUnbookedAmount` | `warnCount` 2 → 3 | M73 给 `PeriodCloseCheckConstant` 加了 `IMPAIRMENT_NOT_PROVISIONED`（有结存没计提跌价单），用例造的库存流水必然命中；M73 只跑了自己的类，没跑到这里 | 期望改 3，消息里点名三条 code，并留「新增检查项要回来核这一条」的注释；失败消息输出实际未通过的 `code/severity` 列表，便于下次一眼定位 |

## 7. 后续规矩

1. **新增关账检查项**（往 `PeriodCloseCheck.ALL_CODES` 里加一条）时，必须同步
   `PeriodCloseChecklistTest` 里所有对 `warnCount` / `items.size()` 的固定断言（坑 135）。
2. **新增/删除种子科目**时，必须同步 `ChartOfAccountsTest` 的数量与分类计数（坑 74 反面情形）。
3. 每个里程碑收尾，除「本次相关类」外，**至少带一批相邻类**（同模块的 3~5 个类一起跑），
   让跨类断言有时间暴露；真正的全量回归按本文件执行，不必每个里程碑都跑。
