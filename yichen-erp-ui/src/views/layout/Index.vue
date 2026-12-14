<template>
  <el-container class="layout">
    <el-aside :width="collapsed ? '64px' : '232px'" class="aside">
      <div class="brand" :class="{ collapsed }">
        <div class="brand-mark"><el-icon :size="20"><Connection /></el-icon></div>
        <div v-if="!collapsed" class="brand-text">
          <div class="brand-name">易宸 ERP</div>
          <div class="brand-sub">ENTERPRISE SUITE</div>
        </div>
      </div>
      <el-menu
        :default-active="$route.path"
        :collapse="collapsed"
        :collapse-transition="false"
        router
        class="side-menu"
        background-color="transparent"
        text-color="var(--text-sidebar)"
        active-text-color="#ffffff"
      >
        <template v-for="group in groupedMenus" :key="group.key">
          <li v-if="!collapsed" class="menu-group">{{ group.title }}</li>
          <li v-else class="menu-group-line"></li>
          <template v-for="item in group.items" :key="item.path">
            <el-sub-menu v-if="item.children" :index="item.path">
              <template #title>
                <el-icon><component :is="item.icon" /></el-icon>
                <span>{{ item.title }}</span>
              </template>
              <el-menu-item v-for="child in item.children" :key="child.path" :index="child.path">
                {{ child.title }}
              </el-menu-item>
            </el-sub-menu>
            <el-tooltip
              v-else
              :content="item.title"
              placement="right"
              :disabled="!collapsed"
              :offset="10"
              :show-after="150"
            >
              <el-menu-item :index="item.path">
                <el-icon><component :is="item.icon" /></el-icon>
                <span>{{ item.title }}</span>
              </el-menu-item>
            </el-tooltip>
          </template>
        </template>
      </el-menu>
      <div v-if="!collapsed" class="aside-footer">
        <span class="dot"></span> 系统运行正常
      </div>
    </el-aside>

    <el-container class="content-wrap">
      <el-header class="header">
        <div class="header-left">
          <button class="collapse-btn" @click="collapsed = !collapsed" :title="collapsed ? '展开菜单' : '收起菜单'">
            <el-icon :size="18"><Expand v-if="collapsed" /><Fold v-else /></el-icon>
          </button>
          <div class="breadcrumb">
            <span class="crumb-root">易宸 ERP</span>
            <el-icon class="crumb-sep"><ArrowRight /></el-icon>
            <span class="crumb-current">{{ $route.meta.title }}</span>
          </div>
        </div>
        <div class="header-right">
          <el-popover placement="bottom-end" :width="268" trigger="click" popper-class="theme-popper">
            <template #reference>
              <button class="icon-btn" title="主题设置">
                <el-icon :size="18"><Brush /></el-icon>
              </button>
            </template>
            <div class="theme-panel">
              <div class="theme-panel-head">
                <span class="theme-panel-title">主题外观</span>
                <span class="theme-panel-sub">选择偏好的配色</span>
              </div>
              <div class="theme-grid">
                <button
                  v-for="t in themeStore.options"
                  :key="t.id"
                  class="theme-swatch"
                  :class="{ active: themeStore.current === t.id }"
                  @click="themeStore.apply(t.id)"
                >
                  <span class="swatch-color" :style="{ background: t.color }">
                    <el-icon v-if="themeStore.current === t.id" :size="14"><Check /></el-icon>
                  </span>
                  <span class="swatch-name">{{ t.name }}</span>
                </button>
              </div>
              <div class="theme-panel-foot">设置会自动保存到本地</div>
            </div>
          </el-popover>
          <div class="env-badge"><span class="env-dot"></span> 生产环境</div>
          <div class="divider-v"></div>
          <el-dropdown @command="onCommand" trigger="click">
            <div class="user-chip">
              <div class="avatar">{{ (userStore.realName || '管').charAt(0) }}</div>
              <span class="user-name">{{ userStore.realName || '管理员' }}</span>
              <el-icon class="user-caret"><ArrowDown /></el-icon>
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="profile">个人设置</el-dropdown-item>
                <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>
      <el-main class="main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { useThemeStore } from '@/store/theme'
import {
  DataBoard, Setting, Goods, ShoppingCart, Box, Sell, Wallet, Connection, TrendCharts,
  Fold, Expand, ArrowRight, ArrowDown, Brush, Check
} from '@element-plus/icons-vue'

const router = useRouter()
const userStore = useUserStore()
const themeStore = useThemeStore()
const collapsed = ref(false)

