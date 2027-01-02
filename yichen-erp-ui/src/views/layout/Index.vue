<template>
  <el-container class="layout">
    <div v-if="isNarrow && drawerOpen" class="drawer-mask" @click="drawerOpen = false"></div>
    <el-aside
      :width="isNarrow ? '232px' : (collapsed ? '64px' : '232px')"
      class="aside"
      :class="{ drawer: isNarrow, open: drawerOpen }"
    >
      <div class="brand" :class="{ collapsed }">
        <div class="brand-mark"><el-icon :size="20"><Connection /></el-icon></div>
        <div v-if="!collapsed" class="brand-text">
          <div class="brand-name">易宸 ERP</div>
          <div class="brand-sub">ENTERPRISE SUITE</div>
        </div>
        <button v-if="isNarrow" class="drawer-close" title="关闭菜单" @click="drawerOpen = false">
          <el-icon :size="16"><Close /></el-icon>
        </button>
      </div>

      <!-- 菜单搜索：展开态为输入框，折叠态为图标入口 -->
      <div v-if="!collapsed" class="menu-search">
        <div class="search-box" :class="{ focused: !!search }">
          <el-icon :size="14" class="search-icon"><Search /></el-icon>
          <input
            ref="searchInput"
            v-model="search"
            type="text"
            placeholder="搜索菜单…"
            aria-label="搜索菜单"
            @keydown.esc="search = ''"
          />
          <button v-if="search" class="search-clear" title="清空" @click="search = ''">
            <el-icon :size="13"><Close /></el-icon>
          </button>
        </div>
      </div>
      <button v-else class="search-collapsed" title="搜索菜单" @click="openSearch">
        <el-icon :size="16"><Search /></el-icon>
      </button>

      <el-menu
        ref="menuRef"
        :default-active="$route.path"
        :collapse="collapsed"
        :collapse-transition="false"
        router
        class="side-menu"
        @select="closeDrawerIfNarrow"
        :class="{ 'is-empty-search': !!search && !groupedMenus.length }"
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
                <span v-if="!collapsed && badges[item.path]" class="menu-badge" :class="badges[item.path].tone">
                  {{ badgeText(badges[item.path].n) }}
                </span>
                <i v-if="collapsed && badges[item.path]" class="menu-badge-dot" :class="badges[item.path].tone"></i>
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
                <span v-if="!collapsed && badges[item.path]" class="menu-badge" :class="badges[item.path].tone">
                  {{ badgeText(badges[item.path].n) }}
                </span>
                <i v-if="collapsed && badges[item.path]" class="menu-badge-dot" :class="badges[item.path].tone"></i>
              </el-menu-item>
            </el-tooltip>
          </template>
        </template>
      </el-menu>
      <div v-if="search && !groupedMenus.length" class="menu-empty">
        <el-icon :size="18"><Search /></el-icon>
        <span>未找到「{{ search }}」相关菜单</span>
      </div>
      <div class="aside-footer" :class="{ collapsed }" :title="collapsed ? '服务运行正常' : ''">
        <span class="status">
          <span class="dot"></span>
          <span v-if="!collapsed" class="status-text">服务运行正常</span>
        </span>
        <span v-if="!collapsed" class="ver">v0.1.0</span>
      </div>
    </el-aside>

    <el-container class="content-wrap">
      <el-header class="header">
        <div class="header-left">
          <button
            class="collapse-btn"
            @click="toggleSidebar"
            :title="isNarrow ? '打开菜单' : (collapsed ? '展开菜单' : '收起菜单')"
          >
            <el-icon :size="18"><Menu v-if="isNarrow" /><Expand v-else-if="collapsed" /><Fold v-else /></el-icon>
          </button>
          <div class="breadcrumb">
            <span class="crumb-root">易宸 ERP</span>
            <el-icon class="crumb-sep"><ArrowRight /></el-icon>
            <span class="crumb-current">{{ $route.meta.title }}</span>
          </div>
        </div>
        <div class="header-right">
          <button class="icon-btn todo-btn" title="待办审批" @click="goTodo">
            <el-badge :value="todoCount" :hidden="!todoCount" :max="99">
              <el-icon :size="18"><Stamp /></el-icon>
            </el-badge>
          </button>
          <el-popover placement="bottom-end" :width="300" trigger="click" popper-class="theme-popper">
            <template #reference>
              <button class="icon-btn" title="偏好设置">
                <el-icon :size="18"><Brush /></el-icon>
              </button>
            </template>
            <div class="theme-panel">
              <div class="theme-panel-head">
                <span class="theme-panel-title">偏好设置</span>
                <span class="theme-panel-sub">配色、信息密度与圆角，仅对本机生效</span>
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

              <div class="pref-row">
                <span class="pref-label">密度</span>
                <div class="pref-seg">
                  <button
                    v-for="d in themeStore.densityOptions"
                    :key="d.id"
                    class="pref-seg-btn"
                    :class="{ active: themeStore.density === d.id }"
                    :title="d.desc"
                    @click="themeStore.applyDensity(d.id)"
                  >
                    <span class="seg-preview den" :class="d.id"><i></i><i></i><i></i></span>
                    <span class="seg-name">{{ d.name }}</span>
                  </button>
                </div>
              </div>

              <div class="pref-row">
                <span class="pref-label">圆角</span>
                <div class="pref-seg">
                  <button
                    v-for="r in themeStore.radiusOptions"
                    :key="r.id"
                    class="pref-seg-btn"
                    :class="{ active: themeStore.radius === r.id }"
                    :title="r.desc"
                    @click="themeStore.applyRadius(r.id)"
                  >
                    <span class="seg-preview rad" :class="r.id"></span>
                    <span class="seg-name">{{ r.name }}</span>
                  </button>
                </div>
              </div>

              <div class="theme-panel-foot">
                <span>偏好已自动保存</span>
                <button class="pref-reset" @click="themeStore.reset()">恢复默认</button>
              </div>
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
                <el-dropdown-item command="password">修改密码</el-dropdown-item>
                <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>
      <el-main ref="mainRef" class="main">
        <!-- 统一页头：业务页由路由 meta 提供标题与描述，工作台有自己的问候条故隐藏 -->
        <div v-if="!route.meta.hideHeader" class="page-header">
          <div class="ph-left">
            <div class="ph-eyebrow">{{ sectionLabel }}</div>
            <h1 class="ph-title">{{ route.meta.title }}</h1>
            <p v-if="route.meta.desc" class="ph-desc">{{ route.meta.desc }}</p>
          </div>
          <div class="ph-right">
            <span class="ph-date">{{ todayLabel }}</span>
          </div>
        </div>
        <router-view v-slot="{ Component }">
          <transition name="page" mode="out-in">
            <component :is="Component" :key="route.path" />
          </transition>
        </router-view>
      </el-main>
    </el-container>
  </el-container>

  <!-- 修改密码：顶栏下拉入口；弹窗渲染在 body 下，样式放在非 scoped 块 -->
  <el-dialog
    v-model="pwdDialog"
    title="修改密码"
    width="440px"
    class="pwd-dialog"
    :close-on-click-modal="false"
    @closed="resetPwdForm"
  >
    <el-form ref="pwdFormRef" :model="pwdForm" :rules="pwdRules" label-width="84px" @submit.prevent>
      <el-form-item label="原密码" prop="oldPassword">
        <el-input v-model="pwdForm.oldPassword" type="password" show-password autocomplete="current-password" placeholder="请输入当前密码" />
      </el-form-item>
      <el-form-item label="新密码" prop="newPassword">
        <el-input v-model="pwdForm.newPassword" type="password" show-password autocomplete="new-password" placeholder="8-64 位，需含字母和数字" />
      </el-form-item>
      <el-form-item label="确认密码" prop="confirmPassword">
        <el-input v-model="pwdForm.confirmPassword" type="password" show-password autocomplete="new-password" placeholder="再次输入新密码" @keyup.enter="submitPwd" />
      </el-form-item>
      <div class="pwd-hint">密码需至少 8 位，且同时包含字母和数字</div>
    </el-form>
    <template #footer>
      <el-button @click="pwdDialog = false">取消</el-button>
      <el-button type="primary" :loading="pwdSaving" @click="submitPwd">确认修改</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch, nextTick, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { useThemeStore } from '@/store/theme'
