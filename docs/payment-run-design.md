# M101 应付付款排程与批量付款（Payment Run）

> 对标：SAP `F110` 自动付款程序（付款建议 → 付款运行 → 付款介质）、Oracle Payables `Payments Workbench`（选单 → 建付款批 → 打印/确认）、用友/金蝶「付款申请单 / 付款单」、Odoo `account.payment.register`（一次付款多张发票）。
> 前置：M45（核销作废）、M50（账龄时点重放）、M64（预付冲抵）、M80（应付票据）、M81（银行对账）。

## 1. 问题

应付账款现在只有**逐张核销**一个入口：`ArapController.settlePayable` → `ArapService.doSettle`，一张应付出一次付款、一条 `fin_settlement`（单号 `HX20261226-001`）、一张凭证（`biz_type=PAYMENT`、`biz_id=settlement.id`）。

真机上这个形状带来三个问题，全部是「出纳视角」的：

1. **一次银行汇款要录 N 次**。月度集中付款日，出纳手里是一张「本周到期的 18 张应付」清单，实际只发生 **1 笔**银行支出（或按供应商合并成 3 笔）。现在必须在应付页面点 18 次「付款」、填 18 次日期与方式。
2. **账簿与银行流水对不上号**。18 次核销生成 **18 张凭证**，`fin_voucher_line` 上 1002 有 18 行贷方、每行一个五位小数；而银行对账单上只有 1 行 −53,600.00。M81 的勾对是按金额一对一，18 行对 1 行只能手工挑，用户在做的是「把系统自己造出来的碎片拼回去」。
3. **没有「这一批付了什么」的载体**。付款批次的业务含义（谁在什么时候付了哪几张单、合计多少、走哪张凭证）没有单号可引用，出纳交回的单据与系统里的 18 条核销流水之间没有任何关联字段。

## 2. 目标与非目标

**做**：一个排程页 + 一个付款批单据。排程页按「到期窗口 + 供应商」列出可付应付（含逾期天数、未结额、预付款余额参考），勾选后可逐行改本次付款额；提交后生成 `fin_payment_run`（单号 `PW`）并**执行付款**：N 张应付各写一条 `fin_settlement` 留痕、回写 `settled_amount`，**整批只出 1 张凭证**（借 2202 合计 / 贷 1001|1002 合计）。付款批可作废（红冲 1 张凭证 + 回退 N 张应付）。

**不做**：SAP F110 的自动选单规则引擎（按付款条件的自动建议算法、例外清单、付款建议书版本管理）、付款审批流（接 M30）、多币种与汇率、银企直连与付款文件（`pain.001` / NACHA / 银行报盘）、同一批次内多付款方式、跨供应商合并成一张批、票据付款（走 M80）、预付自动抵扣（走 M64 页面）、批量收款（应收侧对称功能，下一轮再定）、打印银行付款清单 PDF。

