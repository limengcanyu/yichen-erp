# 科目明细账与总账（M74）设计

> 目标：补齐财务最基础、也是唯一还缺的两张账——**科目明细账**（回答「这个科目的每一笔是怎么来的」）与**总账**（回答「这个科目每月余额怎么走的」）。
> 对标用友/金蝶的「三栏式明细账 + 总账」、SAP 的 `FBL3N`（行项目）/`FAGLB03`（余额）、Oracle GL 的 Account Inquiry。只做「单科目 + 期间」的两张只读账，不做多栏式/外币式/辅助核算。

## 1. 现状核实

1. **全仓没有任何科目明细账/总账实现**：`grep -rn "明细账\|generalLedger\|detailLedger\|ledger"` 在 Java / Vue / TS 里的命中全部是业务口径报表——`CostLedgerResponse`（存货成本明细账，M40）、`SubcontractLedger`（委外台账）、`Analysis.vue`（账龄/周转）。财务科目维度的逐笔账、月度账均为 0。
2. **数据量（真机实测，2026-12-25）**：`fin_voucher` 289 张（`POSTED` 282 / `VOID` 7），业务日期 `2026-09-01 ~ 2026-12-31`；`fin_voucher_line` 655 条；`fin_account` 51 个科目。
3. **期间分布极不均匀**：`2026-09` 4 张、`2026-10` **一张都没有**、`2026-11` 5 张、`2026-12` 280 张。→ 总账必须能显示「整月无发生额」的行，否则 10 月会凭空消失。
4. **最热科目单科目分录数**：`1405 库存商品` 237 条、`5001 生产成本` 105 条、`5002 生产成本差异` 59 条；其余均 < 50。→ 单科目全量返回完全可行（上限按 20000 设计，真机天花板差两个数量级）。
5. **`fin_voucher_line.doc_no` 全为 NULL**（`count(*) filter (where doc_no is null)` = 655 / 655）：`FinanceService.post` 只给凭证头设 `docNo`，分录行从不设。→ **明细账的凭证号必须从凭证头 join 取，取行表的 `doc_no` 一定拿不到号**。
6. **真机存在 1 张未来日期凭证**：`PZ20261221-151` / `voucher_date = 2026-12-31` / `PERIOD_CLOSING` / 借贷各 12,328.7648（M33 期末结转写月末日期，今天 12-25）。涉及 `5001 / 6001 / 6401 / 6602 / 6711 / 4103` 六个科目，其中 `6001 主营业务收入` 被借记 2,060.00。→ 「明细账默认截止到今天」对 `6001` 会漏掉这笔，且**损益类科目会显示一个借方余额**（收入被结平的那一半还没发生），用户必然以为账错。必须显式提示（D17）。
7. `fin_voucher_line.status` 默认 `'NORMAL'`（DDL default），不代表凭证状态；**凭证状态只认 `fin_voucher.status`**。
8. 索引：`idx_fin_voucher_line_subject`（subject_code）、`idx_fin_voucher_line_voucher`（voucher_id）、`idx_fin_voucher_date`（tenant_id, voucher_date）齐备，join 取数有索引可用。
9. `fin_account` **没有层级字段**（无 `parent_code`、无 `level`），51 个科目**全部是 4 位码**。→ 「一级科目含下级」只能靠编码前缀，且当前真机无子科目，属「为将来预留」的能力。
10. **没有未映射科目**（分录里出现的 `subject_code` 全部能在 `fin_account` 找到，orphan = 0），但 `ProfitStatementTest` 会造未映射科目，代码必须兜底（用分录冗余的 `subject_name`）。
11. `FinanceService.subjectBalance(from, to)` 是唯一现成的科目口径取数：只统计 `POSTED`；`from=null` 时期初一律 0，否则期初 = `voucher_date < from` 的累计；余额方向按 `category`——`ASSET`/`EXPENSE` 取「借−贷」，其余取「贷−借」；行集合 = 期初有余额或本期有发生额；按 `subjectCode` 升序。内部 `accumulate` 是「先查凭证 id 列表再 `IN` 查行」的两段式。
12. 前端已有 `views/finance/SubjectBalance.vue`（科目余额表：科目编码/名称/类别/期初余额/借方发生额/贷方发生额/期末余额 7 列，只有一个 `el-date-picker` daterange）。**它就是「科目汇总表」，与总账不重复**（D9）。
13. 凭证业务类型的中文名字典**只存在于前端** `views/finance/VoucherList.vue` 的 `BIZ_LABELS`（22 项），而真机凭证表 `select distinct biz_type` 有 **24 项**，其中 **5 项落在字典缺口里、正以原始码显示**：`INV_CHECK`（盘点）、`MANUAL_ADJUST`（库存修正）、`INV_SERIAL_DISPOSAL`（序列号处置）、`PROD_RECEIPT`（生产完工）、`PROD_ISSUE`（生产领料）。字典总缺口 7 项（另两项 `ARAP_OPENING`、`INVENTORY_IMPAIRMENT` 真机暂无凭证但已能产生）。这是坑 61 的第 N 次复现；明细账每行都要显示业务类型中文名，若再抄一份字典就是第三份副本（D14）。
14. **没有「全部科目」列表接口**：只有 `GET /finance/opening/subjects`（`OpeningBalanceService.selectableSubjects`），且它只返回资产/负债/所有者权益（期初口径）。明细账要能选任意科目（含 5xxx 成本、6xxx 损益），**必须新增一个全量科目列表接口**（D18）。
15. 报表族权限统一是 `fin:report`（科目余额表/资产负债表/现金流量表/利润表/存货跌价共用），路由在 `router/index.ts`，**侧栏菜单真值在 `views/layout/Index.vue` 的手写 `menus` 数组**（坑 49）。