import { ElMessage } from 'element-plus'
import { changePassword } from '@/api/auth'
import { runLocked } from '@/utils/actionLock'
import {
  DataBoard, Setting, Goods, ShoppingCart, Box, Sell, Wallet, Connection, TrendCharts,
  Fold, Expand, ArrowRight, ArrowDown, Brush, Check, Menu, Close, Search, Stamp, Histogram, Files, Clock,
  Money, Medal
} from '@element-plus/icons-vue'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const themeStore = useThemeStore()
const collapsed = ref(false)

/* ---- 窄屏抽屉：≤1100px 侧栏转浮层 ---- */
const NARROW_AT = 1100
const isNarrow = ref(typeof window !== 'undefined' && window.innerWidth <= NARROW_AT)
const drawerOpen = ref(false)
const updateNarrow = () => {
  const next = window.innerWidth <= NARROW_AT
  if (isNarrow.value !== next) {
    isNarrow.value = next
    drawerOpen.value = false
  }
}
const toggleSidebar = () => {
  if (isNarrow.value) {
    drawerOpen.value = true
    collapsed.value = false
  } else {
    collapsed.value = !collapsed.value
  }
}

/* ---- 统一页头的元信息 ---- */
const SECTIONS: Record<string, string> = {
  base: '基础资料', purchase: '采购管理', inventory: '库存管理',
  sales: '销售管理', finance: '财务管理', report: '经营分析', system: '系统管理'
}
const sectionLabel = computed(() => SECTIONS[route.path.split('/')[1]] || '工作台')
const now = new Date()
const weekdays = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']
const todayLabel = `${now.getFullYear()}年${now.getMonth() + 1}月${now.getDate()}日 ${weekdays[now.getDay()]}`

/* ---- 菜单搜索 ---- */
const search = ref('')
const searchInput = ref<HTMLInputElement | null>(null)
const menuRef = ref<any>(null)
const norm = (s: string) => s.toLowerCase().replace(/\s+/g, '')
const matches = (node: MenuNode, q: string) =>
  !q || norm(node.title).includes(q) || norm(node.path).includes(q) || norm(node.keywords || '').includes(q)

const openSearch = async () => {
  if (isNarrow.value) drawerOpen.value = true
  collapsed.value = false
  await nextTick()
  searchInput.value?.focus()
}