## 3. 决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | **一个付款批 = 一个供应商 + 一种付款方式 + 一个付款日** | 一笔银行汇款不可能跨供应商；把多供应商塞一张批，凭证贷方仍是一行、摘要却要写 4 个供应商名，出纳拿着这张批核银行流水时无法判断「这 5 万是给谁的」。SAP F110 的付款运行也是按「公司代码 + 付款方式 + 次日期」分组产生多个付款批 |
| D2 | **批次出 1 张凭证**（`biz_type=PAYMENT_RUN`、`biz_id=run.id`），借 2202 多行（一应付一行）/ 贷 1001|1002 一行 | 这是本里程碑的核心取舍：会计口径要「一笔银行付款 = 一张凭证 = 一行银行流水」。18 张凭证的替代方案（D2-alt）见 §7 |
| D3 | `fin_settlement` 行**仍然逐张应付生成**，只把凭证归属上移到批次；`fin_settlement` 加 `batch_id` 列 | 账龄时点重放（M50）、核销明细、票据/预付校验、`settledMap` 全部按 settlement 行工作，一行代码都不用改——**留痕仍是一笔应付一条**（与 M78「期初落成既有单据的未清项」同一手法：借既有结构，不新建第二套） |
| D4 | 带 `batch_id` 的核销行**禁止单独作废**，必须作废整批 | 单笔作废会「回退一张应付、但批次凭证与银行支出还在」，账上凭空多一笔已付款的应付。文案点名批次号与下一步（坑 18：状态分流文案） |
| D5 | 付款批**存在 DRAFT 态**，`post` 才动账 | 「生成」与「执行」分开是实务需要：出纳先按建议额凑出一批（可能删掉两行），确认金额与银行账户后再执行。DRAFT 不动任何账、不占额度 |
| D6 | 付款方式整批一个，取值 `CASH` / `BANK` / `OTHER`，科目由 `ArapService.settleSubject` 决定 | **不写第二份 method→科目 映射**（坑 61）。`PREPAY` / `BILL` / `BILL_PAYABLE` 显式拒绝，并把用户指向各自的页面（复用 `doSettle` 里已有的三条拦截文案风格） |
| D7 | 排程页**只显示**供应商预付款余额，不做自动抵扣 | 抵扣是「冲抵应付」不是「付钱」，会改变凭证贷方科目（1123 而非 1002），把两种业务塞进一张批，凭证摘要说不清。参考 SAP：预付款清账（F-44）与付款运行（F110）本来就是两个事务码 |
| D8 | 到期窗口参数 `dueFrom` / `dueTo` **必填且 `dueTo ≤ 今天 + 90 天`**，另给 `includeOverdue`（默认 true） | 排程是「这几天要付哪些」，不是「查全部应付」。上限防大账套一次拉出几万行（真机应付量级百行，但接口不该依赖这个事实） |
| D9 | `payDate` ≤ 今天，`payDate` 与批次创建日解耦 | 与 M77 报销、M73 计提同一口径：业务日期由业务决定（今天去银行汇的款，可能补录昨天的日期），但不能录未来 |
| D10 | 幂等靠**状态 CAS**（`DRAFT → POSTED` 条件更新 + 查影响行数），不靠唯一索引 | `FinanceService.post` 对 `(biz_type,biz_id)` 是「查到就返回」的幂等语义，不抛异常（坑 52）；并发两个 `post` 必须靠 CAS 挡住重复回写 |
| D11 | 部分付款允许：行级 `amount ≤ 未结额`，`amount < 未结额` 时应付置 `PARTIAL` | 实务常见（凑整付款、留尾款）。**但**每行 `amount > 0`，且整批合计 > 0（0 金额行不进凭证，坑 35/45） |
| D12 | 作废只允许 `POSTED`，且**红冲日期取今天**、不 void 原凭证 | 与 M45 核销作废完全同构（原凭证常落在已关账月份，物理冲不了；void 会让凭证从账页消失） |
| D13 | 新增 2 个权限码，**动态取号**（当前 `max(id)=205` → 206/207） | 坑 48：写死 id 会撞已占号段且静默成功；坑 56：批量 INSERT 逐条写，不用「一条语句 + 同一子查询取号」 |
| D14 | 凭证业务类型新增 `PAYMENT_RUN`（中文「批量付款」）与 `PAYMENT_RUN_REVERSAL`（「批量付款红冲」），同步 `VoucherBizType` 枚举 | 前端业务类型字典已收归后端（M74），漏加会让明细账显示原始码（坑 39） |
| D15 | **不动** `PeriodCloseChecklist`、账龄、余额表、现金流量表取数 | 凭证科目与方向与逐笔付款完全一致（借 2202 / 贷 1001|1002），三张报表口径天然不变；加新检查项会改掉一批既有测试的前置（坑 87） |

## 4. 口径

### 4.1 候选行（排程）

| 字段 | 口径 |
|---|---|
| `payableId` / `docNo` / `bizNo` / `bizType` | 应付单本体 |
| `dueDate` / `overdueDays` | `overdueDays = max(0, today − due_date)`，`due_date` 为空按 `biz_date` 兜底 |
| `amount` / `settledAmount` / `unsettledAmount` | `unsettled = amount − settled_amount`；**只选 `unsettled > 0`** |
| `suggestedAmount` | 默认 = `unsettled`（本项目没有付款条件主数据，D2 的「到期日」已由采购入库时按供应商账期算好） |
| `prepayBalance` | 该供应商 `fin_prepayment` 未冲抵余额合计，**仅参考**（D7） |

