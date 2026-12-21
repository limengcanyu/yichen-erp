# M32 会计期间关账（期间外禁止记账 / 冲销）

> 对标：SAP `OB52`（过账期间开关）/ 金蝶、用友「会计期间关账」/ Odoo `account.move` 的 `date` 锁定 + `account.lock`。
> 本文只覆盖中小制造必需的一步：**关掉的月份不能再往里写账**，以及关错了能按规则反关。不做结转损益、不做业务-财务全面对账。

## 1. 现状（先讲事实）

- 凭证表 `fin_voucher`（V11）只有 `voucher_date DATE`，**没有期间字段，也没有任何「这月关门了」的状态**。
- 记账入口 `FinanceService.post` 的凭证日期：`req.voucherDate != null ? req.voucherDate : LocalDate.now()`。
- 业务侧（采购入库、销售出库、发票、应收应付）传不传日期，决定了关账到底能拦到谁 —— 这是本设计的核心事实，见 §1.1。

### 1.1 谁会落到「过去的月份」

| 调用方 | 凭证日期 | 关账后能否绕过 |
|---|---|---|
| 采购入库审核 / 销售出库审核 / 发票 / 应收应付核销 | 不传 → `LocalDate.now()` | **绕不过**（永远落在审核当天所在月） |
| 成本重估 `CostAdjustVoucherPoster` | 传原凭证日期（跨月） | 能，**必须拦**（改已关月份 = 改历史账） |
| 冲销 `voidVoucher` | 不产生凭证，但会把原凭证置 `VOID` | 能，**必须拦** |

**注意：本系统没有手工记账 HTTP 接口**（`FinanceController` 只有查询/冲销，`FinanceService.post` 是内部方法，调用方只有业务审核与成本重估）。所以造「上月凭证」只能走 service 层（测试即如此），这也意味着关账不存在「用户手工补一张上月凭证」的口子。

所以「关账」在本系统的价值是：**不允许事后往已关月份改账、冲账**（成本重估回填原日期、冲销），外加「关掉当月后，当天新审核的业务单据会被挡住」这一正确副作用。页面提示必须写清：关账挡的是「往该月写/改/冲」，不是「拦住上月单据在今天审核」——后者由业务单据日期决定，与记账无关。

## 2. 方案取舍

| 方案 | 结论 |
|---|---|
| 在 `fin_voucher` 加 `period` 列 | ❌ 双份真值（`period` 必须恒等于 `to_char(voucher_date)`），改日期就会不一致 |
| 独立 `fin_period` 表，只存「关掉的期间」 | ✅ 采用。**没有行 = 未关账（OPEN）**，不预生成未来期间 |
| 启动时自动预生成 36 个期间 | ❌ 中小企业不爱跑初始化，空表语义已经够用；预生成还要处理「期间被删」 |
| 关账顺便结转损益 | ❌ 单列 M33。结转要动 6001/6401 一批分录、要本年利润科目、要期初余额体系，一次做不干净 |
| 关账前校验「所有业务单据都已记账」 | ❌ 需要业务-财务对账清单，单列。本期只做能自证的三条（§3.3） |

## 3. 口径（C1..C12）

- **C1 期间粒度 = 年月**，`period VARCHAR(7)` 形如 `2026-12`，唯一索引 `(tenant_id, period) WHERE deleted = FALSE`；与凭证的对应关系一律用 `to_char(voucher_date,'YYYY-MM')` 现算，**不落冗余列**。
- **C2 无行 = 未关账**。记账准入只判断「这个月份有没有 CLOSED 行」，不要求期间必须先创建。
- **C3 记账准入**：`FinanceService.post` 在写任何数据前校验 `voucher_date` 所属期间不是 CLOSED，否则 `30003`「期间 2026-11 已关账，不能记账」。手工凭证与业务凭证走同一个方法，一处拦截全部生效。
- **C4 冲销准入**：`voidVoucher` 同样校验原凭证日期所属期间，`30003`「期间 2026-11 已关账，不能冲销」。
- **C5 关账前置校验三条**（都可解释、都不依赖别的模块）：
  1. 期间必须 **≤ 当前月**（不允许关未来月份，`30002`「不能关闭未来期间」）；
  2. 该期间内不存在借贷不平衡的 `POSTED` 凭证（防御性，`30003` 列出单号）；
  3. 该期间当前不是 CLOSED（重复关账 `30002`）。
