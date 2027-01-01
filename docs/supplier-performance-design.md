# M137 供应商绩效评分卡设计（交付准时率 + 价格偏差 + 退货率）

> 状态：设计已定稿，待开发。对标 SAP MM Vendor Evaluation（ME61/ME6E）、Odoo `purchase.report`、用友「供应商评估」、金蝶「供应商供货分析」；只取中小离散制造真正会看的三个维度，不做权重配置与考核流程。

## 1 现状证据（2027-01-01 实测，`yichen-postgres` / `yichen_erp`）

| 事实 | 证据 |
|------|------|
| 采购侧没有任何供应商绩效/准时率口径 | `grep -rln '准时\|otd\|绩效\|scorecard\|deliveryRate\|vendor.*eval\|评分'` 在 `yichen-erp-purchase`、`yichen-erp-report`、迁移目录、`yichen-erp-ui/src` **0 命中** |
| 既有报表只到「物料维度价格趋势」 | `AnalysisService.purchasePrice` + `GET /reports/analysis/purchase-price`：按月 avg/min/max，回答「这个物料贵了还是便宜了」，**不回答「这个供应商靠不靠谱」** |
| 承诺交期数据很稀疏 | `purchase_order_item` 85 行，其中 `delivery_date IS NOT NULL` 只有 **18 行（21%）** —— 准时率的分母必须只算「有交期的行」，否则 67 行无交期噪声会把比率冲淡 |
| 已过账入库样本 | `purchase_receive` APPROVED **31 张**、`purchase_receive_item` **35 行**，涉及 **4 个供应商** —— 足够跑真机验收，但单供应商样本偏小，评分必须标「样本不足」 |
| 退货可归供应商 | `purchase_return.supplier_id` NOT NULL、`purchase_return_item.price/amount` 服务端强制取原入库价（M43）→ 退货率可按金额算 |
| M136 已留下价格基准 | `purchase_order_item.agreement_price` 快照 + `pur_price_agreement`（供应商、物料、生效区间）→ 价格偏差有了「本来该是多少」的分母 |
| 报表页权限已统一 | `report/*` 六个页面全部复用 `report:analysis`（`router/index.ts:74-81`）→ 本组件不需要新权限码、不需要迁移 |

## 2 对标

| 系统 | 对象 | 本组件对齐到 |
|------|------|--------------|
| SAP MM | Vendor Evaluation：价格 / 交货 / 质量 / 服务 四主准则，权重可配 | 取**价格、交货、退货**三项；**权重固定不配置**（D9），质量在 MES 库，不跨库取 |
| Odoo | `purchase.report` 的 `delay` / `on_time_rate`（按订单行 `date_planned` 与实际收货日） | 准时率按**订单行**算，不按批次（D5） |
| 用友 | 供应商供货分析：到货及时率、退货率、价格对比 | 同名三项 + 综合分 |
| 金蝶 | 供应商评估：按期交货率、合格率、价格水平 | 同上，合格率不在本期 |

## 3 设计决策

- **D1 实时算，不落库**：无快照表、无迁移。理由：这是「读多写零」的分析报表，落库就要处理重算与历史口径漂移（M50 账龄表两套口径并存的教训）；日快照只在「趋势」类报表才值得（M113）。
- **D2 期间口径按业务日期**：入库按 `purchase_receive.receive_date`、退货按 `purchase_return.return_date`、承诺交期按 `purchase_order_item.delivery_date`。默认区间 = 最近 90 天（与 M136 最近成交窗口一致），右端点 `cap` 到今天（不做未来区间，坑 68）。
- **D3 准时率分母 = 期间内「有承诺交期且已收过货」的订单行**：
  - 准时 = 该行**首次**入库日 ≤ `delivery_date`；
  - 逾期 = 首次入库日 > `delivery_date`，或 `delivery_date` 已过但该行「收得不够」（`received_qty < quantity`）；
  - 时点是「报表区间内」的行：只要该行在区间内有入库就计入，`delivery_date` 可以早于区间起点（跨期到货也要算）。