## 2. 范围

**做**
- **科目明细账**：选一个科目 + 日粒度期间，逐笔列出「日期 / 凭证号 / 业务类型 / 业务单号 / 摘要 / 科目 / 借方 / 贷方 / 方向 / 余额」，带期初余额、本期合计、本年累计、期末余额。
- **总账**：选一个科目 + 期间，按自然月汇总「月初余额 / 本月借方 / 本月贷方 / 月末余额 / 当月凭证张数」，**无发生额的月份也出行**。
- **含下级科目**开关：`includeChildren=true` 时把该科目编码前缀下的所有下级科目一并汇总（当前真机无子科目，为将来 6 位明细科目预留）。
- **凭证业务类型字典接口**（`GET /finance/voucher-biz-types`），后端成为唯一来源；前端 `VoucherList.vue` 与新的明细账页共用一份，顺手补齐 7 个缺失类型。
- **全量科目列表接口**（`GET /finance/subjects`），供明细账页的科目下拉使用（D18）。

**不做（明确划出边界）**
- 多栏式明细账（数量金额式 / 外币式）——凭证分录没有数量、没有币种字段，做不出来。
- 辅助核算明细账（按部门 / 项目 / 客户 / 供应商）——`fin_voucher_line` 没有 aux 维度，要做等于先重做凭证分录结构。
- 跨科目并排对照、科目 × 月份矩阵（12 月 × 3 列 = 36 列，宽表必被挤出可视区，坑 43/59）。「全部科目一行一科目」就是已有的科目余额表，不重复造。
- 明细账 Excel 导出、打印模板、图表、定时推送、邮件。
- 凭证穿透（点凭证号跳到凭证详情抽屉）——凭证详情接口 `GET /finance/vouchers/{id}` 已有，但需要额外权限 `fin:voucher`，且本页权限只有 `fin:report`，划到后续里程碑。
- 任何写操作（反记账、红冲、调账）。