/** 菜单配置：permission 为权限码，与后端 sys_permission 对应 */
interface MenuNode {
  path: string
  title: string
  icon?: any
  permission?: string
  group?: MenuGroup
  children?: MenuNode[]
}

/** 侧栏语义分组：概览 / 业务 / 系统 */
type MenuGroup = 'overview' | 'biz' | 'sys'

const menus: MenuNode[] = [
  { path: '/dashboard', title: '工作台', icon: DataBoard, group: 'overview' },
  { path: '/report/analysis', title: '经营分析', icon: TrendCharts, permission: 'report:analysis', group: 'overview' },
  {
    path: '/base', title: '基础资料', icon: Goods, permission: 'biz:base', group: 'biz',
    children: [
      { path: '/base/materials', title: '物料管理' },
      { path: '/base/customers', title: '客户管理' },
      { path: '/base/suppliers', title: '供应商管理' }
    ]
  },
  {
    path: '/purchase', title: '采购管理', icon: ShoppingCart, permission: 'biz:purchase', group: 'biz',
    children: [
      { path: '/purchase/orders', title: '采购订单', permission: 'purchase:order' },
      { path: '/purchase/receives', title: '采购入库单', permission: 'purchase:receive' }
    ]
  },
  {
    path: '/inventory', title: '库存管理', icon: Box, permission: 'inv:manage', group: 'biz',
    children: [
      { path: '/inventory/stocks', title: '库存台账', permission: 'inv:stock' },
      { path: '/inventory/warehouses', title: '仓库管理', permission: 'inv:warehouse' },
      { path: '/inventory/checks', title: '库存盘点', permission: 'inv:check' },
      { path: '/inventory/transfers', title: '库存调拨', permission: 'inv:transfer' }
    ]
  },
  {
    path: '/sales', title: '销售管理', icon: Sell, permission: 'biz:sales', group: 'biz',
    children: [
      { path: '/sales/orders', title: '销售订单', permission: 'sales:order' },
      { path: '/sales/deliveries', title: '销售出库单', permission: 'sales:delivery' }
    ]
  },
  {
    path: '/finance', title: '财务管理', icon: Wallet, permission: 'fin:voucher', group: 'biz',
    children: [
      { path: '/finance/vouchers', title: '财务凭证', permission: 'fin:voucher' },
      { path: '/finance/receivables', title: '应收账款', permission: 'fin:receivable' },
      { path: '/finance/payables', title: '应付账款', permission: 'fin:payable' },
      { path: '/finance/balance', title: '科目余额表', permission: 'fin:report' },
      { path: '/finance/profit', title: '经营利润表', permission: 'fin:report' },
      { path: '/finance/invoices', title: '发票管理', permission: 'fin:invoice' }
    ]
  },
  { path: '/system/open-apps', title: '开放平台', icon: Connection, permission: 'openapi:app', group: 'sys' },
  {
    path: '/system', title: '系统管理', icon: Setting, permission: 'sys:manage', group: 'sys',
    children: [
      { path: '/system/roles', title: '角色管理', permission: 'sys:role' }
    ]
  }
]

/** 分组顺序与标题 */
const MENU_GROUPS: { key: MenuGroup; title: string }[] = [
  { key: 'overview', title: '概览' },
  { key: 'biz', title: '业务' },
  { key: 'sys', title: '系统' }
]

/** 按权限码过滤：无权限的菜单不可见 */
const visibleMenus = computed(() =>
  menus
    .filter(m => userStore.hasPermission(m.permission))
    .map(m => ({ ...m, children: m.children?.filter(c => userStore.hasPermission(c.permission)) }))
    .map(m => m.children && m.children.length === 0 ? null : m)
    .filter(Boolean) as MenuNode[]
)

/** 按语义分组，空组自动省略 */
const groupedMenus = computed(() =>
  MENU_GROUPS
    .map(g => ({ ...g, items: visibleMenus.value.filter(m => m.group === g.key) }))
    .filter(g => g.items.length > 0)
)

function onCommand(cmd: string) {
  if (cmd === 'logout') {
    userStore.logout()
    router.push('/login')
  }
}

onMounted(() => {
  if (userStore.token) {
    userStore.fetchMe()
  }
})
</script>

<style scoped>
.layout { height: 100vh; }