- **D4 无承诺交期的行单列 `noDueRows`，不进分母**：真机 85 行里 67 行没有交期，把它们算「准时」会让准时率虚高、算「逾期」则直接失真。页面上写明「N 行因未填交期未纳入准时率」——这是让用户去补主数据，而不是让报表替它猜。
- **D5 一行只计一次，不按批次摊薄**：一张订单行分 5 批到货，只要首批晚到就算逾期一次；否则拆批越多准时率越好看，正好鼓励供应商拆批（与 Odoo 的 `on_time_rate` 同口径）。
- **D6 价格偏差按行比「当日生效的协议价」**：
  - 基准价优先取 `purchase_order_item.agreement_price`（M136 起保存快照，代表下单当时的协议价）；
  - 快照为空（M136 之前的历史行）→ 用 `pur_price_agreement` 按 `receive_date` 命中（`status='ENABLED'`、区间包含）；
  - 两者都没有 → 该行进 `noAgreementRows`，**不进偏差分母**（把「没签协议」当 0 偏差会让偏差率被稀释）。
  - 偏差率 = `Σ(入库金额) / Σ(协议价×数量) − 1`（金额加权，不按行平均，避免小额高价行放大偏差）。
- **D7 退货率按金额**：期间该供应商 `APPROVED` 退货 `total_amount` ÷ 同期 `APPROVED` 入库 `Σ(item.amount)`；退货单本身没有供应商？`purchase_return.supplier_id` NOT NULL，直接归。
- **D8 评分（0~100，加权后保留 1 位）**：
  - 交付分 `= 准时率×100`（无有效行 → 该维度缺失，不按 0 分罚）
  - 价格分 `= clamp(100 − 偏差率×100×2, 0, 100)`：贵 10% → 80；**便宜不加分**（cap 100）——低价低质不该被鼓励，SAP 也把价格分做上限裁剪
  - 退货分 `= clamp(100 − 退货率×100×5, 0, 100)`：退货率 2% → 90、10% → 50
  - 综合分 = `0.4×交付 + 0.3×价格 + 0.3×退货`；某维度缺失时按「剩余维度重新归一权重」并标 `missingDims`（不把缺失当 0 分，避免新供应商直接不及格）
- **D9 权重固定、不配置**：与既有「不追配置化」一致；将来要配置就按坑 56 的口径加表，不要塞 yml。
- **D10 样本不足要标出来**：区间内有效入库行 < 5 → `sampleWarning = true`，页面显示「样本不足（N 行），评分仅供参考」。真机 35 行分到 4 个供应商，必然命中，所以这条不是可选装饰。
- **D11 明细可下钻**：每行带 `lateRows`（逾期行：单号/物料/承诺交期/首次入库日/差几天）与 `deviationRows`（偏差行：入库日/价/协议价/偏差率）各最多 5 条，供页面抽屉展开。
- **D12 不做**：质量合格率与来料检验（数据在 MES 库）、供应商分级/黑名单、权重配置、考核流程与评分历史留痕、多币种。

## 4 影响面

| 位置 | 改动 |
|------|------|
| `yichen-erp-report` 新增 | `dto/SupplierPerformanceRow`、`dto/SupplierPerformanceResponse`、`dto/SupplierLateRow`、`dto/SupplierDeviationRow`、`service/SupplierPerformanceService`、`controller/SupplierPerformanceController`（`GET /api/v1/reports/supplier-performance`） |
| 复用 | `PurchaseReceiveMapper/ItemMapper`、`PurchaseOrderItemMapper`、`PurchaseReturnMapper`、`PurchasePriceAgreementMapper`、`BaseSupplierMapper`（report 模块已依赖 purchase/base，`AnalysisService` 同款） |
| 前端 | `api/report.ts` 追加类型与函数；新页面 `views/report/SupplierPerformance.vue`；`router/index.ts` + `views/layout/Index.vue` 两处入口（坑 49） |
| 权限 | **不新增**，复用 `report:analysis` |
| 迁移 | **无** |
| 开放平台 | 不变 |

## 5 测试（`SupplierPerformanceTest`，13 例，13/13 绿）

