<template>
  <el-container class="layout">
    <el-aside width="220px" class="aside">
      <div class="logo">易宸 ERP</div>
      <el-menu :default-active="$route.path" router background-color="#001529" text-color="#bfcbd9" active-text-color="#409eff">
        <template v-for="item in visibleMenus" :key="item.path">
          <el-sub-menu v-if="item.children" :index="item.path">
            <template #title>
              <el-icon><component :is="item.icon" /></el-icon>
              <span>{{ item.title }}</span>
            </template>
            <el-menu-item v-for="child in item.children" :key="child.path" :index="child.path">
              {{ child.title }}
            </el-menu-item>
          </el-sub-menu>
          <el-menu-item v-else :index="item.path">
            <el-icon><component :is="item.icon" /></el-icon>
            <span>{{ item.title }}</span>
          </el-menu-item>
        </template>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header class="header">
        <span class="breadcrumb">易宸 ERP / {{ $route.meta.title }}</span>
        <div class="user-info">
          <span>{{ userStore.realName || '管理员' }}</span>
          <el-button link type="primary" @click="handleLogout">退出</el-button>
        </div>
      </el-header>
      <el-main class="main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import {
  DataBoard, Setting, Goods, ShoppingCart, Box, Sell, Wallet, Connection, TrendCharts
} from '@element-plus/icons-vue'

const router = useRouter()
const userStore = useUserStore()

/** 菜单配置：permission 为权限码，与后端 sys_permission 对应 */
interface MenuNode {
  path: string
  title: string
  icon?: any
  permission?: string
  children?: MenuNode[]
}

const menus: MenuNode[] = [
  { path: '/dashboard', title: '工作台', icon: DataBoard },
  { path: '/system/open-apps', title: '开放平台', icon: Connection, permission: 'openapi:app' },
  { path: '/report/analysis', title: '经营分析', icon: TrendCharts, permission: 'report:analysis' },
  {
    path: '/system', title: '系统管理', icon: Setting, permission: 'sys:manage',
    children: [
      { path: '/system/roles', title: '角色管理', permission: 'sys:role' }
    ]
  },
  {
    path: '/base', title: '基础资料', icon: Goods, permission: 'biz:base',
    children: [
      { path: '/base/materials', title: '物料管理' },
      { path: '/base/customers', title: '客户管理' },
      { path: '/base/suppliers', title: '供应商管理' }
    ]
  },
  {
    path: '/purchase', title: '采购管理', icon: ShoppingCart, permission: 'biz:purchase',
    children: [
      { path: '/purchase/orders', title: '采购订单', permission: 'purchase:order' },
      { path: '/purchase/receives', title: '采购入库单', permission: 'purchase:receive' }
    ]
  },
  {
    path: '/inventory', title: '库存管理', icon: Box, permission: 'inv:manage',
    children: [
      { path: '/inventory/stocks', title: '库存台账', permission: 'inv:stock' },
      { path: '/inventory/warehouses', title: '仓库管理', permission: 'inv:warehouse' },
      { path: '/inventory/checks', title: '库存盘点', permission: 'inv:check' },
      { path: '/inventory/transfers', title: '库存调拨', permission: 'inv:transfer' }
    ]
  },
  {
    path: '/sales', title: '销售管理', icon: Sell, permission: 'biz:sales',
    children: [
      { path: '/sales/orders', title: '销售订单', permission: 'sales:order' },
      { path: '/sales/deliveries', title: '销售出库单', permission: 'sales:delivery' }
    ]
  },
  {
    path: '/finance', title: '财务管理', icon: Wallet, permission: 'fin:voucher',
    children: [
      { path: '/finance/vouchers', title: '财务凭证', permission: 'fin:voucher' },
      { path: '/finance/receivables', title: '应收账款', permission: 'fin:receivable' },
      { path: '/finance/payables', title: '应付账款', permission: 'fin:payable' },
      { path: '/finance/balance', title: '科目余额表', permission: 'fin:report' },
      { path: '/finance/profit', title: '经营利润表', permission: 'fin:report' },
      { path: '/finance/invoices', title: '发票管理', permission: 'fin:invoice' }
    ]
  }
]

/** 按权限码过滤：无权限的菜单不可见 */
const visibleMenus = computed(() =>
  menus
    .filter(m => userStore.hasPermission(m.permission))
    .map(m => ({ ...m, children: m.children?.filter(c => userStore.hasPermission(c.permission)) }))
    .map(m => m.children && m.children.length === 0 ? null : m)
    .filter(Boolean) as MenuNode[]
)

function handleLogout() {
  userStore.logout()
  router.push('/login')
}

onMounted(() => {
  // 刷新页面时重新拉取权限（token 有效期内）
  if (userStore.token) {
    userStore.fetchMe()
  }
})
</script>

<style scoped>
.layout { height: 100vh; }
.aside { background: #001529; }
.logo { height: 60px; line-height: 60px; text-align: center; color: #fff; font-size: 18px; font-weight: 600; letter-spacing: 2px; }
.header { display: flex; align-items: center; justify-content: space-between; background: #fff; border-bottom: 1px solid #e8e8e8; }
.breadcrumb { color: #606266; }
.user-info { display: flex; align-items: center; gap: 12px; }
.main { background: #f0f2f5; padding: 20px; }
</style>