/** 菜单配置：permission 为权限码，与后端 sys_permission 对应 */
interface MenuNode {
  path: string
  title: string
  icon?: any
  permission?: string
  group?: MenuGroup
  /** 拼音首字母辅助搜索：搜 cg 命中采购管理、搜 yszk 命中应收账款 */
  keywords?: string
  children?: MenuNode[]
}

/** 侧栏语义分组：概览 / 业务 / 系统 */
type MenuGroup = 'overview' | 'biz' | 'sys'

const menus: MenuNode[] = [
  { path: '/dashboard', title: '工作台', icon: DataBoard, keywords: 'gzt dashboard home', group: 'overview' },
  { path: '/workflow/todos', title: '待办审批', icon: Stamp, keywords: 'db 审批 todos approval', group: 'overview' },
  { path: '/report/analysis', title: '经营分析', icon: TrendCharts, permission: 'report:analysis', keywords: 'jfx report analysis', group: 'overview' },
  { path: '/report/inventory-cost', title: '存货成本', icon: Box, permission: 'report:analysis', keywords: 'chcb cost ledger 明细账 估值 结存 1405', group: 'overview' },
  { path: '/report/work-order-cost', title: '工单成本', icon: Histogram, permission: 'report:analysis', keywords: 'gdcb cost 料工费 生产成本 work order wo', group: 'overview' },
  { path: '/report/subcontract', title: '委外台账', icon: Files, permission: 'report:analysis', keywords: 'wwtz subcontract 委外 在外 1408 台账', group: 'overview' },
  { path: '/report/serial-trace', title: '序列号追溯', icon: Search, permission: 'report:analysis', keywords: 'xlhzs serial trace 追溯 序列号 sn 履历 召回', group: 'overview' },
  { path: '/report/stock-aging', title: '库龄分析', icon: Clock, permission: 'report:analysis', keywords: 'klfx stock aging 库龄 呆滞 慢动销 fifo 分层 老化', group: 'overview' },
  { path: '/report/stock-warehouse', title: '按仓库存趋势', icon: DataBoard, permission: 'report:analysis', keywords: 'ackcqs warehouse trend 按仓 仓库 快照 趋势 周转 期末 平均库存', group: 'overview' },
  { path: '/report/production-cost', title: '生产成本月结', icon: Money, permission: 'report:analysis', keywords: 'sccbyj production cost 在制 wip 月结 5001 5002 5101 归集 分配', group: 'overview' },
  { path: '/report/sales-gross-margin', title: '销售毛利', icon: TrendCharts, permission: 'report:analysis', keywords: 'xsmll gross margin 毛利 毛利额 毛利率 客户 物料 业务员 价格来源 协议价 赚', group: 'overview' },
  { path: '/report/supplier-performance', title: '供应商绩效', icon: Medal, permission: 'report:analysis', keywords: 'gysjx supplier scorecard 绩效 准时率 otd 交付 偏差 退货率 评分 评分卡', group: 'overview' },
  {
    path: '/base', title: '基础资料', icon: Goods, permission: 'biz:base', keywords: 'jczl base', group: 'biz',
    children: [
      { path: '/base/materials', title: '物料管理', keywords: 'wlgl material' },
      { path: '/base/customers', title: '客户管理', keywords: 'khgl customer' },
      { path: '/base/suppliers', title: '供应商管理', keywords: 'gysgl supplier' },
      { path: '/base/batches', title: '批次档案', permission: 'base:batch', keywords: 'pcda batch pici xiaoqi' },
      { path: '/base/serials', title: '序列号档案', permission: 'base:serial', keywords: 'xlhda serial sn xuliehao' }
    ]
  },
  {
    path: '/purchase', title: '采购管理', icon: ShoppingCart, permission: 'biz:purchase', keywords: 'cg purchase', group: 'biz',
    children: [
      { path: '/purchase/price-agreements', title: '供应商价格协议', permission: 'purchase:price', keywords: 'gysjzxy price agreement 价格 协议 供应商价 取价' },
      { path: '/purchase/quotations', title: '采购报价单', permission: 'purchase:quotation', keywords: 'cgbjd quotation quote baojia 比价' },
      { path: '/purchase/requisitions', title: '采购申请', permission: 'purchase:requisition', keywords: 'cgpurchase requisition sqd' },
      { path: '/purchase/orders', title: '采购订单', permission: 'purchase:order', keywords: 'cgdd order' },
      { path: '/purchase/receives', title: '采购入库单', permission: 'purchase:receive', keywords: 'cgrkd receive' },
      { path: '/purchase/returns', title: '采购退货', permission: 'purchase:return', keywords: 'cgth return tuihuo' },
      { path: '/purchase/subcontracts', title: '委外加工', permission: 'purchase:subcontract', keywords: 'wwjg subcontract weiwai waixie 委外 外协' }
    ]
  },
  {
    path: '/inventory', title: '库存管理', icon: Box, permission: 'inv:manage', keywords: 'kc inventory', group: 'biz',
    children: [
      { path: '/inventory/stocks', title: '库存台账', permission: 'inv:stock', keywords: 'kctz stock' },
      { path: '/inventory/warehouses', title: '仓库管理', permission: 'inv:warehouse', keywords: 'ckgl warehouse' },
      { path: '/inventory/checks', title: '库存盘点', permission: 'inv:check', keywords: 'kcpd check' },
      { path: '/inventory/transfers', title: '库存调拨', permission: 'inv:transfer', keywords: 'kcdb transfer' },
      { path: '/inventory/status-transfers', title: '库存状态转移', permission: 'inv:status', keywords: 'kcztzy status transfer zj' },
      { path: '/inventory/cost-adjusts', title: '成本重估单', permission: 'inv:stock', keywords: 'cbzgzt cost adjust adjust' },
      { path: '/inventory/opening', title: '库存期初', permission: 'inv:opening', keywords: 'kcqc opening qichu' },
      { path: '/inventory/disposals', title: '序列号处置', permission: 'inv:disposal', keywords: 'xlhcz serial disposal baofei rangbu 报废 让步接收' }
    ]
  },
  {
    path: '/sales', title: '销售管理', icon: Sell, permission: 'biz:sales', keywords: 'xs sales', group: 'biz',
    children: [
      { path: '/sales/price-agreements', title: '客户价格协议', permission: 'sales:price', keywords: 'khjzxy price agreement 价格 协议 阶梯 客户价' },
      { path: '/sales/quotations', title: '销售报价单', permission: 'sales:quotation', keywords: 'xsbjd quotation quote 报价 转单' },
      { path: '/sales/orders', title: '销售订单', permission: 'sales:order', keywords: 'xsdd order' },
      { path: '/sales/promises', title: '承诺履约', permission: 'sales:order', keywords: 'cnly promise attainment 达成率 逾期' },
      { path: '/sales/credit', title: '客户信用', permission: 'sales:credit', keywords: 'khxy credit 额度 敞口 逾期' },
      { path: '/sales/credit-release', title: '信用放行', permission: 'sales:credit-release', keywords: 'xyfx credit release 放行 特批 超额' },
      { path: '/sales/deliveries', title: '销售出库单', permission: 'sales:delivery', keywords: 'xsckd delivery' },
      { path: '/sales/returns', title: '销售退货单', permission: 'sales:return', keywords: 'xsth return tuihuo' }
    ]
  },
  {
    path: '/finance', title: '财务管理', icon: Wallet, permission: 'fin:voucher', keywords: 'cw finance', group: 'biz',
    children: [
      { path: '/finance/vouchers', title: '财务凭证', permission: 'fin:voucher', keywords: 'cwpz voucher' },
      { path: '/finance/receivables', title: '应收账款', permission: 'fin:receivable', keywords: 'yszk receivable ar' },
      { path: '/finance/payables', title: '应付账款', permission: 'fin:payable', keywords: 'yfzk payable ap' },
      { path: '/finance/balance', title: '科目余额表', permission: 'fin:report', keywords: 'kmyeb balance' },
      { path: '/finance/ledger', title: '明细账与总账', permission: 'fin:report', keywords: 'mxz zz ledger detail general 明细账 总账 流水' },
      { path: '/finance/balance-sheet', title: '资产负债表', permission: 'fin:report', keywords: 'zcfzb balance sheet' },
      { path: '/finance/cash-flow', title: '现金流量表', permission: 'fin:report', keywords: 'xjllb cash flow' },
      { path: '/finance/profit', title: '经营利润表', permission: 'fin:report', keywords: 'jylrb profit' },
      { path: '/finance/invoices', title: '发票管理', permission: 'fin:invoice', keywords: 'fpgl invoice' },
      { path: '/finance/periods', title: '会计期间', permission: 'fin:period', keywords: 'kjqj period 关账 反关账 close' },
      { path: '/finance/assets', title: '固定资产', permission: 'fin:asset', keywords: 'gdzc fixed asset 折旧 报废 卡片' },
      { path: '/finance/opening', title: '期初余额', permission: 'fin:opening', keywords: 'qcye opening 期初' },
      { path: '/finance/overhead', title: '制造费用', permission: 'fin:period', keywords: 'zzfy overhead 归集 分配 分摊' },
      { path: '/finance/prepayments', title: '预付款', permission: 'fin:prepayment:view', keywords: 'yfk prepayment 预付 定金 冲抵' },
      { path: '/finance/bad-debts', title: '坏账准备', permission: 'fin:baddebts', keywords: 'hzzb bad debt 坏账 账龄 计提 1231 6702 应收' },
      { path: '/finance/impairment', title: '存货跌价', permission: 'fin:impairment', keywords: 'chdj impairment 跌价 减值 可变现 nrv 存货' },
      { path: '/finance/cash-forecast', title: '资金计划', permission: 'fin:cashforecast', keywords: 'zjih cash forecast 资金 计划 头寸 预测 缺口 现金流' },
      { path: '/finance/expense', title: '费用报销', permission: 'fin:expense', keywords: 'fybx expense claim 报销 差旅 办公费 招待费 运费 付款' },
      { path: '/finance/bill-receivables', title: '应收票据', permission: 'fin:bill', keywords: 'yspj bill receivable 票据 承兑 托收 贴现 背书 拒付 退票' },
      { path: '/finance/bill-payables', title: '应付票据', permission: 'fin:bill-payable', keywords: 'yfpj bill payable 票据 开票 承兑 付款 退票' },
      { path: '/finance/arap-statement', title: '往来对账单', permission: 'fin:arap-statement', keywords: 'wldzd statement 对账单 客户对账 供应商对账 期初 期末 未结 打印' },
      { path: '/finance/bank-recon-board', title: '银行对账看板', permission: 'fin:bank-recon:report', keywords: 'yhdzhkb board 对账看板 矩阵 账龄 未达 挂账 月结 逾期' },
      { path: '/finance/payment-run', title: '付款排程', permission: 'fin:payment-run:view', keywords: 'fkpc payment run 付款排程 批量付款 付款批 到期 应付 出纳' },
      { path: '/finance/receipt-run', title: '收款排程', permission: 'fin:receipt-run:view', keywords: 'skpc receipt run 收款排程 批量收款 收款批 到期 应收 客户回款' },
      { path: '/finance/bank-recon', title: '银行对账', permission: 'fin:bank-recon', keywords: 'yhdzh bank reconciliation 对账单 流水 勾对 调节表 未达' },
      { path: '/finance/vat-filing', title: '增值税申报', permission: 'fin:report', keywords: 'zzssb vat filing 增值税 申报 底稿 销项 进项 留抵 应纳 税率' },
      { path: '/finance/surcharge-provision', title: '附加税费计提', permission: 'fin:surcharge', keywords: 'fjss cjjs surcharge 附加税 城建税 教育费附加 地方教育附加 计提 6403 2221-03' },
      { path: '/finance/tax-payment', title: '税款缴纳', permission: 'fin:tax-payment', keywords: 'ssjn tax payment 税款缴纳 增值税结转 未交增值税 缴纳 附加税 2221-06 1002' },
      { path: '/finance/income-tax', title: '企业所得税', permission: 'fin:income-tax', keywords: 'qysds income tax 企业所得税 季度预缴 所得税费用 6801 2221-07 累计 预缴' }
    ]
  },
  { path: '/system/open-apps', title: '开放平台', icon: Connection, permission: 'openapi:app', keywords: 'kfpt open api', group: 'sys' },
  {
    path: '/system', title: '系统管理', icon: Setting, permission: 'sys:manage', keywords: 'xtgl system', group: 'sys',
    children: [
      { path: '/system/users', title: '用户管理', permission: 'sys:user', keywords: 'yhgl user' },
      { path: '/system/roles', title: '角色管理', permission: 'sys:role', keywords: 'jsgl role' },
      { path: '/system/approval-rules', title: '审批规则', permission: 'sys:approval', keywords: 'sppz 审批规则 approval rule' },
      { path: '/system/orgs', title: '组织架构', permission: 'sys:org', keywords: 'zzjg org department dept' },
      { path: '/system/oper-logs', title: '操作日志', permission: 'sys:operlog', keywords: 'czrz oper log audit' }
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

/** 搜索过滤：父级命中则展示其全部子项；子项命中则只展示命中子项 */
const filteredMenus = computed(() => {
  const q = norm(search.value)
  if (!q) return visibleMenus.value
  return visibleMenus.value
    .map(m => {
      if (matches(m, q)) return m
      if (!m.children) return null
      const children = m.children.filter(c => matches(c, q))
      return children.length ? { ...m, children } : null
    })
    .filter(Boolean) as MenuNode[]
})

/** 按语义分组，空组自动省略 */
const groupedMenus = computed(() =>
  MENU_GROUPS
    .map(g => ({ ...g, items: filteredMenus.value.filter(m => m.group === g.key) }))
    .filter(g => g.items.length > 0)
)

// 搜索时自动展开命中的父菜单，省去手动逐一点开
watch(search, async () => {
  if (!search.value) return
  await nextTick()
  filteredMenus.value.filter(m => m.children).forEach(m => menuRef.value?.open(m.path))
})

// 窄屏下跳转后收起抽屉；点当前页菜单时路由不变，靠 select 事件兜底
const closeDrawerIfNarrow = () => {
  if (isNarrow.value) drawerOpen.value = false
}
watch(() => route.path, closeDrawerIfNarrow)

// 切换页面后内容区回到顶部（滚动容器是 el-main，vue-router 的 scrollBehavior 管不到）
const mainRef = ref<any>()
watch(() => route.path, () => {
  nextTick(() => {
    const el = mainRef.value?.$el as HTMLElement | undefined
    if (el) el.scrollTop = 0
  })
})

/* ---- 修改密码 ---- */
const pwdDialog = ref(false)
const pwdSaving = ref(false)
const pwdForm = ref({ oldPassword: '', newPassword: '', confirmPassword: '' })
const pwdFormRef = ref<any>()
const pwdRules = {
  oldPassword: [{ required: true, message: '请输入原密码', trigger: 'blur' }],
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 8, max: 64, message: '长度需为 8-64 位', trigger: 'blur' },
    { pattern: /[A-Za-z]/, message: '需包含字母', trigger: 'blur' },
    { pattern: /\d/, message: '需包含数字', trigger: 'blur' }
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule: any, value: string, callback: any) => {
        if (value === pwdForm.value.newPassword) callback()
        else callback(new Error('两次输入的密码不一致'))
      },
      trigger: 'blur'
    }
  ]
}