| # | 用例 | 判据 |
|---|------|------|
| 1 | 准时：承诺 01-20、首次入库 01-18 | 该行计准时，准时率 100% |
| 2 | 逾期：承诺 01-20、首次入库 01-25 | 计逾期，`lateRows` 有该行，差 5 天 |
| 3 | 一行两批：承诺 01-20，首批 01-18 第二批 01-30 | 计**准时一次**（后续批次不影响），分母仍 1 |
| 4 | 收得不够且交期已过：承诺 01-20、只收 6/10、报表日 01-25 | 计逾期（`PARTIAL_LATE`） |
| 5 | 无承诺交期：行上无 `delivery_date` | 计入 `noDueRows`，不进准时率分母 |
| 6 | 未收的行：承诺 01-20、无任何入库、报表日 01-25 | **不计入任何分母**（不是逾期，是未交），`openRows` 单列 |
| 7 | 价格偏差：协议 10、入库 11 | 偏差率 10%，价格分 80 |
| 8 | 历史行无快照：`agreement_price` 为 NULL、协议表有当日有效价 | 用协议表命中，仍算偏差（不落 `noAgreementRows`） |
| 9 | 无协议：协议表无命中且快照为空 | 进 `noAgreementRows`，偏差分母不含该行金额 |
| 10 | 退货率：入库 1000、退货 50 | 退货率 5%、退货分 75 |
| 11 | 维度缺失：新供应商只有入库、没有协议也没有退货 | 交付/价格/退货按可用维度归一，`missingDims` 含 `PRICE/REVERSAL`，不出 0 分 |
| 12 | 样本不足：有效入库行 2 | `sampleWarning=true` |

**反向验证（实测三条全红，恢复后 13/13 绿）**
- 去掉「一行只判一次」的去重（改成每笔入库都判一次）→ 用例 3 红：`两批到货只算一行 expected: <1> but was: <2>`。
- 把 `shortAndOverdue` 恒置 false（等于去掉 PARTIAL_LATE 分支）→ 用例 4 红：`onTimeRows` 由 0 变 1。
- 恢复「期间无入库直接返回空表」的短路 → 用例 6 红：`结果里没有供应商 885401`（未收行整行消失）。

**开发期真实踩到并已修的四个缺陷**（这段比用例表更值钱，同类报表都会遇上）
1. **把「比率」当「相对偏差」算**：`rate(actual, base)` 的定义是 `(actual/base) − 1`，退货率直接套上去得 `50/1000 − 1 = −0.95`，退货分因此被 clamp 到 100（看着「退货为零、表现极好」）。新增 `share(part, total)` 专门算比率，两处退货率改用它。真机与测试都验证过是 −0.95 才暴露，靠肉眼看分数字根本发现不了。
2. **`@RequiredArgsConstructor` 会把 `private final` 成员当构造参数，且成员变量天然跨请求共享**：第一版把「已判行的订单行 id 集合」写成成员 `noDueSeen`，一是不进构造器就编译不过，二是并发的两次请求会读到上一次的判定结果（第二次同样两批到货会被判成「已判过」）。改成 `performance()` 方法内的局部 `Map`。
3. **「最外层集合为空就返回空表」会把只依赖其它表的指标一起抹掉**：`headMap.isEmpty() → return` 让「下了单但一笔未收」的供应商整行消失（`openRows` 永远是 0）。报表的入口守卫只能挡「参数非法」，不能挡「本次没有入库」。
4. **明细 DTO 的展示字段漏回填**：`SupplierLateRow/SupplierDeviationRow` 的 `materialCode/materialName` 没填，真机抽屉里只有物料 id（坑 58 的同类，出口清单是 page / detail / 导出 / 下游）。已补 `materialMap` 一次性查询并加断言锁死。

## 6 真机验收判据（18080 + 15432）

1. `GET /reports/supplier-performance?from=2026-10-01&to=2027-01-01` 返回各供应商行，`supplierName` 回填（坑 58）
2. 造一个供应商 `M137V-S1` + 一张承诺 01-10 的订单行 + 01-05 入库 → 准时 1/1
3. 再造一行承诺 01-05 + 01-20 入库 → 逾期，`lateRows` 点出单号与天数
4. 一行分两批（01-05 与 01-30，承诺 01-10）→ 准时率仍按 1 行算，不进第二次
5. 无交期行 → `noDueRows` +1，准时率不变
6. 造协议 10 + 入库价 11 → 偏差率 10%，价格分 80，`deviationRows` 有明细
7. 造退货 50 / 入库 1000 → 退货率 5%
8. 清理造数后各计数回原值（`SELECT count(*)` 与验收前一致）

### 6.1 实测记录（2027-01-01，18080 + 15432，jar 含 M137）