- **C6 关账是状态迁移**，落 `status=CLOSED` + `closed_by` + `closed_time` + 可选 `remark`；一个期间只有一行，反关账改回 `OPEN` 并记 `reopened_by/time/reopen_reason`（**不删行**，留「曾经关过」的痕迹）。
- **C7 反关账只允许「最近一个已关期间」**：取 `max(period) WHERE status=CLOSED`，不等于目标期间就报 `30002`「只能反关最近一个已关期间（当前为 2026-12）；更早期间需先依次反关」。理由：允许隔月反关等于把中间月份的开闭状态搞乱，报表无法解释。
- **C8 反关账必须填原因**（`reopenReason` 非空，`10001`），因为它是「改已发布财务状态」的动作，人必须留下为什么。
- **C9 权限分三档**：看列表 `fin:period`（菜单，`/finance/periods`）、关账 `fin:period:close`、反关账 `fin:period:reopen`（BUTTON 权限，可只给财务负责人）。
- **C10 期间列表要能自证**：每行带 `voucherCount / debitTotal / creditTotal`（一次 `GROUP BY to_char(voucher_date,'YYYY-MM')` 取，不做 N+1），页面再加一列「平衡/不平」，关账前不用再开余额表。
- **C11 成本重估落已关期间直接拒**：`CostAdjustVoucherPoster` 传原凭证日期，落到 CLOSED 期间时冒 `30003`，**不自动改到当期**——改到当期等于把上月成本差异灌进本月，口径静默变化比报错可怕。提示文案带「原期间 X 已关账，差异请走当期调整」。
- **C12 MES 零改动**。MES 不记账，只读库存与单据。

## 4. ERP 侧改动

**迁移 V42**
- `fin_period`：`id / tenant_id / period VARCHAR(7) / status VARCHAR(16) DEFAULT 'OPEN' / closed_by / closed_time / reopened_by / reopened_time / reopen_reason` + BaseEntity 全套（`doc_no / version / created_* / updated_* / deleted / remark`）。
- `CREATE UNIQUE INDEX uk_fin_period ON fin_period (tenant_id, period) WHERE deleted = FALSE`。
- 权限种子：`fin:period:close`、`fin:period:reopen`（id 先查真库 `max(id)`，`WHERE NOT EXISTS (code)` 兜重复执行），挂 ADMIN 角色。

**代码**
- `entity/FinPeriod`、`mapper/FinPeriodMapper`（含 `@Select` 统计：按期间 group by 的凭证数/借贷合计）。
- `service/FinPeriodService`：`list()`（近 12 个月 + 有凭证月份 + 已关月份三者的并集，左连统计）、`close(period, remark)`、`reopen(period, reason)`、`requireOpen(LocalDate voucherDate)`（供记账/冲销调用，内部查 CLOSED）。
- `FinanceService.post` / `voidVoucher` 调 `requireOpen`；`CostAdjustVoucherPoster` 不单独改（它走 `post`，天然被拦），但要把 `30003` 文案补上「差异请走当期调整」。
- `controller/FinPeriodController`：`GET /api/v1/finance/periods`、`POST /api/v1/finance/periods/{period}/close`、`POST /api/v1/finance/periods/{period}/reopen`。

## 5. 前端改动

- 新页 `views/finance/Period.vue`（路由 `/finance/periods`，菜单与路由都挂 `fin:period`）：表格列为「期间 / 状态 / 凭证数 / 借方合计 / 贷方合计 / 平衡 / 关账时间 / 备注或反关原因」，行操作「关账」（`fin:period:close`）「反关账」（`fin:period:reopen`）。不显示关账人 id —— 操作人由 `sys_oper_log` 追溯，页面显示裸 id 只会制造噪声。
- 关账用 `ElMessageBox.confirm`，反关账用 `ElMessageBox.prompt` 收原因（**取消要 `.catch(() => null)`**，见 M30 踩坑）。
- 顶部提示条写死本设计的关键事实：「关账只拦「往该月补账/冲账」；业务单据按审核日入账，不受影响」。
- 已关期间行整行淡灰 + 「已关账」tag，反关账按钮只在「最近一个已关期间」上出现（前端也按 C7 判一次，避免用户点出一堆报错）。

## 6. 自审