function resetPwdForm() {
  pwdForm.value = { oldPassword: '', newPassword: '', confirmPassword: '' }
  pwdFormRef.value?.clearValidate()
}

function openPwdDialog() {
  resetPwdForm()
  pwdDialog.value = true
  nextTick(() => pwdFormRef.value?.clearValidate())
}

async function submitPwd() {
  const valid = await pwdFormRef.value?.validate().catch(() => false)
  if (!valid) return
  await runLocked('change-password', async () => {
    pwdSaving.value = true
    try {
      await changePassword({
        oldPassword: pwdForm.value.oldPassword,
        newPassword: pwdForm.value.newPassword
      })
      pwdDialog.value = false
      ElMessage.success('密码已修改')
    } catch {
      // 错误提示已由 request 拦截器统一弹出，这里吞掉避免未处理的 rejection
    } finally {
      pwdSaving.value = false
    }
  })
}

function onCommand(cmd: string) {
  if (cmd === 'password') {
    openPwdDialog()
  } else if (cmd === 'logout') {
    userStore.logout()
    router.push('/login')
  }
}

/* ---- 菜单徽标：用真实待办数，静默加载，失败不影响导航 ---- */
type BadgeTone = 'normal' | 'warn' | 'danger'
interface Badge { n: number; tone: BadgeTone }