## 3. 决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | 数据源：`fin_voucher`（`status='POSTED'`、`deleted=false`）**join** `fin_voucher_line`（`deleted=false`），一条 `@Select` 取全字段。不复用 `subjectBalance` 的「先查 id 再 IN」两段式 | 明细账要按日期排序 + 逐笔行，两段式会先把 280 张凭证的 id 全捞出来再分块 IN，多一次往返且拿不到 `voucher_date` 排序键（只能内存排）；join 直接出有序行。索引齐备（§1.8）。**但期初/合计的口径必须与 `subjectBalance` 逐字一致**，靠测试锁死（§6-T3） |
| D2 | 排序键固定为 `voucher_date, doc_no, line_no, id`；**凭证号取凭证头的 `doc_no`**（行表 `doc_no` 全 NULL，§1.5），**业务类型/业务单号也取凭证头** | 不写死 `id` 兜底时，同日多张凭证的先后依赖 PG 物理顺序，同一请求两次可能出两个余额序列（逻辑删除后 `doc_no` 可复用，但同一时刻不会重号）。余额是可累加量，顺序必须确定 |
| D3 | 余额只在**一列**里给**带符号、且方向已对齐科目**的值（口径与 `subjectBalance.balance` 完全一致：借方科目 `借−贷`、贷方科目 `贷−借`），另给 `direction`（`借`/`贷`/`平`）；前端显示 `abs(balance)` + 方向 | 同口径让「明细账末行余额 == 余额表期末余额」是**直接相等**断言（T3），不用在页面/测试里补偿方向；`direction` 负责解决方向翻转的可读性——`signed>0` 是科目默认方向、`<0` 是反方向（`1002` 出现贷方余额 → `-80` + `贷`）。给绝对值会丢掉符号信息，让勾稽退化成「比绝对值」这种弱断言。**注意「借−贷」原始值不能直接当余额列**：贷方科目正常余额在原始值下恒为负、方向标签会终身写 `借`（详见 §4.1 方向规则下的说明） |
| D4 | **期初不放进 `rows`**，单独出 `openingBalance / openingDirection`，前端在表头下方粘一条独立的「期初余额」行 | 期初若混进 rows，会污染「本期合计」（要跳过它）、分页（页码偏移）、行数统计三处；表格 `show-summary` 也会把它算进去。独立字段最干净 |
| D5 | **含下级靠编码前缀**：`code = X OR (code LIKE X% AND length(code) > length(X))`；不引入 `parent_code` 迁移 | `fin_account` 无层级字段；51 个科目全 4 位，前缀匹配对 4 位码只命中自身，**不会误纳**。将来若引入 6 位明细科目，前缀匹配正是期望行为。加层级字段要做迁移 + 维护界面，当前零收益 |
| D6 | **全量返回，不做服务端分页**；`MAX_ROWS = 20000`，查之前先 `count(*)` 探，超限直接抛 `10001`「该科目在所选期间内的分录超过 20000 条，请缩小期间范围」。前端用固定高度表格滚动 | 真机天花板 237 行，分页只会带来「余额怎么从中间开始」的解释成本；上限保护挡的是「十年数据一次拉」的极端场景，且用 count 探针可以在加载前拦住，不吃内存 |
| D7 | 合计给三组：`periodDebit/periodCredit`（区间内）、`yearDebit/yearCredit`（`to` 所在年度的 1-1 ~ to）、`closingBalance`（末行余额）。**本年累计跨年时按 `to` 的年度算**，同时返回 `yearFrom/yearTo` 让前端标注「本年累计（2026-01-01 ~ 2026-12-25）」 | 三栏式明细账底部就是「本期合计 / 本年累计」两行，财务对账靠它。跨年时按 to 的年度算符合「本年」的字面意思；不返回 `yearFrom/yearTo` 时，跨年查询用户会以为累计算错了 |
| D8 | 总账**按月归整**：`from` 归整到月初；`to` 归整到月末，**若该月末晚于今天则 cap 到今天并置 `partial=true`**；每月一行，**区间内每个自然月都要出行**（无发生额则借/贷为 0、余额与上月相同），额外给 `voucherCount`；返回 `asOf` 让前端标注未结月份 | `2026-10` 零凭证（§1.3），不补空月会让总账出现「9 月直接跳 12 月」，用户会以为系统漏账。`voucherCount` 让「这个月为什么没数」一眼可查。`partial` 是必须的：12 月还没结束，月末余额其实是「截至今天」，不标注就是**字段名撒谎**（叫「月末余额」却只到 25 日）——坑 42 同族：展示口径与字段名必须一致 |
| D9 | 总账**只做单科目**，不做「全部科目 × 各月」矩阵 | 后者就是 `SubjectBalance.vue` 已经提供的科目余额表（期初/借/贷/期末），再做一个矩阵版会出现两个页面两个数字；矩阵版还要 36 列宽度，必被挤出可视区（坑 43/59）。**判据同坑 62：已有且够用，就不要并存** |
| D10 | 权限**复用 `fin:report`**；路由 `/finance/ledger`；侧栏菜单加一项「明细账/总账」 | 复用权限码就避开了「改路由 + 改侧栏菜单 + 补角色授权」三处中的第三处（坑 49 只解决前两处）。明细账与余额表同属「财务报表」语义，不该新开权限码让 ADMIN 之外的角色重新配权 |
| D11 | **期末结转 / 年度结转凭证必须计入明细账与总账**（`PERIOD_CLOSING` / `YEAR_CLOSING` 不排除） | 明细账是全口径台账，用户要看「结转把收入结到哪去了」就必须能看见结转分录。**只有利润表（期间发生额口径）才排除结转**（坑 67）——这条区别必须写进代码注释，否则后人会照利润表把明细账改坏 |
| D12 | `VOID` 凭证**不计入也不显示**（与 `subjectBalance` 一致） | 冲销后原凭证视为没发生过，是 `voidVoucher` 的语义（「POSTED -> VOID（不计入科目余额）」）。若明细账显示 VOID 行而余额不算它，逐笔累加就对不上末行余额，用户必然怀疑账错 |
| D13 | 摘要兜底链：分录 `summary` → 凭证 `bizNo` → `bizType` 中文名 → `docNo` | 分录摘要为空时表格出现空白行，财务看不出这笔是什么。用业务单号兜底比留空可用得多 |
| D14 | **新增 `VoucherBizType` 枚举（code + 中文名）作为后端唯一来源**，暴露 `GET /api/v1/finance/voucher-biz-types`；前端抽 `src/utils/voucher.ts` 做模块级缓存，`VoucherList.vue` 与明细账页共用。顺带补齐 7 个缺失类型 | 坑 61 的根治：这份字典已经在前端独存一份、还漏了 5 个真机在用 + 2 个已能产生的类型。明细账每行都要显示业务类型，再抄一份就是第三份副本。字典放后端是因为**bizType 是后端产生的**，新增类型时只改一处。未知 code 回退原始码，永不 500 |
| D15 | 科目不存在时的判定顺序：先查 `fin_account`；查不到再查「该 code 是否存在分录」；都不存在 → `10004 科目不存在` | 科目被逻辑删除后历史分录仍要能查（财务查旧账是刚需），但完全不存在、也没有任何分录的 code 必须报错，否则会返回一张全空账页让用户以为「这个科目没业务」 |
| D16 | 金额一律 `BigDecimal`，`scale=4` 参与运算，前端 `money()` 显示 2 位 | 与全项目一致（AGENTS.md 核心原则 3）。余额在 4 位精度上累加，显示层才四舍五入——先舍后加会让末行余额与余额表差几分（坑 42 同族） |
| D17 | 明细账/总账在 `to` 之后还有该科目分录时，返回 `futureCount / futureDebit / futureCredit`，前端在合计条下方给一条**黄色提示**：「该科目在 2026-12-25 之后还有 1 张凭证（借 2,060.00），未包含在本页」；不做自动把 `to` 拉到未来 | 真机就有 1 张 12-31 的结转凭证（§1.6），它把 `6001` 借记 2,060——静默漏掉时，损益类科目的明细账会显示一个「收入科目却是借方余额」的怪现象，用户只会认为账做错了。**这种差额必须由系统主动解释，不能让用户去猜**（同坑 73：差异要暴露，不要抹平）。也不自动延伸——延伸会让「我选的截止日」失效，反而更难理解 |
| D18 | **新增 `GET /api/v1/finance/subjects`** 返回全部会计科目（code / name / category / status），供下拉选择；不复用 `opening/subjects` | `opening/subjects` 只返回资产/负债/所有者权益（期初只录这三类），明细账必须能选 5xxx/6xxx；硬要复用它会出现「损益科目查不到明细账」的荒诞现象。新接口是纯 `fin_account` 全表读，无逻辑 |

