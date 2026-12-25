# e2e — ERP 前端浏览器回归

每个里程碑一个 `mXX-check.mjs`，用 Playwright-core 驱动本机 Microsoft Edge 逐页点真实页面，
断言接口 `code === 0`、页面上没有 `.el-message--error`、浏览器没有 `pageerror` / `console.error`。
`mXX-*.png` 是运行时的截图，被对应的设计文档（`docs/*-design.md`）引用，不要删。

## 先决条件

| 服务 | 端口 | 起法 |
|------|------|------|
| PostgreSQL 18 | 15432 | `docker compose up -d postgres redis` |
| 后端 | 18080 | `mvn spring-boot:run -pl yichen-erp-admin` |
| 前端 | 5173 | `cd yichen-erp-ui && npm run dev` |

浏览器固定用系统 Edge：`/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge`（headless + `--no-sandbox`）。

## 跑法

```bash
cd e2e && npm install     # 只需一次，装 playwright-core 1.66.0
cd ..                     # 必须回到仓库根再跑，脚本里截图路径是相对的 e2e/xxx.png
node e2e/m66-check.mjs
```

## 脚本清单

| 里程碑 | 脚本 | 覆盖 |
|--------|------|------|
| M32~M35 | `m32-check` ~ `m35b-check` | 会计期间、结转、期初余额、资产负债表、年度结转 |
| M36~M39 | `m36-check` ~ `m39-check` | 现金流量表、收付款记账、账期、固定资产 |
| M40~M43 | `m40-check` ~ `m43-check` | 存货估值、生产记账、盘点记账、采购退货 |
| M44~M47 | `m44-check` ~ `m47-check` | 销售退货、核销作废、红字发票、信用额度 |
| M48~M50 | `m48-check` ~ `m50-check` | 销售报价、采购报价、账龄表 |
| M51~M58 | `m51-check` ~ `m58-check` | 利润表、间接法现金流、科目体系、库存期初、期初往来、记账口径、凭证缺口、关账清单 |
| M59~M63 | `m59a-check` ~ `m63-check` | 工单成本、制造费用、委外、委外台账、其他 |
| M64~M66 | `m64-check` ~ `m66-check` | 序列号档案、出库填号、生产完工采号 |
| M67~M68 | `m68-serial-freeze.mjs` | 序列号冻结（必填原因、出库拦截、解冻放行）；M67 开放接口查询走 curl 无页面 |
| M69 | `m69-serial-inspection.mjs` | 序列号检验结论（判不合格自动冻结、判定弹窗、不合格件解冻必填放行原因、列合并后的表头） |
| M71 | `m71-serial-trace.mjs` | 序列号全链追溯（三 tab 入口、按单据查报废件、六张指标卡数字、"其他"不出现 `00` 拼接、履历抽屉、按物料 13 件状态分布、状态筛选、按客户不含批次物料噪音） |
| M72 | `m72-stock-aging.mjs` | 存货库龄与呆滞（侧栏入口、六档卡片金额、11 列列头、点卡片＝筛该档且台账合计不变、再点取消、呆滞筛选、库龄悬浮出分层明细、中文空态）。**页面主表带 `class="aging-table"`，脚本必须按它取行**，否则会数到每行悬浮层里的隐藏子表（坑 125） |
| M73 | `m73-impairment.mjs` | 存货跌价准备（侧栏入口、四张指标卡口径、取不到价物料被点名、10 列列头、改价弹窗实时预览 NRV、保存后来源变手工且汇总同步、重新计算覆盖手工值、记账后四个动作全禁用、凭证号、历史单据抽屉）。**主卡片区读 `.el-card` 第一个**，抽屉里也有 `metric-card`，全局取会读混 |
| M74 | `m74-ledger.mjs` | 科目明细账 + 总账（侧栏入口、10 列列头、全年 237 笔滚动余额末行＝期末 74,141.57、与科目余额表勾稽、总账 12 行补空月 10/11 月、12 月标「当月未结」、贷方科目 6001 方向「贷」、未来凭证黄色提示条、含下级开关、凭证列表 5 类原始码不再泄漏）。**报表断言按页面默认区间（本年 1-1 ~ 今天）写**，改默认区间等于改契约 |
| M70 | `m70-serial-disposal.mjs` | 序列号处置单（侧栏入口、列表/详情、不合格件候选抽屉只列可处置件、空原因被拦、建草稿后删除、报废件终态按钮消失） |

新增里程碑脚本：命名 `m<N>-check.mjs`，断言里带 `check('...')`，跑通后在这里登记一行。