const badges = ref<Record<string, Badge>>({})
/** 顶栏待办数（我的审批待办，与侧栏徽标分开：它只算「轮到我了」） */
const todoCount = ref(0)
const goTodo = () => router.push('/workflow/todos')
const badgeText = (n: number) => (n > 99 ? '99+' : String(n))
const isPending = (s: string) => s === 'DRAFT' || s === 'SUBMITTED'
const recordsOf = (res: any): any[] => (res && Array.isArray(res.records) ? res.records : [])

async function loadBadges() {
  const page = { pageNum: 1, pageSize: 200 }
  const empty = { records: [], total: 0 }
  const safe = async (fn: () => Promise<any>) => { try { return await fn() } catch { return empty } }

  try {
    const [po, so, ar, warn, todo] = await Promise.all([
      safe(() => import('@/api/purchase').then(m => m.listOrders(page))),
      safe(() => import('@/api/sales').then(m => m.listSalesOrders(page))),
      safe(() => import('@/api/finance').then(m => m.listReceivables({ pageNum: 1, pageSize: 1 }))),
      safe(() => import('@/api/inventory').then(m => m.listWarnings({ pageNum: 1, pageSize: 1 }))),
      safe(() => import('@/api/workflow').then(m => m.myTodo(100)) as any)
    ])

    todoCount.value = Array.isArray(todo) ? todo.length : 0

    const next: Record<string, Badge> = {}
    const pending = (res: any) => recordsOf(res).filter(r => isPending(r.status)).length

    // 采购 / 销售：草稿+待审批的单据数
    const poN = pending(po)
    if (poN) next['/purchase'] = { n: poN, tone: 'warn' }
    const soN = pending(so)
    if (soN) next['/sales'] = { n: soN, tone: 'warn' }
    // 财务：未核销应收单数（待收款，非审批类，用中性色）
    const arN = Number((ar as any)?.total || 0)
    if (arN) next['/finance'] = { n: arN, tone: 'normal' }
    // 库存：低于安全库存的台账数（风险，用危险色）
    const warnN = Number((warn as any)?.total || 0)
    if (warnN) next['/inventory'] = { n: warnN, tone: 'danger' }

    badges.value = next
  } catch {
    /* 徽标只是锦上添花，静默失败 */
  }
}