/* ---- 侧栏 ---- */
.aside {
  background: var(--bg-sidebar);
  display: flex;
  flex-direction: column;
  transition: width var(--dur) var(--ease);
  overflow: hidden;
}
.brand {
  height: 64px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 0 18px;
  border-bottom: 1px solid rgba(255, 255, 255, .07);
}
.brand.collapsed { padding: 0 15px; }
.brand-mark {
  width: 34px; height: 34px;
  flex-shrink: 0;
  border-radius: 9px;
  background: linear-gradient(135deg, var(--brand-400), var(--brand-600));
  color: #fff;
  display: flex; align-items: center; justify-content: center;
  box-shadow: 0 4px 12px var(--btn-primary-shadow);
}
.brand-text { min-width: 0; }
.brand-name { color: #fff; font-size: 16px; font-weight: 600; letter-spacing: 1px; line-height: 1.2; }
.brand-sub { color: rgba(185, 205, 194, .55); font-size: 9px; letter-spacing: 1.4px; margin-top: 3px; }

.side-menu {
  flex: 1;
  border-right: none;
  padding: 4px 8px 10px;
  overflow-y: auto;
}
/* 深色底上的细滚动条，静止时几乎隐形 */
.side-menu::-webkit-scrollbar { width: 6px; }
.side-menu::-webkit-scrollbar-track { background: transparent; }
.side-menu::-webkit-scrollbar-thumb { background: rgba(255, 255, 255, .08); border-radius: 3px; }
.side-menu:hover::-webkit-scrollbar-thumb { background: rgba(255, 255, 255, .18); }

/* ---- 分组标题（展开态） / 分隔线（折叠态） ---- */
.menu-group {
  list-style: none;
  padding: 14px 14px 6px;
  font-size: 11px;
  line-height: 1;
  letter-spacing: .09em;
  color: var(--text-sidebar);
  opacity: .5;
  user-select: none;
}
.menu-group:first-child { padding-top: 8px; }
.menu-group-line {
  list-style: none;
  height: 1px;
  margin: 8px 12px;
  background: rgba(255, 255, 255, .08);
}

/* ---- 态一：默认（40px 紧凑行高） ---- */
.side-menu :deep(.el-menu-item),
.side-menu :deep(.el-sub-menu__title) {
  height: 40px;
  line-height: 40px;
  border-radius: var(--radius-sm);
  margin-bottom: 2px;
  padding-left: 14px !important;
  color: var(--text-sidebar);
  transition: background var(--dur-fast) var(--ease), color var(--dur-fast) var(--ease);
}
.side-menu :deep(.el-menu-item .el-icon),
.side-menu :deep(.el-sub-menu__title .el-icon) {
  margin-right: 10px;
  opacity: .72;
  transition: opacity var(--dur-fast) var(--ease);
}

/* ---- 态二：悬停 ---- */
.side-menu :deep(.el-menu-item:hover),
.side-menu :deep(.el-sub-menu__title:hover) {
  background: rgba(255, 255, 255, .055) !important;
  color: #fff;
}
.side-menu :deep(.el-menu-item:hover .el-icon),
.side-menu :deep(.el-sub-menu__title:hover .el-icon) { opacity: 1; }

/* ---- 态三：父级展开（不铺整块色，只给极淡底 + 图标提亮） ---- */
.side-menu :deep(.el-sub-menu.is-opened > .el-sub-menu__title),
.side-menu :deep(.el-sub-menu.is-active > .el-sub-menu__title) {
  background: rgba(255, 255, 255, .04) !important;
  color: #fff;
}
.side-menu :deep(.el-sub-menu.is-opened > .el-sub-menu__title .el-icon),
.side-menu :deep(.el-sub-menu.is-active > .el-sub-menu__title .el-icon) { opacity: 1; }

/* ---- 态四：当前项（叶子或子项）—— 浅品牌胶囊 + 左侧竖条 ---- */
.side-menu :deep(.el-menu-item.is-active) {
  position: relative;
  background: color-mix(in srgb, var(--brand-500) 20%, transparent) !important;
  color: #fff !important;
}
.side-menu :deep(.el-menu-item.is-active::before) {
  content: '';
  position: absolute;
  left: 0;
  top: 50%;
  transform: translateY(-50%);
  width: 3px;
  height: 16px;
  border-radius: 0 2px 2px 0;
  background: var(--brand-400);
}
.side-menu :deep(.el-menu-item.is-active .el-icon) { opacity: 1; }

/* ---- 子项：缩进对齐父级图标，加竖向引导线 ---- */
.side-menu :deep(.el-sub-menu .el-menu-item) {
  min-width: 0;
  height: 36px;
  line-height: 36px;
  padding-left: 48px !important;
  font-size: 13px;
}
.side-menu :deep(.el-menu--inline) { position: relative; padding-bottom: 4px; }
.side-menu :deep(.el-menu--inline)::before {
  content: '';
  position: absolute;
  left: 34px;
  top: 4px;
  bottom: 10px;
  width: 1px;
  background: rgba(255, 255, 255, .09);
}

.side-menu.el-menu--collapse :deep(.el-menu-item),
.side-menu.el-menu--collapse :deep(.el-sub-menu__title) {
  padding: 0 !important;
  display: flex;
  align-items: center;
  justify-content: center;
}
.side-menu.el-menu--collapse :deep(.el-menu-item .el-icon),
.side-menu.el-menu--collapse :deep(.el-sub-menu__title .el-icon) {
  margin: 0 !important;
  width: 20px;
}

.aside-footer {
  height: 40px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 20px;
  font-size: 11px;
  color: rgba(185, 205, 194, .5);
  border-top: 1px solid rgba(255, 255, 255, .06);
}
.dot { width: 6px; height: 6px; border-radius: 50%; background: var(--brand-400); box-shadow: 0 0 6px var(--brand-400); }

/* ---- 内容区 ---- */
.content-wrap { background: var(--bg-page); }
.header {
  height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border-color-light);
  padding: 0 8px;
}
.header-left, .header-right { display: flex; align-items: center; }
.collapse-btn {
  width: 34px; height: 34px;
  display: flex; align-items: center; justify-content: center;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-regular);
  cursor: pointer;
  transition: background var(--dur-fast);
  margin-right: 14px;
}
.collapse-btn:hover { background: var(--bg-muted); color: var(--brand-600); }
.icon-btn {
  width: 34px; height: 34px;
  display: flex; align-items: center; justify-content: center;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-regular);
  cursor: pointer;
  transition: background var(--dur-fast), color var(--dur-fast);
  margin-right: 6px;
}
.icon-btn:hover { background: var(--bg-muted); color: var(--brand-600); }
.breadcrumb { display: flex; align-items: center; gap: 8px; font-size: var(--text-sm); }
.crumb-root { color: var(--text-secondary); }
.crumb-sep { color: var(--ink-300); font-size: 12px; }
.crumb-current { color: var(--text-primary); font-weight: 500; }