分组：按 `supplierId` 升序，组内按 `dueDate` 升序（逾期最久的排最前）。响应顶部给 `totalUnsettled`、`dueCount`、`overdueCount`（**跟筛选走**，页面内自证——与 M82 指标卡同口径，刻意不同于存货估值表的「汇总一律全量」）。

### 4.2 执行付款（`post`）

```
for each item:
  ap = selectById(payable_id)；不存在 → 10004
  ap 状态必须 OPEN / PARTIAL；否则 30002（点名单号与状态）
  amount ≤ ap.amount − ap.settled_amount，否则 10001（点名剩余）
  ap.settled_amount += amount；status = 全额 ? SETTLED : PARTIAL；updateById 查影响行数（坑 52）
  insert fin_settlement(settle_type=PAY, target_id=payable_id, amount, settle_date=run.payDate,
                        method=run.method, status=NORMAL, batch_id=run.id, doc_no=HX…, remark="付款批 PW…" )
凭证（1 张）：借 2202 合计（每行一条，摘要带应付单号）、贷 1001|1002 合计（摘要「批量付款 PW… / N 笔 / 供应商名」）
run.status = POSTED；run.voucher_id/doc_no 回填
```

同事务：任一行失败整批回滚（不出现「付了三张、两张没付、凭证却记了」）。

### 4.3 作废（`void`）

```
run 必须 POSTED；红冲凭证日期 = 今天（D12）
逐行：ap.settled_amount −= amount；status 从 SETTLED/PARTIAL 回到 PARTIAL/OPEN
      settlement 行 status=REVERSED、reversed_date=today
红冲凭证：贷 2202（每行一条）/ 借 1001|1002 合计，biz_type=PAYMENT_RUN_REVERSAL、biz_id=run.id
run.status = VOID
原批次凭证保持 POSTED（不 void）
```

账龄表按 `settle_date <= asOf` + `status <> REVERSED` + `reversed_date > asOf` 重放（M50 既有口径），作废后自动回到「当时未结」，无需改一处代码。

### 4.4 展示字段（坑 58：每个出口都要过）

- 核销明细 `FinSettlement.voucherDocNo` 的回填：带 `batch_id` 的行按 `PAYMENT_RUN` + `batch_id` 反查批次凭证号，其余仍按 `PAYMENT` + `settlement.id` 反查。
- 付款批列表：`supplierName`（`@TableField(exist=false)`，page / detail 两个出口都要填）。
- 应付列表新增「付款批」列或详情项？**不做**——一张应付可能分多次付、每次不同批，单值字段说不清；应付详情已有核销明细，批次号在核销行摘要与批次页可查。

## 5. 表结构（V88）

```sql
fin_payment_run
  id BIGINT PK, tenant_id, version, 审计字段, deleted
  doc_no VARCHAR(32)      -- PW + yyyyMMdd + 3 位，uk(tenant_id, doc_no)
  supplier_id BIGINT      -- 一个批一个供应商（D1）
  method VARCHAR(16)      -- CASH / BANK / OTHER
  pay_date DATE
  total_amount DECIMAL(18,4)
  item_count INT
  status VARCHAR(16)      -- DRAFT / POSTED / VOID
  voucher_id BIGINT, voucher_no VARCHAR(32)
  remark VARCHAR(255)

fin_payment_run_item
  id BIGINT PK, tenant_id, version, 审计字段, deleted
  run_id BIGINT, payable_id BIGINT, payable_doc_no VARCHAR(32)
  due_date DATE, unsettled_amount DECIMAL(18,4), amount DECIMAL(18,4)
  uk(tenant_id, run_id, payable_id)   -- 同一批不重复收同一张应付

fin_settlement 加列 batch_id BIGINT（NULL = 原逐笔核销）
  idx(tenant_id, batch_id)
```