onMounted(() => {
  if (userStore.token) {
    userStore.fetchMe()
  }
  loadBadges()
  window.addEventListener('resize', updateNarrow)
})

/** 切页就刷一次待办数：审批完回到单据统计立刻变少 */
watch(() => route.path, () => {
  if (!userStore.token) return
  import('@/api/workflow').then(m => m.myTodo(100))
    .then(t => { todoCount.value = Array.isArray(t) ? t.length : 0 })
    .catch(() => { /* 静默 */ })
})

onUnmounted(() => {
  window.removeEventListener('resize', updateNarrow)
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
  position: relative;
  border-bottom: 1px solid rgba(255, 255, 255, .07);
  /* 左上角极淡光晕，给深色面板一点空气感 */
  background: radial-gradient(130% 130% at 0% 0%, rgba(255, 255, 255, .06), transparent 62%);
}
/* 品牌色细线，只在下边框左段 */
.brand::after {
  content: '';
  position: absolute;
  left: 18px;
  right: 40%;
  bottom: -1px;
  height: 1px;
  background: linear-gradient(90deg, color-mix(in srgb, var(--brand-400) 75%, transparent), transparent);
  opacity: .55;
}
.brand.collapsed { padding: 0; justify-content: center; }
.brand.collapsed::after { left: 14px; right: 14px; }
.brand-mark {
  width: 34px; height: 34px;
  flex-shrink: 0;
  border-radius: 10px;
  position: relative;
  background: linear-gradient(150deg, var(--brand-400) 0%, var(--brand-600) 58%, var(--brand-700) 100%);
  color: #fff;
  display: flex; align-items: center; justify-content: center;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, .34),
    inset 0 -1px 0 rgba(0, 0, 0, .16),
    0 6px 14px -5px var(--btn-primary-shadow);
}
/* 内圈细边，模拟玻璃切边 */
.brand-mark::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  border: 1px solid rgba(255, 255, 255, .16);
  pointer-events: none;
}
.brand-text { min-width: 0; }
.brand-name {
  color: #fff;
  font-size: 15.5px;
  font-weight: 600;
  letter-spacing: .5px;
  line-height: 1.2;
  white-space: nowrap;
}
.brand-sub {
  color: rgba(185, 205, 194, .42);
  font-size: 8.5px;
  letter-spacing: 1.5px;
  margin-top: 4px;
  white-space: nowrap;
}

