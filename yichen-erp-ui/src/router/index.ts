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
      { path: 'dashboard', component: () => import('@/views/Dashboard.vue'), meta: { title: '工作台' } },
      { path: 'system/roles', component: () => import('@/views/system/RoleList.vue'), meta: { title: '角色管理', permission: 'sys:role' } },
      { path: 'system/open-apps', component: () => import('@/views/system/OpenApp.vue'), meta: { title: '开放平台', permission: 'openapi:app' } },
      { path: 'base/materials', component: () => import('@/views/base/Material.vue'), meta: { title: '物料管理', permission: 'biz:base' } },
      { path: 'base/customers', component: () => import('@/views/base/Customer.vue'), meta: { title: '客户管理', permission: 'biz:base' } },
      { path: 'base/suppliers', component: () => import('@/views/base/Supplier.vue'), meta: { title: '供应商管理', permission: 'biz:base' } },
      { path: 'purchase/orders', component: () => import('@/views/purchase/PurchaseOrder.vue'), meta: { title: '采购订单', permission: 'purchase:order' } },
      { path: 'purchase/receives', component: () => import('@/views/purchase/Receive.vue'), meta: { title: '采购入库单', permission: 'purchase:receive' } },
      { path: 'inventory/stocks', component: () => import('@/views/inventory/Stock.vue'), meta: { title: '库存台账', permission: 'inv:stock' } },
      { path: 'inventory/warehouses', component: () => import('@/views/inventory/Warehouse.vue'), meta: { title: '仓库管理', permission: 'inv:warehouse' } },
      { path: 'inventory/checks', component: () => import('@/views/inventory/Check.vue'), meta: { title: '库存盘点', permission: 'inv:check' } },
      { path: 'inventory/transfers', component: () => import('@/views/inventory/Transfer.vue'), meta: { title: '库存调拨', permission: 'inv:transfer' } },
      { path: 'sales/orders', component: () => import('@/views/sales/SalesOrder.vue'), meta: { title: '销售订单', permission: 'sales:order' } },
      { path: 'sales/deliveries', component: () => import('@/views/sales/Delivery.vue'), meta: { title: '销售出库单', permission: 'sales:delivery' } },
      { path: 'finance/vouchers', component: () => import('@/views/finance/VoucherList.vue'), meta: { title: '财务凭证', permission: 'fin:voucher' } },
      { path: 'finance/balance', component: () => import('@/views/finance/SubjectBalance.vue'), meta: { title: '科目余额表', permission: 'fin:report' } },
      { path: 'finance/receivables', component: () => import('@/views/finance/Receivable.vue'), meta: { title: '应收账款', permission: 'fin:receivable' } },
      { path: 'finance/payables', component: () => import('@/views/finance/Payable.vue'), meta: { title: '应付账款', permission: 'fin:payable' } },
      { path: 'finance/profit', component: () => import('@/views/finance/ProfitReport.vue'), meta: { title: '经营利润表', permission: 'fin:report' } },
      { path: 'finance/invoices', component: () => import('@/views/finance/Invoice.vue'), meta: { title: '发票管理', permission: 'fin:invoice' } },
      { path: 'report/analysis', component: () => import('@/views/report/Analysis.vue'), meta: { title: '经营分析', permission: 'report:analysis' } }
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