- **Q1 不做结转损益，财务能用吗？** 能。结转是把损益科目余额转本年利润，属「出报表前的一步」，与「关门禁止补账」是两个问题；现在科目余额表 + 利润表已能出数，只是没有「本年利润累计」行。
- **Q2 为什么关账校验不查「业务单据是否都已生成凭证」？** 那需要一张「业务单据 ↔ 凭证」的缺口清单（哪些入库单还没记账），属对账功能；本期三条校验都能在 `fin_*` 内自证，不跨模块。
- **Q3 反关账只允许最近一个，会不会太死？** 这是有意为之：财务上「隔月反关」会让中间月份的开闭历史无法解释。要反关更早的，依次反关即可，每步都留痕。
- **Q4 `requireOpen` 放在 `post` 里会不会影响 MES 推送单？** 不会：MES 推的是入库/出库，凭证日期取 `now()`，永远在当前月；只有当期被关（且是当天关的）才会撞，属正确行为。
- **Q5 已关期间的凭证能不能删？** 凭证没有删除接口（只有 `VOID`），C4 已拦冲销，所以等于不能动。
- **Q6 期间列表「近 12 个月」是硬编码吗？** 是，前端固定取「当前月往前 11 个月」+ 后端返回的「有凭证/已关账」月份并集，避免用户看不到更早的已关期间。
- **Q7 关账要不要二次确认？** 要，前端 `confirm` 显示「该期间 N 张凭证、借方合计 X」再确认，避免误点。
- **Q8 测试怎么造数？** 直接 `FinanceService.post` 传指定 `voucherDate`（手工凭证路径），不需要造业务单据。

## 7. 测试计划（`FinPeriodCloseTest`，7 个用例覆盖下面 8 条口径；第 3、4 条合并为一个用例）

1. 关账当前月 → 再记一笔当月凭证被拒 `30003`。
2. 关账后 `reopen` → 同一笔凭证可记账。
3. 重复关账 → `30002`；重复反关账 → `30002`。
4. 关未来月份 → `30002`「不能关闭未来期间」。
5. 已关 2026-11、2026-12，反关 2026-11 → `30002`（只能反最近一个）；先反 2026-12 再反 2026-11 → 成功。
6. 已关期间的凭证冲销 → `30003`；未关期间冲销正常。
7. 期间列表统计：某月 2 张凭证（借 100 / 贷 100）→ `voucherCount=2`、`debitTotal==creditTotal==100`、`status=OPEN`；关账后 `status=CLOSED` 且 `closedBy` 有值。
8. 反关账不填原因 → `10001`。

## 8. 本次不做

- 结转损益（→ M33）、期初余额录入、财务报表的「本年利润」行。
- 业务单据 ↔ 凭证的缺口对账清单。
- 按会计年度（而非自然年）划分期间、13 期调整期（SAP 的 special period）。
- 关账通知/邮件、定时自动关账。

## 9. 交付记录（2026-12-21）

**迁移** `V42__accounting_period.sql`：`fin_period` + 权限种子 `130 fin:period` / `131 fin:period:close` / `132 fin:period:reopen`（写前查真库 `max(id)=129`，`WHERE NOT EXISTS` 兜重复执行），ADMIN 角色自动授权。

**代码**
- 新增：`entity/FinPeriod`、`mapper/FinPeriodMapper`（`statByPeriod` 一次 GROUP BY；`selectUnbalancedDocNos` 关账前置校验）、`dto/PeriodStat`、`dto/PeriodView`、`dto/PeriodActionRequest`、`service/FinPeriodService`（`requireOpen` / `list` / `close` / `reopen` / `periodOf`）、`controller/FinPeriodController`。
- 修改：`ErrorCode` 加 `PERIOD_CLOSED(30004)`；`FinanceService.post` 与 `voidVoucher` 各插一行准入（`post` 里先算 `voucherDate` 再校验，落库复用同一个变量）；`CostAdjustVoucherPoster.post` 捕获 `30004` 换成「原凭证期间 X 已关账，成本重估差异不能回写该期间；差异请走当期成本调整」。
- 前端：`api/finance.ts`（`FinPeriod` + 3 个方法）、`views/finance/Period.vue`、`router/index.ts`、`views/layout/Index.vue`（菜单 + 搜索索引）。

**测试**：`FinPeriodCloseTest` 7 例全绿；ERP 全量 **241/241**（`/tmp/m32-full.log` 首跑受 Docker 内存影响，15 类按 5 类一批分 3 批重跑全绿，详见 `docs/progress-log.md` 的 M32 段）。

**真机 10 项 + 浏览器回归**：见 `docs/progress-log.md`。截图 `docs/images/m32-period-close.png`、`m32-period-closed.png`、`m32-period-reopened.png`。

**验收中发现并修掉的一处显示问题**：反关账保留 `closed_time` 作历史痕迹，但列表「有值就显示关账时间」让未关账的行看着像已关账。改为未关账且曾关过的行显示灰色「曾于 X 关账」。