/* ---- 菜单搜索 ---- */
.menu-search { padding: 10px 10px 6px; flex-shrink: 0; }
.search-box {
  height: 32px;
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 0 9px;
  border-radius: var(--radius-sm);
  background: rgba(255, 255, 255, .055);
  border: 1px solid transparent;
  transition: background var(--dur-fast) var(--ease), border-color var(--dur-fast) var(--ease);
}
.search-box:hover { background: rgba(255, 255, 255, .085); }
.search-box.focused {
  background: rgba(255, 255, 255, .09);
  border-color: color-mix(in srgb, var(--brand-400) 48%, transparent);
}
.search-icon { color: rgba(185, 205, 194, .55); flex-shrink: 0; }
.search-box input {
  flex: 1;
  min-width: 0;
  height: 100%;
  border: none;
  outline: none;
  background: transparent;
  color: #fff;
  font-size: 12.5px;
  font-family: inherit;
}
.search-box input::placeholder { color: rgba(185, 205, 194, .42); }
.search-clear {
  width: 18px; height: 18px;
  flex-shrink: 0;
  display: flex; align-items: center; justify-content: center;
  border: none;
  border-radius: 50%;
  background: rgba(255, 255, 255, .1);
  color: rgba(255, 255, 255, .6);
  cursor: pointer;
}
.search-clear:hover { background: rgba(255, 255, 255, .2); color: #fff; }
.search-collapsed {
  height: 32px;
  margin: 10px 8px 6px;
  flex-shrink: 0;
  display: flex; align-items: center; justify-content: center;
  border: none;
  border-radius: var(--radius-sm);
  background: rgba(255, 255, 255, .055);
  color: rgba(255, 255, 255, .62);
  cursor: pointer;
  transition: background var(--dur-fast), color var(--dur-fast);
}
.search-collapsed:hover { background: rgba(255, 255, 255, .11); color: #fff; }
.menu-empty {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 9px;
  color: rgba(185, 205, 194, .5);
  font-size: 11.5px;
  text-align: center;
  padding: 0 16px;
}
.side-menu.is-empty-search { flex: 0 0 0; min-height: 0; padding: 0; overflow: hidden; }

/* ---- 窄屏抽屉 ---- */
.drawer-mask {
  position: fixed;
  inset: 0;
  z-index: 2000;
  background: rgba(6, 14, 10, .5);
  animation: maskIn var(--dur-fast) var(--ease);
}
@keyframes maskIn { from { opacity: 0; } to { opacity: 1; } }
.aside.drawer {
  position: fixed !important;
  top: 0;
  bottom: 0;
  left: 0;
  z-index: 2001;
  width: 232px !important;
  transform: translateX(-100%);
  transition: transform var(--dur) var(--ease);
  box-shadow: 12px 0 32px rgba(0, 0, 0, .26);
}
.aside.drawer.open { transform: translateX(0); }
.drawer-close {
  position: absolute;
  right: 10px;
  top: 14px;
  width: 28px; height: 28px;
  display: flex; align-items: center; justify-content: center;
  border: none;
  border-radius: var(--radius-sm);
  background: rgba(255, 255, 255, .06);
  color: rgba(255, 255, 255, .6);
  cursor: pointer;
}
.drawer-close:hover { background: rgba(255, 255, 255, .13); color: #fff; }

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
  height: var(--d-menu-h);
  line-height: var(--d-menu-h);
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
/* 父级标题右侧留给箭头（absolute right 20px），徽标贴其左侧并留 4px 呼吸位 */
.side-menu :deep(.el-sub-menu__title) { padding-right: 40px !important; }

/* ---- 菜单徽标：展开态为数字胶囊 ---- */
.menu-badge {
  margin-left: auto;
  flex-shrink: 0;
  min-width: 17px;
  height: 16px;
  padding: 0 5px;
  border-radius: 8px;
  font-size: 10.5px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  line-height: 16px;
  letter-spacing: 0;
  background: rgba(255, 255, 255, .1);
  color: rgba(255, 255, 255, .7);
}
/* 语义只由底色承载，数字统一白色，保证在任意主题侧栏底色上都清晰 */
.menu-badge.warn {
  background: color-mix(in srgb, var(--color-warning) 34%, transparent);
  color: #fff;
}
.menu-badge.danger {
  background: color-mix(in srgb, var(--color-danger) 42%, transparent);
  color: #fff;
}

/* ---- 菜单徽标：折叠态退化为小圆点 ---- */
.menu-badge-dot {
  position: absolute;
  top: 7px;
  right: 9px;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-warning);
  box-shadow: 0 0 0 2px var(--bg-sidebar);
}
.menu-badge-dot.danger { background: var(--color-danger); }
/* 中性（如应收笔数）不用品牌色，避免和"在线状态"混淆 */
.menu-badge-dot.normal { background: rgba(255, 255, 255, .55); }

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
  height: var(--d-submenu-h);
  line-height: var(--d-submenu-h);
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
  position: relative;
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
  height: 44px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 0 16px;
  font-size: 11px;
  color: rgba(185, 205, 194, .5);
  border-top: 1px solid rgba(255, 255, 255, .06);
  background: linear-gradient(180deg, transparent, rgba(0, 0, 0, .08));
  user-select: none;
}
.aside-footer.collapsed { justify-content: center; padding: 0; }
.status { display: flex; align-items: center; gap: 7px; min-width: 0; }
.status-text { letter-spacing: .2px; white-space: nowrap; }
.ver {
  font-size: 10px;
  letter-spacing: .4px;
  color: rgba(185, 205, 194, .3);
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}
.dot {
  width: 6px; height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--brand-400);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--brand-400) 15%, transparent);
  animation: breathe 3s var(--ease) infinite;
}
@keyframes breathe {
  0%, 100% { opacity: 1; }
  50% { opacity: .5; }
}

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
/* 顶栏待办：徽标默认贴右上角压住图标，往内收 2px，小圆点不挡图标 */
.todo-btn :deep(.el-badge__content) {
  top: 6px;
  right: 12px;
  height: 16px;
  line-height: 14px;
  padding: 0 4px;
  font-size: 11px;
}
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