造数（`tenant_id=1` 直插）：1 家供应商 `M137-SUP` + 6 张订单（行内分别是准时 / 逾期 / 拆批 / 收不齐 / 无交期 / 未收）+ 6 张 `APPROVED` 入库 + 1 条价格协议（10）+ 1 张 `APPROVED` 退货（15）。

接口实测（`from=2026-12-01&to=2027-01-01&supplierId=…`）：

| 判据 | 期望 | 实测 |
|------|------|------|
| 1 名称回填 | `supplierName` 有值 | `M137 绩效测试供应商` ✅ |
| 2 分母与准时 | 4 行分母、2 行准时 | `dueRows=4 onTimeRows=2 lateRows=2 onTimeRate=0.5000` ✅ |
| 3 逾期明细 | 逾期单点出单号与天数 | `PO-M137T-2 / MAT-001 / 5 天 / LATE` ✅ |
| 4 拆批只判一次 | 拆批行算准时一次 | 该行只出现一次，`dueRows` 未变 2 次 ✅ |
| 5 收不齐 | 首批准时但收不齐且交期已过 → PARTIAL_LATE | `PO-M137T-4 / 5 天 / PARTIAL_LATE`，`partialLateRows=1` ✅ |
| 6 无交期 / 未收 | 单列不进分母 | `noDueRows=1 openRows=1`，`onTimeRate` 分母仍 4 ✅ |
| 7 价格偏差 | 协议 10、入库 11 → 10% / 80 分 | `deviationRate=0.0263`（金额加权：390/380）`priceScore=94.7`，明细 `PR-M137T-1 11→10 = 10%` ✅ |
| 8 退货率 | 15 / 390 | `returnRate=0.0385 returnScore=80.8` ✅ |
| 综合分 | 三维齐全按 0.4/0.3/0.3 | `50.0 / 94.7 / 80.8 → 72.6 / C`，`missingDims=[]` ✅ |
| 区间守卫 | 右端点 cap 到今天、起始晚于截止报 10001 | `to` 由 `2027-03-01` 变 `2027-01-01`；`10001 开始日期不能晚于结束日期` ✅ |
| 无权限 | 未登录 10002 | `10002` ✅ |
| 清理 | 计数回原值 | 供应商 / 订单按 `M137%` 计数均 0 ✅ |

真实数据顺带验到的口径：真机既有 4 个供应商里 `SUP-E2E` 16 行入库**全部无协议、14 行无交期**，于是 `missingDims=[DELIVERY,PRICE]`、`totalScore=100/A` + `sampleWarning=true`——这正是 D8「缺失维度按剩余权重归一」与 D10「样本不足」要表达的：**分数满分但标着「不足」，用户应该去补交期与协议，而不是把这 100 分当结论**。

**浏览器回归 `e2e/m137-supplier-performance.mjs` 20 断言全绿、0 pageerror**：侧栏入口 → 首屏请求带 `from/to`（坑 68）→ 全局口径汇总 → 供应商筛选只剩一行 → 行内 `50.0% / 2 行 / 逾期 2·无交期 1 / +2.63% / 3.85% / 50.0-94.7-80.8 / 72.6 C` → 下钻抽屉两条逾期（首批晚到 / 收不齐）与偏差明细（含物料编码、11→10、来源「协议表」）→ 「本月」右端点 = 今天。脚本自造数、自清理，可重复跑。

## 7 风险

| 风险 | 应对 |
|------|------|
| 准时率被「无交期行」稀释 | D4：单列 `noDueRows` 并在页面写明，逼用户补交期 |
| 拆批把逾期摊薄 | D5：按行计一次 |
| 新供应商直接不及格 | D8：缺失维度按剩余权重归一 + `missingDims` |
| 样本太小看起来像判决 | D10：`< 5` 行标「样本不足」 |
| 把「没签协议」当 0 偏差 | D6：单列 `noAgreementRows` |
| 退货率分母用了「含税/含运费金额」 | 入库 `item.amount` 与退货 `total_amount` 都是不含税，与 M136 一致 |
| 区间右端点晚于今天导致空数据 | D2：`cap` 到今天（坑 68） |

## 8 不做清单

- 质量合格率 / 来料检验（数据在 MES 库，跨库需集成，单列候选）
- 供应商分级、黑名单、准入审批
- 权重配置与多模板考核
- 评分历史留痕（每次口径变了历史就不可比，不如不存）
- 多币种与汇率折算
