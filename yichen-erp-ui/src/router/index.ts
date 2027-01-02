import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import Layout from '@/views/layout/Index.vue'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    component: () => import('@/views/Login.vue'),
    meta: { title: '登录' }
  },
  {
    path: '/',
    component: Layout,
    redirect: '/dashboard',
    children: [
      { path: 'dashboard', component: () => import('@/views/Dashboard.vue'), meta: { title: '工作台', hideHeader: true } },
      { path: 'workflow/todos', component: () => import('@/views/workflow/Todo.vue'), meta: { title: '待办审批', desc: '轮到我的审批：通过即进入下一步，驳回回到提交人' } },
      { path: 'system/approval-rules', component: () => import('@/views/system/ApprovalRule.vue'), meta: { title: '审批规则', permission: 'sys:approval', desc: '按单据类型 + 来源 + 金额区间配置审批步骤链' } },
      { path: 'system/users', component: () => import('@/views/system/UserList.vue'), meta: { title: '用户管理', permission: 'sys:user', desc: '管理系统账号、角色分配与密码重置' } },
      { path: 'system/roles', component: () => import('@/views/system/RoleList.vue'), meta: { title: '角色管理', permission: 'sys:role', desc: '管理系统角色与权限分配' } },
      { path: 'system/orgs', component: () => import('@/views/system/OrgList.vue'), meta: { title: '组织架构', permission: 'sys:org', desc: '维护公司/部门树，供用户归属使用' } },
      { path: 'system/oper-logs', component: () => import('@/views/system/OperLog.vue'), meta: { title: '操作日志', permission: 'sys:operlog', desc: '写操作审计：谁在什么时候做了什么、成功与否' } },
      { path: 'system/open-apps', component: () => import('@/views/system/OpenApp.vue'), meta: { title: '开放平台', permission: 'openapi:app', desc: '配置开放平台应用与 API 密钥' } },
      { path: 'base/materials', component: () => import('@/views/base/Material.vue'), meta: { title: '物料管理', permission: 'biz:base', desc: '维护物料编码、规格与价格体系' } },
      { path: 'base/customers', component: () => import('@/views/base/Customer.vue'), meta: { title: '客户管理', permission: 'biz:base', desc: '管理客户档案与联系方式' } },
      { path: 'base/suppliers', component: () => import('@/views/base/Supplier.vue'), meta: { title: '供应商管理', permission: 'biz:base', desc: '管理供应商档案与采购资质' } },
      { path: 'base/batches', component: () => import('@/views/base/Batch.vue'), meta: { title: '批次档案', permission: 'base:batch', desc: '批次主数据：生产/失效日期、供应商批号与效期追溯' } },
      { path: 'base/serials', component: () => import('@/views/base/Serial.vue'), meta: { title: '序列号档案', permission: 'base:serial', desc: '一件一码：在库位置、卖给了谁、同工单用料' } },
      { path: 'purchase/orders', component: () => import('@/views/purchase/PurchaseOrder.vue'), meta: { title: '采购订单', permission: 'purchase:order', desc: '采购订单的创建、审批与全程追踪' } },
      { path: 'purchase/price-agreements', component: () => import('@/views/purchase/PriceAgreement.vue'), meta: { title: '供应商价格协议', permission: 'purchase:price', desc: '供应商协议价与生效区间：采购下单取价的第一顺位' } },
      { path: 'purchase/quotations', component: () => import('@/views/purchase/Quotation.vue'), meta: { title: '采购报价单', permission: 'purchase:quotation', desc: '供应商报价的有效期管理、审批、比价与转采购订单' } },
      { path: 'purchase/requisitions', component: () => import('@/views/purchase/Requisition.vue'), meta: { title: '采购申请', permission: 'purchase:requisition', desc: '采购申请的提出、审批与转采购订单' } },
      { path: 'purchase/receives', component: () => import('@/views/purchase/Receive.vue'), meta: { title: '采购入库单', permission: 'purchase:receive', desc: '采购入库单与库存接收入账' } },
      { path: 'purchase/returns', component: () => import('@/views/purchase/Return.vue'), meta: { title: '采购退货单', permission: 'purchase:return', desc: '按原入库行退货、冲减库存与应付' } },
      { path: 'purchase/subcontracts', component: () => import('@/views/purchase/Subcontract.vue'), meta: { title: '委外加工单', permission: 'purchase:subcontract', desc: '我方供料、供应商加工：发料/收货/退料与加工费应付' } },
      { path: 'inventory/stocks', component: () => import('@/views/inventory/Stock.vue'), meta: { title: '库存台账', permission: 'inv:stock', desc: '实时库存台账与安全库存预警' } },
      { path: 'inventory/warehouses', component: () => import('@/views/inventory/Warehouse.vue'), meta: { title: '仓库管理', permission: 'inv:warehouse', desc: '维护仓库档案与库位信息' } },
      { path: 'inventory/checks', component: () => import('@/views/inventory/Check.vue'), meta: { title: '库存盘点', permission: 'inv:check', desc: '定期盘点与账实差异处理' } },
      { path: 'inventory/transfers', component: () => import('@/views/inventory/Transfer.vue'), meta: { title: '库存调拨', permission: 'inv:transfer', desc: '仓库间库存调拨记录' } },
      { path: 'inventory/status-transfers', component: () => import('@/views/inventory/StatusTransfer.vue'), meta: { title: '库存状态转移', permission: 'inv:status', desc: '非限制 / 质检 / 冻结库存之间的数量转移' } },
      { path: 'inventory/cost-adjusts', component: () => import('@/views/inventory/CostAdjust.vue'), meta: { title: '成本重估单', permission: 'inv:stock', desc: '产成品入库成本事后重估（MES 成本补齐后自动生成）' } },
      { path: 'inventory/disposals', component: () => import('@/views/inventory/Disposal.vue'), meta: { title: '序列号处置', permission: 'inv:disposal', desc: '不合格件的两条终局：报废出库（借6602/贷1405）与让步接收（放行但结论不变）' } },
      { path: 'inventory/opening', component: () => import('@/views/inventory/Opening.vue'), meta: { title: '库存期初', permission: 'inv:opening', desc: '启用期间开始前的库存数量与成本（不出凭证）' } },
      { path: 'sales/quotations', component: () => import('@/views/sales/Quotation.vue'), meta: { title: '销售报价单', permission: 'sales:quotation', desc: '报价的有效期管理、审批与转销售订单' } },
      { path: 'sales/orders', component: () => import('@/views/sales/SalesOrder.vue'), meta: { title: '销售订单', permission: 'sales:order', desc: '销售订单的创建、审批与履约' } },
      { path: 'sales/price-agreements', component: () => import('@/views/sales/PriceAgreement.vue'), meta: { title: '客户价格协议', permission: 'sales:price', desc: '客户-物料的协议价（数量阶梯 + 生效区间），开单自动带价并记录价格来源' } },
      { path: 'sales/promises', component: () => import('@/views/sales/PromiseBoard.vue'), meta: { title: '承诺履约', permission: 'sales:order', desc: '销售承诺达成率与承诺日逾期/临期预警' } },
      { path: 'sales/credit', component: () => import('@/views/sales/CreditLimit.vue'), meta: { title: '客户信用', permission: 'sales:credit', desc: '按客户看额度占用、敞口与逾期，超限自动拦截下单与出库' } },
      { path: 'sales/credit-release', component: () => import('@/views/sales/CreditRelease.vue'), meta: { title: '信用放行', permission: 'sales:credit-release', desc: '超额订单的单张放行单：审批通过且未过期时豁免额度，逾期照拦' } },
      { path: 'sales/deliveries', component: () => import('@/views/sales/Delivery.vue'), meta: { title: '销售出库单', permission: 'sales:delivery', desc: '销售出库单与成本结转' } },
      { path: 'sales/returns', component: () => import('@/views/sales/Return.vue'), meta: { title: '销售退货单', permission: 'sales:return', desc: '销售退货单：原价冲应收、原成本回冲' } },
      { path: 'finance/vouchers', component: () => import('@/views/finance/VoucherList.vue'), meta: { title: '财务凭证', permission: 'fin:voucher', desc: '自动记账凭证与冲销记录' } },
      { path: 'finance/balance', component: () => import('@/views/finance/SubjectBalance.vue'), meta: { title: '科目余额表', permission: 'fin:report', desc: '按科目汇总期初余额、本期发生额与期末余额' } },
      { path: 'finance/ledger', component: () => import('@/views/finance/Ledger.vue'), meta: { title: '明细账与总账', permission: 'fin:report', desc: '单科目逐笔明细账（期初 + 滚动余额 + 本年累计）与按月汇总总账，只读' } },
      { path: 'finance/receivables', component: () => import('@/views/finance/Receivable.vue'), meta: { title: '应收账款', permission: 'fin:receivable', desc: '客户应收账务与核销管理' } },
      { path: 'finance/payables', component: () => import('@/views/finance/Payable.vue'), meta: { title: '应付账款', permission: 'fin:payable', desc: '供应商应付账务与核销管理' } },
      { path: 'finance/balance-sheet', component: () => import('@/views/finance/BalanceSheet.vue'), meta: { title: '资产负债表', permission: 'fin:report', desc: '期末与年初两列，资产 = 负债 + 所有者权益' } },
      { path: 'finance/cash-flow', component: () => import('@/views/finance/CashFlow.vue'), meta: { title: '现金流量表', permission: 'fin:report', desc: '直接法：经营 / 投资 / 筹资三节；间接法：从净利润调节到经营净额，两法互为校验' } },
      { path: 'finance/profit', component: () => import('@/views/finance/ProfitReport.vue'), meta: { title: '经营利润表', permission: 'fin:report', desc: '营业收入、成本与毛利分析' } },
      { path: 'finance/invoices', component: () => import('@/views/finance/Invoice.vue'), meta: { title: '发票管理', permission: 'fin:invoice', desc: '发票开具、作废与存档记录' } },
      { path: 'finance/periods', component: () => import('@/views/finance/Period.vue'), meta: { title: '会计期间', permission: 'fin:period', desc: '期间关账与反关账，关账后禁止往该月记账冲销' } },
      { path: 'finance/assets', component: () => import('@/views/finance/FixedAsset.vue'), meta: { title: '固定资产', permission: 'fin:asset', desc: '资产卡片、月度折旧与报废处置' } },
      { path: 'finance/opening', component: () => import('@/views/finance/Opening.vue'), meta: { title: '期初余额', permission: 'fin:opening', desc: '账套启用前的科目余额，落成一张期初凭证作为余额起点' } },
      { path: 'finance/overhead', component: () => import('@/views/finance/Overhead.vue'), meta: { title: '制造费用', permission: 'fin:period', desc: '月末归集车间费用并分配到完工入库批次：借 5101 / 贷 明细科目，分配借 5002 / 贷 5101' } },
      { path: 'finance/prepayments', component: () => import('@/views/finance/Prepayment.vue'), meta: { title: '预付款', permission: 'fin:prepayment:view', desc: '付给供应商但还没有应付可挂的钱：登记借 1123 / 贷现金银行，冲抵应付时借 2202 / 贷 1123' } },
      { path: 'finance/bad-debts', component: () => import('@/views/finance/BadDebt.vue'), meta: { title: '坏账准备', permission: 'fin:baddebts', desc: '账龄法按四档比例算目标准备，与 1231 现有余额的差额补提或冲回' } },
      { path: 'finance/impairment', component: () => import('@/views/finance/Impairment.vue'), meta: { title: '存货跌价', permission: 'fin:impairment', desc: '期末按成本与可变现净值孰低逐物料计提：差额正数补提借 6702 / 贷 1471，负数转回反向' } },
      { path: 'finance/cash-forecast', component: () => import('@/views/finance/CashForecast.vue'), meta: { title: '资金计划', permission: 'fin:cashforecast', desc: '未来现金头寸预测：现金科目余额 + 未结应收应付按到期日分桶排队，累计为负即资金缺口' } },
      { path: 'finance/expense', component: () => import('@/views/finance/Expense.vue'), meta: { title: '费用报销', permission: 'fin:expense', desc: '期间费用报销单：提交审批 → 审核通过记账（挂 2241 或直接付现）→ 付款' } },
      { path: 'finance/bill-receivables', component: () => import('@/views/finance/BillReceivable.vue'), meta: { title: '应收票据', permission: 'fin:bill', desc: '收票即记账并核销应收（借 1121 / 贷 1122），之后托收、贴现、背书、拒付四种终态动作' } },
      { path: 'finance/bill-payables', component: () => import('@/views/finance/BillPayable.vue'), meta: { title: '应付票据', permission: 'fin:bill-payable', desc: '我方开票即记账并核销应付（借 2202 / 贷 2201），到期付款或退票两种终态动作' } },
      { path: 'finance/bank-recon', component: () => import('@/views/finance/BankRecon.vue'), meta: { title: '银行对账', permission: 'fin:bank-recon', desc: '一个账户一个月一张对账单，流水与凭证 1002 分录一对一勾对，确认后出四类未达的余额调节表' } },
      { path: 'finance/arap-statement', component: () => import('@/views/finance/ArapStatement.vue'), meta: { title: '往来对账单', permission: 'fin:arap-statement', desc: '一个往来单位一段期间的三段式账单：期初 → 本期发生/冲减/核销/作废 → 期末，附未结清单，可打印' } },
      { path: 'finance/bank-recon-board', component: () => import('@/views/finance/BankReconBoard.vue'), meta: { title: '银行对账看板', permission: 'fin:bank-recon:report', desc: '月结对账矩阵 + 未达账项账龄与归因 + 挂账期追踪，只读' } },
      { path: 'finance/payment-run', component: () => import('@/views/finance/PaymentRun.vue'), meta: { title: '付款排程与批量付款', permission: 'fin:payment-run:view', desc: '到期应付按供应商排程，一个供应商一张付款批：整批 1 张凭证，核销逐张留痕' } },
      { path: 'finance/receipt-run', component: () => import('@/views/finance/ReceiptRun.vue'), meta: { title: '收款排程与批量收款', permission: 'fin:receipt-run:view', desc: '到期应收按客户排程，一个客户一张收款批：整批 1 张凭证，核销逐张留痕' } },
      { path: 'finance/vat-filing', component: () => import('@/views/finance/VatFiling.vue'), meta: { title: '增值税申报底稿', permission: 'fin:report', desc: '主表读账载（2221-01/02 已过账凭证行）、附表读四类单据行，销项净额 − 进项净额 − 上期留抵 = 本期应纳，负数转期末留抵' } },
      { path: 'finance/surcharge-provision', component: () => import('@/views/finance/SurchargeProvision.vue'), meta: { title: '附加税费计提', permission: 'fin:surcharge', desc: '按增值税应纳额计提城建税（7%/5%/1%）与教育费附加 3% / 地方教育附加 2%，借 6403 贷 2221-03/04/05' } },
      { path: 'finance/tax-payment', component: () => import('@/views/finance/TaxPayment.vue'), meta: { title: '税款缴纳', permission: 'fin:tax-payment', desc: '增值税月末结转（2221-01/02 → 2221-06）+ 增值税、附加税与所得税五项缴纳（借 2221-06/03/04/05/07 贷 1001|1002）+ 附加税费率配置' } },
      { path: 'finance/income-tax', component: () => import('@/views/finance/IncomeTax.vue'), meta: { title: '企业所得税', permission: 'fin:income-tax', desc: '按本年累计利润总额 × 税率算年累计应纳，减本年已预缴得本次应预缴，借 6801 / 贷 2221-07；缴纳在税款缴纳页第五项' } },
      { path: 'report/analysis', component: () => import('@/views/report/Analysis.vue'), meta: { title: '经营分析', permission: 'report:analysis', desc: '账龄、价格趋势与库存周转分析' } },
      { path: 'report/inventory-cost', component: () => import('@/views/report/InventoryCost.vue'), meta: { title: '存货成本', permission: 'report:analysis', desc: '成本明细账与结存估值，含与存货科目 1405 的对账' } },
      { path: 'report/work-order-cost', component: () => import('@/views/report/WorkOrderCost.vue'), meta: { title: '工单成本', permission: 'report:analysis', desc: '工单级材料 / 人工 / 制造费用分项与实际成本，含成本重估差额与分批明细' } },
      { path: 'report/subcontract', component: () => import('@/views/report/SubcontractLedger.vue'), meta: { title: '委外台账', permission: 'report:analysis', desc: '委外单台账与在外物资余额，按供应商汇总在外料并与 1408 委托加工物资对账' } },
      { path: 'report/serial-trace', component: () => import('@/views/report/SerialTrace.vue'), meta: { title: '序列号追溯', permission: 'report:analysis', desc: '按单据 / 物料 / 客户反查序列号全链履历，含在库位置与派生状态' } },
      { path: 'report/stock-aging', component: () => import('@/views/report/StockAging.vue'), meta: { title: '库龄分析', permission: 'report:analysis', desc: '按 FIFO 分层估算存货库龄与呆滞，含六档分布与台账对账差额' } },
      { path: 'report/stock-warehouse', component: () => import('@/views/report/StockWarehouse.vue'), meta: { title: '按仓库存趋势', permission: 'report:analysis', desc: '仓级日快照汇总：期末金额、区间平均库存、按仓销货成本与周转天数' } },
      { path: 'report/production-cost', component: () => import('@/views/report/ProductionCost.vue'), meta: { title: '生产成本月结', permission: 'report:analysis', desc: '生产成本流动与在制品对账：总账/流水两个口径 + 5001/5002/5101 三科目应记实记与归因' } },
      { path: 'report/sales-gross-margin', component: () => import('@/views/report/SalesGrossMargin.vue'), meta: { title: '销售毛利', permission: 'report:analysis', desc: '按客户 / 物料 / 业务员 / 价格来源看已实现毛利：收入取出库行、成本取行成本，缺成本单列' } },
      { path: 'report/supplier-performance', component: () => import('@/views/report/SupplierPerformance.vue'), meta: { title: '供应商绩效', permission: 'report:analysis', desc: '供应商绩效评分卡：交付准时率 + 价格偏差率 + 退货率，三个维度各自的「没数据」都单列出来，不假装成表现好' } },
    ]
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

router.beforeEach((to) => {
  const token = localStorage.getItem('token')
  if (to.path !== '/login' && !token) {
    return '/login'
  }
  if (to.path === '/login' && token) {
    return '/dashboard'
  }
  return true
})

export default router