## 4. 算法与接口

### 4.1 明细账 `GET /api/v1/finance/reports/ledger`

| 参数 | 必填 | 说明 |
|------|------|------|
| `subjectCode` | 是 | 科目编码（4 位，或将来 6 位明细码） |
| `from` | 否 | 起始日（含）。为空 = 期初一律 0，与 `subjectBalance` 同语义 |
| `to` | 否 | 截止日（含）。为空 = 不限（会包含未来日期凭证，与 `subjectBalance(null,null)` 同语义）；前端默认今天 |
| `includeChildren` | 否 | 默认 `false`；`true` 时按 D5 前缀汇总 |

返回 `LedgerView`：

```
subjectCode / subjectName / category
includeChildren / childCodes[]            // 实际纳入的下级科目编码（供前端提示"已含 3 个下级"）
openingBalance / openingDirection          // 期初（带符号 + 方向）
rows[]: {
  voucherDate, docNo, bizType, bizTypeName, bizNo,
  summary, subjectCode, subjectName,
  debitAmount, creditAmount, direction, balance
}
periodDebit / periodCredit                 // 区间内含下级合计
yearDebit / yearCredit / yearFrom / yearTo
closingBalance / closingDirection
futureCount / futureDebit / futureCredit     // to 之后该科目还有多少分录（D17）
totalRows                                    // = rows.size()
```

算法：
1. `count(*)` 探针（同 where 条件）→ 超 `MAX_ROWS` 抛 `10001`。
2. 期初：`voucher_date < from` 的 `Σ借 − Σ贷`（同一 where 前缀条件），`from=null` 时恒 0。
3. 逐笔：按 D2 排序取行，从期初开始滚动：`raw += debit - credit`（**滚动一律用「借−贷」原始符号**，避免中途方向翻转时丢失语义）；**输出前换算一次** `signed = debitSide ? raw : −raw`（`debitSide = ASSET/EXPENSE`），`openingBalance` / 每行 `balance` / `closingBalance` 给的都是这个 `signed`。
4. 合计：`periodDebit/periodCredit` 对 rows 求和；`yearDebit/yearCredit` 用 `to` 年度区间再查一次（同一条 SQL 加日期条件，只取聚合值）。
5. 未来凭证：`voucher_date > to` 的同科目分录 `count / Σ借 / Σ贷`（D17），只做提示、不进 rows。
6. `direction` 由 `signed` 的符号映射（D3）。

> **方向规则（唯一实现处，`LedgerService.direction`）**：`signed > 0` → 科目默认方向（借方科目 `借`、贷方科目 `贷`）；`signed < 0` → 反方向；`= 0` → `平`。`debitSide = "ASSET".equals(category) || "EXPENSE".equals(category)`，`category == null`（未映射科目）按借方处理。
>
> **为什么余额列必须是「按方向的正数」而不是「借−贷 原始值」**：贷方科目的正常余额在「借−贷」下恒为负，方向标签会终身显示 `借`——真机第一次跑 `6001 主营业务收入` 就返回 `-3848 借`（收入科目却说借方余额），一眼错。改成按方向后：`6001` 贷方余额 3,848 显示 `贷 3,848`、`2202` 出现借方余额时 `signed=-60` 显示 `借 60`，且与 `subjectBalance.balance` 完全同构，勾稽可以**直接相等断言**（T3）。