.env-badge {
  display: flex; align-items: center; gap: 6px;
  font-size: 12px; color: var(--text-secondary);
  background: var(--bg-muted);
  padding: 5px 10px;
  border-radius: var(--radius-pill);
}
.env-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--brand-500); }
.divider-v { width: 1px; height: 20px; background: var(--border-color); margin: 0 16px; }
.user-chip { display: flex; align-items: center; gap: 9px; cursor: pointer; }
.avatar {
  width: 32px; height: 32px;
  border-radius: 50%;
  background: linear-gradient(135deg, var(--brand-400), var(--brand-700));
  color: #fff;
  display: flex; align-items: center; justify-content: center;
  font-size: 14px; font-weight: 600;
}
.user-name { font-size: var(--text-sm); color: var(--text-primary); font-weight: 500; }
.user-caret { color: var(--text-secondary); font-size: 12px; }

.main { padding: 20px 8px 24px 8px; overflow-y: auto; }
</style>

<style>
/* 主题选择面板：popover teleport 到 body，需全局样式 */
.theme-popper.el-popover {
  padding: 0;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  background: var(--bg-surface);
}
.theme-panel { color: var(--text-primary); }
.theme-panel-head { padding: 14px 16px 10px; }
.theme-panel-title { display: block; font-size: var(--text-base); font-weight: 600; }
.theme-panel-sub { display: block; font-size: var(--text-xs); color: var(--text-secondary); margin-top: 2px; }
.theme-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
  padding: 4px 16px 14px;
}
.theme-swatch {
  display: flex; flex-direction: column; align-items: center; gap: 6px;
  padding: 6px 2px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  cursor: pointer;
  transition: background var(--dur-fast), border-color var(--dur-fast);
}
.theme-swatch:hover { background: var(--bg-muted); }
.theme-swatch.active { border-color: var(--brand-500); background: var(--brand-50); }
.swatch-color {
  width: 34px; height: 34px;
  border-radius: 10px;
  display: flex; align-items: center; justify-content: center;
  color: #fff;
  box-shadow: inset 0 1px 0 rgba(255,255,255,.25), 0 2px 6px rgba(0,0,0,.15);
}
.swatch-name { font-size: 11px; color: var(--text-regular); line-height: 1.2; text-align: center; }
.theme-swatch.active .swatch-name { color: var(--brand-700); font-weight: 500; }
.theme-panel-foot {
  padding: 10px 16px;
  border-top: 1px solid var(--border-color-light);
  font-size: var(--text-xs);
  color: var(--text-placeholder);
}
</style>