## 6. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/finance/payment-run/candidates` | `fin:payment-run:view` | 排程候选（供应商分组 + 汇总） |
| GET | `/api/v1/finance/payment-run` | `fin:payment-run:view` | 批次列表（分页、按状态/供应商/日期筛） |
| GET | `/api/v1/finance/payment-run/{id}` | `fin:payment-run:view` | 批次详情（含行、供应商名、凭证号） |
| POST | `/api/v1/finance/payment-run` | `fin:payment-run:manage` | 建批（DRAFT），请求带 `supplierId/method/payDate/items[{payableId,amount}]` |
| POST | `/api/v1/finance/payment-run/{id}/post` | `fin:payment-run:manage` | 执行付款（CAS + 1 张凭证） |
| POST | `/api/v1/finance/payment-run/{id}/void` | `fin:payment-run:manage` | 作废（红冲 + 回退） |
| DELETE | `/api/v1/finance/payment-run/{id}` | `fin:payment-run:manage` | 删草稿（仅 DRAFT） |

## 7. 被否掉的方案

**D2-alt：循环调用 `ArapService.doSettle`，每张应付出 1 张凭证**。实现最省（几乎零新逻辑、作废能力现成），但把它否掉的原因是本里程碑要解决的问题本身：18 张凭证 = 1002 上 18 行贷方，而银行流水只有 1 行，M81 勾对与明细账阅读成本成倍增加，出纳交单时也对不上。**代价必须写清**：本方案要让 `fin_settlement` 的「一次核销一张凭证」不变量分叉（带 `batch_id` 的行由批次承担凭证），连带 `reverseSettlement` 加一条「带 batch 的行请作废整批」的守卫（D4）。分叉是有意的、且被守卫堵住的；不分叉的选择是长期带着上面三个问题。

**D-alt2：新建 `fin_payment` + `fin_payment_item` 作为第二套核销留痕**。会让账龄、核销明细、`settledMap`、票据校验、预付校验全部出现两个来源（坑 62：两套账必然两个数字），故不采。

**D-alt3：批次内一条 `fin_settlement` 合计金额、`target_id=0`**。破坏 `fin_settlement` 的 `target_id` 语义（核销对象），账龄重放与作废回退全部要改，收益为零。

## 8. 风险与反向验证

| 风险 | 处置 |
|---|---|
| 「一核销一凭证」不变量分叉后，别的代码假定它成立 | 全仓 grep `biz_type = 'PAYMENT'` 的读取点（明细账、`voucherDocNo` 回填、作废校验），逐个核对；测试断言「带 batch 的 settlement 在 `PAYMENT` 下查不到凭证」 |
| 批次内某行被并发单独核销（页面另开一个 tab） | `post` 时逐行重查未结额并在 `updateById` 查影响行数（坑 52）；测试用「先改一张应付再 post」模拟 |
| 作废与期间关账 | 红冲日期取今天 → 今天所在期间关账则 `FinanceService.post` 抛 `30004`，整批回滚；测试造「已关账期间」 |
| 凭证借贷不平 | 贷方一行合计 vs 借方 N 行合计，比较用 `BigDecimal` 精确相等（同一批金额同源，无舍入差） |
| 前端把 19 位 id 当数字 | 所有 id 一律 `string`（M95–M100 已把门禁挂 prebuild） |

## 9. 测试清单（`PaymentRunTest`，预估 18–20 例）

1. 候选只回未结 > 0、按供应商分组、逾期天数口径（含 `due_date` 为空回退 `biz_date`）
2. 候选窗口上限（`dueTo` 超今天 +90 天抛 10001）、`includeOverdue=false` 时逾期行不出现
3. 建批：跨供应商拒绝、同一应付重复出现拒绝、`amount > 未结` 拒绝、`amount ≤ 0` 拒绝、`method=PREPAY/BILL` 拒绝（指向各自页面）
4. `post`：全额 → 应付 `SETTLED`；部分 → `PARTIAL` 且未结额正确
5. `post`：**一张**凭证、借方 N 行合计 = 贷方 1 行合计、`biz_type=PAYMENT_RUN`、日期 = `payDate`
6. `post` 幂等：重复调用第二次不新增凭证、不重复回写
7. `post` 期间关账 → `30004` 且整批回滚（应付未变、无 settlement 行、无凭证）
8. `post` 中途一行状态被改（模拟并发核销）→ 整批回滚
9. 带 `batch_id` 的 settlement 单独 `reverseSettlement` → 被拒并点名批次号
10. `void`：红冲凭证对称、应付回退、settlement 全行 `REVERSED` + `reversed_date`
11. `void` 后账龄表（`AgingService`）回到作废前的数（时点重放正确）
12. `void` 非 POSTED（DRAFT/VOID）→ 拒
13. 删草稿：POSTED 拒删
14. `voucherDocNo` 回填：带 batch 的行显示批次凭证号
15. 权限：摘掉 `fin:payment-run:manage` → `10003`
16. 凭证业务类型字典含 `PAYMENT_RUN` / `PAYMENT_RUN_REVERSAL`