### 4.2 总账 `GET /api/v1/finance/reports/general-ledger`

参数同 4.1（`from`/`to` 按 D8 归整为月初/月末）。

返回 `GeneralLedgerView`：`subjectCode / subjectName / category / includeChildren / childCodes[] / asOf` + `months[]`：

```
month (YYYY-MM) / openingBalance / debit / credit / closingBalance / closingDirection / voucherCount / partial
```

算法：一条 `group by to_char(voucher_date,'YYYY-MM')` 的聚合 SQL 取各月借/贷/张数；Java 侧按「起始月 → 结束月」生成完整月份序列（`YearMonth` 迭代），逐月滚动余额（首月 `openingBalance` = `voucher_date < 起始月1日` 累计），空月借/贷填 0、张数 0。

### 4.3 业务类型字典 `GET /api/v1/finance/voucher-biz-types`

返回 `[{code, name}]`，按 `VoucherBizType` 枚举声明顺序。权限 `hasAnyAuthority('fin:voucher','fin:report')`（凭证页与报表页都要用）。

枚举初始内容（**29 项** = 真机 `select distinct biz_type` 的 24 项 ∪ 代码里已能产生但真机暂无凭证的 6 项 − 1 项非凭证类型，逐条核对自后端常量）：

`PURCHASE_RECEIVE 采购入库`、`PURCHASE_RETURN 采购退货`、`SALES_DELIVERY 销售出库`、`SALES_RETURN 销售退货`、`RECEIPT 收款核销`、`PAYMENT 付款核销`、`SETTLE_REVERSAL 核销冲销`、`PREPAYMENT 预付货款`、`PREPAYMENT_REVERSAL 预付作废`、`PURCHASE_SUBCONTRACT_ISSUE 委外发料`、`PURCHASE_SUBCONTRACT_RECEIPT 委外收货`、`PURCHASE_SUBCONTRACT_RETURN 委外退料`、`PERIOD_CLOSING 期末结转`、`YEAR_CLOSING 年度结转`、`OPENING 期初余额`、`ARAP_OPENING 期初往来`、`ASSET_ACQUISITION 资产购置`、`ASSET_DEPRECIATION 计提折旧`、`ASSET_DISPOSAL 资产处置`、`OVERHEAD_COLLECT 制造费用归集`、`OVERHEAD_ALLOC 制造费用分配`、`COST_ADJUST 成本重估`、`STOCK_OPENING 库存期初`、`INV_CHECK 盘点盈亏`、`MANUAL_ADJUST 库存修正`、`INV_SERIAL_DISPOSAL 序列号处置`、`INVENTORY_IMPAIRMENT 存货跌价`、`PROD_RECEIPT 生产完工`、`PROD_ISSUE 生产领料`。

> `MES_WORK_ORDER` **不在其中**——它是 `inv_transaction.biz_type`（`InvCostAdjustService:317`），不是凭证业务类型。
> 实现时仍要「`grep "BIZ_TYPE\|BIZ_[A-Z_]* = \""` 全仓扫一遍 + 真机 `select distinct biz_type` 两路合并核实」，**不照抄这段清单**（清单是设计时点的快照，M75 起还会有新类型）。

### 4.4 科目列表 `GET /api/v1/finance/subjects`

返回 `[{code, name, category, status}]`，按 `code` 升序，含停用科目（`status='DISABLED'` 也让选——历史账要能查）。权限同 `fin:report`。

### 4.5 涉及文件（后端）

- 新增 `finance/constant/VoucherBizType.java`（枚举 + `labelOf(code)` 未知回退原码）
- 新增 `finance/dto/LedgerRowView.java`、`LedgerView.java`、`GeneralLedgerMonthView.java`、`GeneralLedgerView.java`、`SubjectOptionView.java`
- 新增 `finance/mapper/LedgerMapper.java`（5 条 `@Select`：行数探针 count、期初累计、逐笔行、按月聚合、未来凭证 count）
- 新增 `finance/service/LedgerService.java`
- 新增 `finance/controller/LedgerController.java`（或并入 `FinanceController`，按模块现状放独立 controller）
- 改 `finance/controller/FinanceController.java`（若字典与账页都并进去）
- **不动** `fin_account` / `fin_voucher*` 表结构，**不需要 Flyway 迁移**

## 5. 前端

新增 `views/finance/Ledger.vue`：顶部一个科目选择（`el-select` 带 `filterable`，显示 `code 名称`）+ 区间选择 + 「含下级科目」开关 + 两个 tab（明细账 / 总账）。