/* ---- 统一页头 ---- */
.page-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 14px;
}
.ph-left { min-width: 0; }
.ph-eyebrow {
  font-size: 10.5px;
  font-weight: 600;
  letter-spacing: .14em;
  color: var(--brand-600);
}
.ph-title {
  margin-top: 4px;
  font-size: 21px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -.2px;
  color: var(--text-primary);
}
.ph-desc { margin-top: 5px; font-size: 12.5px; color: var(--text-secondary); }
.ph-right { flex-shrink: 0; padding-bottom: 3px; }
.ph-date { font-size: 11.5px; color: var(--text-placeholder); font-variant-numeric: tabular-nums; }

.main { padding: 20px 8px 24px 8px; overflow-y: auto; }

/* ============ 窄屏适配 ============
   1100px 以下侧栏转抽屉（逻辑在 script 里），这里只管顶栏与页头收窄：
   面包屑保留当前页名、隐藏根级与分隔符，环境徽标与日期让位给内容。 */
@media (max-width: 900px) {
  .header { height: 56px; padding: 0 12px 0 6px; }
  .breadcrumb { font-size: 13px; }
  .breadcrumb .crumb-root,
  .breadcrumb .crumb-sep { display: none; }
  .env-badge,
  .divider-v { display: none; }
  .main { padding: 14px 8px 20px; }
  .page-header { align-items: flex-start; margin-bottom: 12px; gap: 10px; }
  .ph-title { font-size: 19px; }
  .ph-date { display: none; }
}
@media (max-width: 640px) {
  .header { padding: 0 10px 0 2px; }
  .user-name,
  .user-caret { display: none; }
  .user-chip { padding: 4px; }
  .ph-title { font-size: 18px; }
  .ph-eyebrow { font-size: 10px; letter-spacing: .12em; }
}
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
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 9px 16px;
  border-top: 1px solid var(--border-color-light);
  font-size: var(--text-xs);
  color: var(--text-placeholder);
}
.pref-reset {
  border: none;
  background: none;
  padding: 3px 6px;
  margin-right: -6px;
  border-radius: 4px;
  font-size: var(--text-xs);
  color: var(--text-secondary);
  cursor: pointer;
  transition: color var(--dur-fast), background var(--dur-fast);
}
.pref-reset:hover { color: var(--brand-600); background: var(--brand-50); }

/* ---- 偏好分段控件（密度 / 圆角） ---- */
.pref-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 16px 11px;
  border-top: 1px solid var(--border-color-light);
}
.pref-label {
  width: 26px;
  flex-shrink: 0;
  font-size: 11.5px;
  letter-spacing: .05em;
  color: var(--text-secondary);
}
.pref-seg {
  flex: 1;
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 3px;
  padding: 3px;
  border-radius: calc(var(--radius-sm) + 1px);
  background: var(--bg-muted);
}
.pref-seg-btn {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 5px 0 4px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  transition: background var(--dur-fast), color var(--dur-fast), border-color var(--dur-fast);
}
.pref-seg-btn:hover { color: var(--text-primary); background: color-mix(in srgb, var(--bg-surface) 65%, transparent); }
.pref-seg-btn.active {
  background: var(--bg-surface);
  border-color: var(--brand-500);
  color: var(--brand-600);
  box-shadow: var(--shadow-xs);
}
.seg-name { font-size: 10.5px; line-height: 1.1; }
/* 密度预览：三条横线，行距即密度 */
.seg-preview.den { display: flex; flex-direction: column; gap: 2px; height: 19px; justify-content: center; }
.seg-preview.den i {
  display: block;
  width: 15px;
  height: 2px;
  border-radius: 1px;
  background: currentColor;
  opacity: .5;
}
/* 三档用行距区分：1.5 / 3.5 / 5.5，肉眼可辨 */
.seg-preview.den.compact { gap: 1.5px; }
.seg-preview.den.loose { gap: 5.5px; }
/* 圆角预览：方形描边，圆角即档位 */
.seg-preview.rad {
  width: 15px;
  height: 15px;
  border: 1.5px solid currentColor;
  opacity: .75;
}
.seg-preview.rad.sharp { border-radius: 1px; }
.seg-preview.rad.standard { border-radius: 3.5px; }
.seg-preview.rad.round { border-radius: 6px; }
/* 修改密码弹窗：提示行 */
.pwd-dialog .pwd-hint {
  margin: -2px 0 4px 84px;
  font-size: 12px;
  color: var(--text-secondary, #909399);
}
@media (max-width: 640px) {
  .pwd-dialog .pwd-hint { margin-left: 0; }
}
</style>