## 10. 迁移与权限

- `V88__payment_run.sql`：两张新表 + `fin_settlement.batch_id` + 索引；权限 206/207 **动态取号**（`COALESCE(MAX(id),0)+1`，逐条 INSERT），并授给 `sys_role.id=1`（ADMIN）用 `NOT EXISTS` 幂等。
- 前端菜单三处同批（坑 49）：`router/index.ts` 路由 `/finance/payment-run`、`views/layout/Index.vue` 手写 `menus` 数组、`sys_permission` 权限行。侧栏菜单项 `meta.permission = 'fin:payment-run:view'`。

## 11. 验收口径

- 后端测试全绿 + 相邻 3–5 个类回归（`ArapSettlementTest` / `ArapAgingTest` / `PrepaymentTest` / `BankReconciliationTest`）
- 真机：造 3 张应付（同一供应商）+ 1 张另一供应商 → 建批（1 批 3 张、部分付款 1 张）→ `post` → 核对 1 张凭证借贷合计、`fin_settlement` 3 行 `batch_id`、应付状态与未结额、账龄表数字；再 `void` → 核对红冲凭证与应付回退；数据清理干净
- 浏览器回归 `e2e/m101-payment-run.mjs`（≥ 20 项，含侧栏入口、候选勾选、改额、建批、执行、作废、列表筛选）

## 12. 交付记录与 4 处实现偏差（2026-12-26）

1. **截止日缺省 = 今天**（原 §6 写「必填」）：前端首屏 `onMounted` 不带区间就调 `candidates`，必填会直接 10001、候选区永远空白。这条属于「用户能不能不填」的入口判断，不该写在服务层（坑 70），现已 `dueTo == null → today`，并补 `candidatesDefaultDueToToday`（明天到期的不进候选）。
2. **`includeOverdue` 是「排除逾期」而不是「只看逾期」**：字段名与直觉相反，前端第一版复选框绑 `v-model="includeOverdue"` + 文案「只看已到期」+ 初值 `false` → 首屏 0 组（而指标卡仍显示逾期 2 张，页面自相矛盾）。改为 `hideOverdue`（默认不勾、请求传 `!hideOverdue`），AGENTS 坑 200。
3. **`overdueDays` 用 `int` 不用 `long`**：全局 `Long → ToStringSerializer` 会把「天数」这一串计数也变成 `"96"`，前端类型写着 `number` 就是假的（算术与比较靠运行时强转侥幸不出错）。凡「计数 / 天数 / 笔数」这类新增 DTO 字段一律 `int`（坑 124 的同族）。
4. **`post` 的两条更新写法**：CAS 用 `update(patch, wrapper)` 时**不能**在 wrapper 里再 `.set(updatedTime)`（`MetaObjectHandler` 已填，PG 报 multiple assignments，坑 86）；回填凭证号用 `updateById(patch2)` 时**必须** `patch2.setId(id)`，否则 `WHERE id = null` 静默 0 行、凭证号回填不上（坑 198）。

**真机验收数据（2026-12-26，鑫达五金厂）**：`PW20261226-001` 两张应付全额 400 → `PZ20261226-257` 三行（2202 借 300 / 2202 借 100 / 1002 贷 400）；作废 → `PZ20261226-258` 红冲 400/400，应付回 `OPEN`、两条 `HX` 核销行 `REVERSED` + `reversed_date`；`PW20261226-002` 部分付 100 → `PZ20261226-259`（2202 借 100 / 1002 贷 100），`YF20261221-003` 转 `PARTIAL` 余 200 仍在候选区。测试 `PaymentRunTest` 21 例 + 相邻 16 类 250 例全绿，e2e 21 OK / 0 FAIL。