- **明细账 tab**：表头下粘一条「期初余额」行（D4），列 = 日期(100) / 凭证号(150) / 业务类型(110) / 业务单号(150) / 摘要(min-width 220) / 科目(仅含下级时显示, 180) / 借方(120) / 贷方(120) / 方向(56) / 余额(130)。**定宽列合计 936（不含科目列）/ 1116（含科目列）**，再加摘要 220 = **1156 / 1336**——按坑 59 先算总和再定宽，日期与凭证号必须给足（`PZ20261224-107` 15 字符、`PZ20261221-151` 同宽）。见 Q15。
- **总账 tab**：月份(110) / 月初余额(150) / 本月借方(150) / 本月贷方(150) / 月末余额(150) / 凭证张数(100) / 标记(80)，合计 890；`partial` 行在标记列显示「未结」并整行浅黄，无发生额月份整行置灰。
- 底部合计条：本期合计（借/贷）、本年累计（借/贷，带 `yearFrom ~ yearTo` 标注）、期末余额 + 方向。
- **默认区间**：两个 tab **共享同一区间**，默认 `from` = 本年 1-1、`to` = 今天。
  - 为什么不给两个 tab 各自默认：工具栏只有一套日期控件，切 tab 时区间突然跳变会让人以为「查询条件丢了」；且总账的价值就在「全年每月一行（含空月）」，明细账看全年发生额也没有副作用（`.0000` 上限 20000 条，真机 1405 全年才 237 笔）。
  - 按坑 68，初值算出来后**显式传给 `load(from, to)`**，不在 `load()` 里读 `v-model`（`el-date-picker` 挂载时会回写一次，把代码刚设的初值清成 `null`）；`to` 用今天本身就 `cap` 住了右端点，不会晚于今天（坑 68 后半段）。
  - **连带影响**：默认区间从「本月」改成「本年」后，本期合计/期初这些数字全部变口径（真机 1405 借 79,300.05 → 79,800.05、期初 433.61 → 0），e2e 里凡是写死月份数字的断言都要跟着改——报表类回归断言必须按**页面默认区间**写，不能按开发者心里的区间写。
- 表格 `height="560"` 固定高度滚动（D6 全量返回 + 前端滚动，不分页）。
- **空态**：`rows` 为空但 `openingBalance ≠ 0` 时，表格显示一行「本期无发生额」，期初与期末余额照常显示；`rows` 空且期初为 0 时给「该科目在该期间没有任何凭证」。
- `api/finance.ts` 追加 `subjectLedger()` / `generalLedger()` / `listVoucherBizTypes()` / `listSubjects()` 四个函数 + 5 个 interface。
- `router/index.ts` 加 `finance/ledger`（`permission: 'fin:report'`）+ `views/layout/Index.vue` 菜单加「明细账/总账」（紧跟「科目余额表」之后，`keywords: 'mxz 明细账 总账 ledger 三栏'`）。
- 新增 `src/utils/voucher.ts`：`bizTypeLabel(code)` + 模块级缓存（首次调用拉接口，失败回退原码），`VoucherList.vue` 改为使用它（删除内联 `BIZ_LABELS`）。

## 6. 测试口径（`LedgerTest`，20 例）

| 例 | 断言 |
|----|------|
| T1 | 明细账期初 = `voucher_date < from` 累计，首行余额 = 期初 + 首笔 |
| T2 | 逐笔滚动余额正确（3 笔借/贷交替，逐行核对） |
| T3 | **勾稽**：明细账 `closingBalance` == 同区间 `subjectBalance(from,to)` 该科目 `balance`（**直接相等**，两侧都是按科目方向的正数；另补一条 `6001` 的贷方科目用例锁住「收入科目返回正数 + 方向 `贷`」） |
| T4 | 方向：资产科目贷方余额 → `balance<0`、`direction='贷'`；负债科目借方余额 → `balance<0`、`direction='借'` |
| T5 | 余额为 0 → `direction='平'` |
| T6 | `includeChildren=true` 时旧码 `1002` 收纳新造子码 `100201` 的金额；`false` 时不含 |
| T7 | `VOID` 凭证不计入行数、不影响余额（D12） |
| T8 | 结转凭证（`PERIOD_CLOSING`）**计入**（D11） |
| T9 | 未映射科目（造一条 `6998` 分录）：名称回退 `subject_name`、`category=null`、按借方方向 |
| T10 | 区间内只有期初、无发生额 → `rows` 空、`closingBalance == openingBalance` |
| T11 | 总账补空月：9 月有凭证、10 月无、11 月有 → `months` 含 10 月且借/贷 0、`voucherCount=0`、余额与 9 月相同 |
| T12 | 总账月末余额 == 次月月初余额（逐月闭合） |
| T13 | 总账 `closingBalance` == 明细账 `closingBalance`（同区间，D8 归整后） |
| T14 | `from=null` 时期初 0（与 `subjectBalance` 一致） |
| T15 | 排序稳定性：同一天 2 张凭证，按 `doc_no` 升序出现（不依赖 id） |
| T16 | 科目不存在且无任何分录 → `10004`；科目不存在但有分录 → 正常返回（D15） |
| T17 | 上限判定：`MAX_ROWS` 抽成 `assertWithinLimit(long count)` 独立单测（20000 通过 / 20001 抛 `10001`），**不造 2 万行数据** |
| T18 | 字典：`voucher-biz-types` 覆盖「测试库 `select distinct biz_type from fin_voucher` 的全部值」且每个 label 非空；`labelOf` 对未知 code 回退原码 |
| T19 | D17：`to` 之后还有分录时 `futureCount>0` 且 `futureDebit` 正确；余额不因未来的行而变化 |
| T20 | 总账 `partial`：`to` 落在本月 → 最后一行 `partial=true`、`asOf`=今天；历史月份 `partial=false` |

补充：`subjects` 接口返回全部 51 个科目（含 `DISABLED`），数量与 `fin_account` 未删行数一致。

补充（**设计期已用真机手工 SQL 预演过**，证明 D1 的 join 口径可落地）：
- `1405 库存商品` 12 月：期初（`< 12-01`）**433.6065** + 12 月净额 **73,707.9602**（借 79,300.0482 / 贷 5,592.0880）= 截至 12-25 **74,141.5667**，与逐笔滚动余额末行逐字相等。
- `1405` 只有 `2026-09`（4 行，净 433.6065）与 `2026-12`（233 行）有发生额，`2026-10` / `2026-11` 全空 → 总账必须补两行空月（T11 的真机版）。
- `6001 主营业务收入`：截至 12-25 贷方余额 3,848.00，`to` 之后还有 1 张 12-31 结转凭证（借 2,060.00）→ D17 提示条的现实用例。

补充：既有财务测试类必须全绿，证明 D1 的 join 口径与 D14 的字典改造没有改坏旧路径——`BalanceSheetTest` / `CashFlowTest` / `CashFlowIndirectTest` / `ChartOfAccountsTest` / `OpeningBalanceTest` / `ProfitStatementTest` / `ProfitTransferTest` / `InventoryImpairmentTest`。

## 7. 自审

- **Q1 为什么不用 `subjectBalance` 直接出明细账？** 它只出汇总；逐笔行要 join 且要排序键。但口径必须一致，靠 T3 锁死。
- **Q2 期初为什么用 `voucher_date < from` 而不是「上一期期末」？** 日粒度区间下没有「上一期」概念；`from` 是任意日，期初只能是「from 之前全部」。
- **Q3 若用户选 `from=2026-12-15`，12 月总账的月初余额算哪段？** 总账按 D8 归整到月初，月初余额 = `voucher_date < 2026-12-01`；明细账不变（`< 12-15`）。两者对同一「12 月末」closing 仍相等，T13 覆盖。
- **Q4 `includeChildren` 与「科目不存在」冲突？** 先按 D15 判定父码存在性，子码由前缀 SQL 得出，不需要单独判定。
- **Q5 含下级时 `category` 取谁的？** 取父码的（下级理论上与父同类；若不同类，余额方向会失控——真机无子科目，此风险记入 D5 的约束，代码在发现子码 category 与父不一致时按父码方向并记 warn 日志）。
- **Q6 为什么明细账要 `id` 兜底排序？** 同日同 `doc_no` 不可能（唯一索引），但 `line_no` 在同一凭证内唯一、跨凭证可能相同；`id` 兜底让顺序在任何数据状态下确定。
- **Q7 20000 上限会不会误伤？** 真机最大 237；即使用户查「1405 全部历史十年」，按当前量级（每年约 250 条）也远达不到。真要超了，提示缩区间是正确的引导。
- **Q8 明细账要不要显示「对方科目」？** 不做——一张凭证多行时「对方科目」不止一个，显示哪一行都是错的；用户需要看对方科目时看凭证详情。
- **Q9 总账要不要给「本年累计」？** 不给，月份行本身可加总，且底部合计条已给本年累计（明细账 tab 与总账 tab 共用）。
- **Q10 字典接口不缓存会打爆？** 前端模块级缓存 + 后端是纯枚举返回（无 DB），影响可忽略。
- **Q11 `VoucherList.vue` 改造会不会破坏既有回归？** 只把内联常量换成 `bizTypeLabel()`，取值集合只多不少（补了 7 个缺失项）；`m64`/`m73` 等回归脚本断言的是「状态/按钮」不是业务类型文字，风险低——但仍要跑一次凭证页相关回归。
- **Q12 明细账与「存货成本明细账」（M40）会混淆吗？** 页面标题与菜单文案用「科目明细账」，与「存货成本」区分；两者口径不同（一个按科目，一个按物料），都保留。
- **Q13 租户隔离？** 全部走 MyBatis-Plus 拦截器；`@Select` 手写 SQL 由拦截器自动拼 `tenant_id`（与 M73 `ImpairmentMapper` 同模式），不需要手写条件。
- **Q14 逻辑删除？** 两条 SQL 都要显式 `deleted = false`（`@Select` 手写 SQL 不会自动加 `deleted` 条件——这是 M40/M73 反复踩的点）。
- **Q15 列宽为什么这么算？** 坑 59：定宽列按「最长值 + padding」算，不按表头。`PZ20261221-151` 15 字符在 14 号字下约 118px，给 150 才不折行；业务单号有 `PR202612001` 这类 11 字符也给 150；摘要吃剩余宽度。含科目列时 1336 已超 1366 笔记本可视宽，所以科目列**只在 `includeChildren=true` 时渲染**（不含下级时该列全是同一个值，纯浪费宽度）。
- **Q16 明细账期末余额和科目余额表不一致怎么办？** 两者只在**同区间**下必须相等（T3 锁死）。不同区间时差多少都由 D17 的提示条解释（「之后还有 N 张」）。若提示条显示 `futureCount=0` 但仍不相等，说明是 bug，不是口径差——这一点写进回归脚本的断言，避免「差一点就当口径差放过」。

## 8. 影响面

- **新增**：`VoucherBizType`（枚举）、5 个 DTO（`LedgerRowView` / `LedgerView` / `GeneralLedgerMonthView` / `GeneralLedgerView` / `SubjectOptionView`）、`LedgerMapper`、`LedgerService`（含可单测的 `assertWithinLimit`）、`LedgerController`、`Ledger.vue`、`utils/voucher.ts`、`LedgerTest`。
- **修改**：`router/index.ts`（1 行）、`views/layout/Index.vue`（1 行菜单）、`api/finance.ts`（4 函数 + 5 interface）、`VoucherList.vue`（删内联字典、改用 `bizTypeLabel`）。
- **不动**：任何表结构、任何既有取数逻辑（`subjectBalance` / `BalanceSheetService` / `CashFlowIndirectService` / `ProfitStatementService` 全部不改）。
- **无迁移**：Flyway 停在 `v72`，M74 不产生 V73。
- **回归**：`BalanceSheetTest` / `CashFlowTest` / `CashFlowIndirectTest` / `ChartOfAccountsTest` / `OpeningBalanceTest` / `ProfitStatementTest` / `ProfitTransferTest` / `InventoryImpairmentTest` 必须全绿；浏览器回归新增 `e2e/m74-ledger.mjs`。

## 9. 交付记录

| 项 | 结果 |
|----|------|
| 迁移 | **无**（本里程碑不改表结构，Flyway 仍停 `v72`） |
| 后端文件 | `constant/VoucherBizType`、`dto/LedgerRowView` `LedgerView` `GeneralLedgerMonthView` `GeneralLedgerView` `SubjectOptionView`、`mapper/LedgerMapper`（3 条 `@Select`）、`service/LedgerService`、`controller/LedgerController`（4 个 GET） |
| 前端文件 | `views/finance/Ledger.vue`（双 tab）、`utils/voucher.ts`（字典缓存）、`api/finance.ts`（+4 函数 / +6 interface）、`router/index.ts`、`views/layout/Index.vue`、`views/finance/VoucherList.vue`（删内联 22 项字典改 `bizTypeLabel()`） |
| 测试 | `LedgerTest` **20 例全绿**（T1~T20 全覆盖） |
| 真机接口核对 | 1405 全年：期初 0 / 借 79,800.0482 / 贷 5,658.4815 / 期末 **74,141.5667**，与 `subjectBalance` 1405 **逐字相等**；6001：期末 **3,848.00 贷**（修正前是 `-3848 借`——收入科目显示借方余额，坑 132）、`futureCount=1 / futureDebit=2,060`；2202 90,077.8 贷、1122 11,598 借，均与余额表一致 |
| 总账核对 | 12 行全出：1~8 月 0/平/0 张；9 月 500.00/66.39 → 433.61 借（4 张）；10、11 月空月余额仍 433.61；12 月 79,300.05/5,592.09 → 74,141.57 借（233 张，`partial=true`、`asOf=2026-12-25`） |
| 浏览器回归 | `e2e/m74-ledger.mjs` **32 项全绿**（截图 `m74-01`~`m74-05`） |
| 字典收口 | `GET /finance/voucher-biz-types` 返回 29 项；真机 24 种 `biz_type` 全部命中中文名（原来 5 类以原始码显示） |
| 设计变更（开发期发现并纠正） | ① **D3 余额口径**：由「借−贷原始值 + 符号×category 判方向」改为「按科目方向的正数 + 符号定方向」（坑 132） ② **默认区间**：由「明细账本月 / 总账本年」改为两 tab 共享「本年 1-1 ~ 今天」（一套日期控件，切 tab 区间跳变会被当成条件丢失） |
| 新坑 | AGENTS.md 坑 132（余额列口径）、133（折叠侧栏 e2e）、134（`el-tabs` 重复提示条 + 默认区间连带断言） |
