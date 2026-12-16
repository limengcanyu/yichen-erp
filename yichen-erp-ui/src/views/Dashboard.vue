<template>
  <div class="dashboard">
    <!-- 问候条 -->
    <div class="greeting">
      <div>
        <h1 class="greet-title">{{ greeting }}，{{ userStore.realName || '管理员' }}</h1>
        <p class="greet-desc">{{ today }} · 这是今天的经营概览</p>
      </div>
      <div class="greet-badge">
        <el-icon :size="15"><Sunny /></el-icon>
        数据实时更新
      </div>
    </div>

    <!-- 统计卡片 -->
    <el-row :gutter="16">
      <el-col :xs="12" :sm="12" :md="6" v-for="card in cards" :key="card.title">
        <div class="stat-card hover-lift" :style="{ '--accent': card.accent, '--accent-soft': card.soft }">
          <div class="stat-top">
            <div class="stat-icon"><el-icon :size="20"><component :is="card.icon" /></el-icon></div>
            <span v-if="!loading" class="stat-trend" :class="card.trendType">{{ card.trend }}</span>
            <span v-else class="dash-skel skel-pill"></span>
          </div>
          <template v-if="loading">
            <div class="dash-skel skel-value"></div>
            <div class="dash-skel skel-label"></div>
            <div class="dash-skel skel-desc"></div>
          </template>
          <template v-else>
            <div class="stat-value">{{ card.value }}</div>
            <div class="stat-label">{{ card.title }}</div>
            <div class="stat-desc">{{ card.desc }}</div>
          </template>
        </div>
      </el-col>
    </el-row>

    <el-row :gutter="16" class="section-row">
      <!-- 最近销售订单 -->
      <el-col :xs="24" :md="15">
        <div class="panel">
          <div class="panel-head">
            <div class="panel-title"><span class="title-mark"></span>最近销售订单</div>
            <el-button link type="primary" @click="$router.push('/sales/orders')">查看全部 →</el-button>
          </div>
          <el-table :data="recentSales" :size="narrow ? 'small' : 'large'" border class="order-table">
            <el-table-column prop="docNo" label="单号" min-width="150">
              <template #default="{ row }"><span class="mono doc-no">{{ row.docNo }}</span></template>
            </el-table-column>
            <el-table-column v-if="!narrow" prop="orderDate" label="日期" width="120" />
            <el-table-column label="金额" align="right" min-width="120">
              <template #default="{ row }"><span class="amount">¥ {{ money(row.totalAmount) }}</span></template>
            </el-table-column>
            <el-table-column label="状态" width="100" align="center">
              <template #default="{ row }">
                <el-tag :type="statusTag(row.status)" size="small" effect="light">{{ statusText(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <template #empty>
              <TableSkeleton v-if="loading" :rows="5" :cols="narrow ? 3 : 4" />
              <span v-else>暂无数据</span>
            </template>
          </el-table>
          <el-empty v-if="!loading && !recentSales.length" description="暂无销售订单" :image-size="64" />
        </div>
      </el-col>

      <!-- 经营概览 -->
      <el-col :xs="24" :md="9">
        <div class="panel">
          <div class="panel-head">
            <div class="panel-title"><span class="title-mark"></span>经营概览</div>
            <el-tag size="small" type="info" effect="plain">累计</el-tag>
          </div>
          <div v-if="loading" class="overview overview-skel">
            <div v-for="i in 3" :key="'ov' + i" class="ov-row">
              <span class="dash-skel skel-ov-label"></span>
              <span class="dash-skel skel-ov-val"></span>
            </div>
            <div class="margin-block">
              <div class="margin-head">
                <span class="dash-skel skel-ov-label"></span>
                <span class="dash-skel skel-ov-pct"></span>
              </div>
              <div class="dash-skel skel-ov-track"></div>
            </div>
            <el-divider class="ov-divider" />
            <div v-for="i in 3" :key="'ov2' + i" class="ov-row">
              <span class="dash-skel skel-ov-label"></span>
              <span class="dash-skel skel-ov-val short"></span>
            </div>
          </div>
          <div v-else class="overview">
            <div class="ov-row"><span>营业收入</span><b class="mono">¥ {{ money(profit.revenue) }}</b></div>
            <div class="ov-row"><span>营业成本</span><b class="mono">¥ {{ money(profit.cost) }}</b></div>
            <div class="ov-row"><span>毛利润</span><b class="mono profit">¥ {{ money(profit.grossProfit) }}</b></div>
            <div class="margin-block">
              <div class="margin-head"><span>毛利率</span><b class="mono">{{ Number(profit.margin || 0).toFixed(1) }}%</b></div>
              <div class="margin-track"><div class="margin-fill" :style="{ width: marginWidth }"></div></div>
            </div>
            <el-divider class="ov-divider" />
            <div class="ov-row"><span>库存 SKU</span><b>{{ stockSku }}</b></div>
            <div class="ov-row"><span>库存总量</span><b class="mono">{{ stockQty }}</b></div>
            <div class="ov-row"><span>客户 / 供应商</span><b>{{ customers }} / {{ suppliers }}</b></div>
          </div>
        </div>
      </el-col>
    </el-row>


    <!-- 采购到货提醒：直接吃 M12-D 的 delivery-alerts，口径只有一处实现 -->
    <div class="panel delivery-panel">
      <div class="panel-head">
        <div class="panel-title">
          <span class="title-mark"></span>采购到货提醒
          <template v-if="!loading">
            <el-tag v-if="overdueLines" type="danger" size="small" effect="light" class="dl-tag">逾期 {{ overdueLines }} 行</el-tag>
            <el-tag v-if="dueSoonLines" type="warning" size="small" effect="light" class="dl-tag">{{ dueSoonLines }} 行 7 日内到期</el-tag>
          </template>
        </div>
        <el-button link type="primary" @click="$router.push('/purchase/orders?deliveryStatus=OVERDUE')">查看全部 →</el-button>
      </div>
      <el-table :data="deliveryAlerts" :size="narrow ? 'small' : 'large'" border class="order-table">
        <el-table-column label="单号" min-width="150">
          <template #default="{ row }">
            <el-button link type="primary" class="mono doc-no" @click="$router.push('/purchase/orders?keyword=' + row.orderNo)">
              {{ row.orderNo }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column v-if="!narrow" prop="supplierName" label="供应商" min-width="130" show-overflow-tooltip />
        <el-table-column label="物料" min-width="150">
          <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column label="未收" width="100" align="right">
          <template #default="{ row }"><span class="mono">{{ qty(row.openQty) }}</span></template>
        </el-table-column>
        <el-table-column prop="deliveryDate" label="交期" width="120" />
        <el-table-column label="提醒" width="120" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.alertStatus === 'OVERDUE'" type="danger" size="small" effect="light">逾期 {{ row.daysDiff }} 天</el-tag>
            <el-tag v-else type="warning" size="small" effect="light">{{ -row.daysDiff }} 天后到期</el-tag>
          </template>
        </el-table-column>
        <template #empty>
          <TableSkeleton v-if="loading" :rows="3" :cols="narrow ? 3 : 6" />
          <span v-else class="dl-empty">近期没有到货提醒</span>
        </template>
      </el-table>
    </div>

    <!-- 快捷入口 -->
    <div class="quick-panel">
      <div class="panel-head"><div class="panel-title"><span class="title-mark"></span>快捷入口</div></div>
      <div class="quick-grid">
        <div v-for="q in quickLinks" :key="q.path" class="quick-item hover-lift" @click="$router.push(q.path)">
          <div class="quick-icon" :style="{ color: q.color, background: q.soft }"><el-icon :size="20"><component :is="q.icon" /></el-icon></div>
          <span>{{ q.title }}</span>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, onUnmounted, computed } from 'vue'
import {
  TrendCharts, Money, WarningFilled, Wallet, Sunny,
  ShoppingCart, Box, Sell, Document, DataAnalysis
} from '@element-plus/icons-vue'
import { listSalesOrders } from '@/api/sales'
import { listStocks, listWarnings } from '@/api/inventory'
import { listReceivables, profitReport } from '@/api/finance'
import { customerApi, supplierApi } from '@/api/base'
import { listDeliveryAlerts } from '@/api/purchase'
import { useUserStore } from '@/store/user'
import { money } from '@/utils/format'

const userStore = useUserStore()
const loading = ref(true)
/* 窄屏下订单表放不下四列，日期列让位，避免横向滚动遮住金额 */
const narrow = ref(false)
const mq = window.matchMedia('(max-width: 640px)')
const syncNarrow = () => { narrow.value = mq.matches }
syncNarrow()
mq.addEventListener('change', syncNarrow)
onUnmounted(() => mq.removeEventListener('change', syncNarrow))
const recentSales = ref<any[]>([])
const deliveryAlerts = ref<any[]>([])
const overdueLines = ref(0)
const dueSoonLines = ref(0)
const qty = (v: any) => Number(v || 0).toLocaleString('zh-CN', { maximumFractionDigits: 4 })
const profit = ref<any>({ revenue: 0, cost: 0, grossProfit: 0, margin: 0 })
const warningCount = ref(0)
const receivableTotal = ref(0)
const pendingCount = ref(0)
const stockSku = ref(0)
const stockQty = ref(0)
const customers = ref(0)
const suppliers = ref(0)

const now = new Date()
const weekdays = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']
const today = `${now.getFullYear()}年${now.getMonth() + 1}月${now.getDate()}日 ${weekdays[now.getDay()]}`
const hour = now.getHours()
const greeting = hour < 6 ? '夜深了' : hour < 11 ? '早上好' : hour < 14 ? '中午好' : hour < 18 ? '下午好' : '晚上好'

const statusText = (s: string) => ({ DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已审批', POSTED: '已过账', VOID: '已作废', CLOSED: '已关闭' }[s] || s)
const statusTag = (s: string) => ({ APPROVED: 'success', POSTED: 'success', DRAFT: 'info', SUBMITTED: 'warning', VOID: 'danger', CLOSED: 'info' }[s] || 'info')
const marginWidth = computed(() => `${Math.max(0, Math.min(100, Number(profit.value.margin || 0)))}%`)

const safe = async (fn: () => Promise<any>, fallback: any): Promise<any> => {
  try { return await fn() } catch { return fallback }
}

// 图标底色/主色统一引用 CSS 变量，随主题自动换肤
const cards = computed(() => [
  { title: '销售收入', value: '¥ ' + money(profit.value.revenue), desc: '累计营业收入', icon: TrendCharts, accent: 'var(--brand-500)', soft: 'var(--brand-50)', trend: '实时', trendType: 'neutral' },
  { title: '待审批单据', value: String(pendingCount.value), desc: '草稿 / 待提交', icon: Money, accent: 'var(--color-warning)', soft: 'var(--warning-surface)', trend: '待处理', trendType: 'warn' },
  { title: '库存预警', value: String(warningCount.value), desc: '低于安全库存', icon: WarningFilled, accent: 'var(--color-danger)', soft: 'var(--danger-surface)', trend: warningCount.value ? '需关注' : '正常', trendType: warningCount.value ? 'danger' : 'neutral' },
  { title: '应收余额', value: '¥ ' + money(receivableTotal.value), desc: '未核销金额', icon: Wallet, accent: 'var(--color-info)', soft: 'var(--info-surface)', trend: '未结清', trendType: 'neutral' }
])

const quickLinks = [
  { path: '/purchase/orders', title: '采购订单', icon: ShoppingCart, color: 'var(--brand-500)', soft: 'var(--brand-50)' },
  { path: '/inventory/stocks', title: '库存台账', icon: Box, color: 'var(--color-warning)', soft: 'var(--warning-surface)' },
  { path: '/sales/orders', title: '销售订单', icon: Sell, color: 'var(--color-info)', soft: 'var(--info-surface)' },
  { path: '/finance/vouchers', title: '财务凭证', icon: Document, color: 'var(--brand-400)', soft: 'var(--brand-50)' },
  { path: '/report/analysis', title: '经营分析', icon: DataAnalysis, color: 'var(--brand-600)', soft: 'var(--brand-100)' }
]

onMounted(async () => {
  const emptyPage = { records: [], total: 0 }
  const [salesRes, warningRes, recRes, profitRes, stockRes, custRes, suppRes] = await Promise.all([
    safe(() => listSalesOrders({ pageNum: 1, pageSize: 5 }), emptyPage),
    safe(() => listWarnings({ pageNum: 1, pageSize: 1 }), emptyPage),
    safe(() => listReceivables({ pageNum: 1, pageSize: 1 }), emptyPage),
    safe(() => profitReport({}), { revenue: 0, cost: 0, grossProfit: 0, margin: 0 }),
    safe(() => listStocks({ pageNum: 1, pageSize: 100 }), emptyPage),
    safe(() => customerApi.list({ pageNum: 1, pageSize: 1 }), emptyPage),
    safe(() => supplierApi.list({ pageNum: 1, pageSize: 1 }), emptyPage)
  ])

  recentSales.value = (salesRes as any).records || []
  warningCount.value = Number((warningRes as any).total || 0)
  receivableTotal.value = Number((recRes as any).total || 0)
  profit.value = profitRes as any
  customers.value = Number((custRes as any).total || 0)
  suppliers.value = Number((suppRes as any).total || 0)

  const stocks = (stockRes as any).records || []
  stockSku.value = stocks.length
  stockQty.value = stocks.reduce((sum: number, r: any) => sum + Number(r.quantity || 0), 0)

  // 到货提醒独立降级：接口挂了不拖垮工作台其余部分
  const alerts = (await safe(() => listDeliveryAlerts(7), [])) as any[]
  deliveryAlerts.value = alerts.slice(0, 6)
  overdueLines.value = alerts.filter(a => a.alertStatus === 'OVERDUE').length
  dueSoonLines.value = alerts.filter(a => a.alertStatus === 'DUE_SOON').length

  const [po, ro, ic, it] = await Promise.all([
    safe(() => import('@/api/purchase').then(m => m.listOrders({ pageNum: 1, pageSize: 100 })), emptyPage),
    safe(() => listSalesOrders({ pageNum: 1, pageSize: 100 }), emptyPage),
    safe(() => import('@/api/inventory').then(m => m.listChecks({ pageNum: 1, pageSize: 100 })), emptyPage),
    safe(() => import('@/api/inventory').then(m => m.listTransfers({ pageNum: 1, pageSize: 100 })), emptyPage)
  ])
  const isPending = (s: string) => s === 'DRAFT' || s === 'SUBMITTED'
  pendingCount.value =
    ((po as any).records || []).filter((r: any) => isPending(r.status)).length +
    ((ro as any).records || []).filter((r: any) => isPending(r.status)).length +
    ((ic as any).records || []).filter((r: any) => isPending(r.status)).length +
    ((it as any).records || []).filter((r: any) => isPending(r.status)).length

  loading.value = false
})
</script>

<style scoped>
.dashboard { max-width: 1500px; }

/* 采购到货提醒 */
.delivery-panel { margin-top: var(--space-4); }
.dl-tag { margin-left: 8px; }
.dl-empty { color: var(--text-secondary); font-size: 13px; }

/* 问候条 */
.greeting { display: flex; align-items: center; justify-content: space-between; margin-bottom: var(--space-6); }
.greet-title { font-size: 24px; font-weight: 600; color: var(--ink-900); }
.greet-desc { font-size: 13px; color: var(--text-secondary); margin-top: 6px; }
.greet-badge {
  display: flex; align-items: center; gap: 7px;
  font-size: 12px; color: var(--brand-600);
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
  padding: 7px 14px;
  border-radius: var(--radius-pill);
}

/* 统计卡片 */
.stat-card {
  background: var(--bg-surface);
  border: 1px solid var(--border-color-light);
  border-radius: var(--radius-lg);
  padding: 20px 22px;
}
.stat-top { display: flex; align-items: flex-start; justify-content: space-between; margin-bottom: 14px; }
.stat-icon {
  width: 42px; height: 42px;
  border-radius: var(--radius-md);
  background: var(--accent-soft);
  color: var(--accent);
  display: flex; align-items: center; justify-content: center;
}
.stat-trend { font-size: 11px; padding: 3px 8px; border-radius: var(--radius-pill); font-weight: 500; }
.stat-trend.neutral { color: var(--text-secondary); background: var(--bg-muted); }
.stat-trend.warn { color: var(--color-warning); background: var(--warning-surface); }
.stat-trend.danger { color: var(--color-danger); background: var(--danger-surface); }
.stat-value { font-size: 28px; font-weight: 600; color: var(--ink-900); line-height: 1.2; font-variant-numeric: tabular-nums; }
.stat-label { font-size: 13px; font-weight: 500; color: var(--ink-700); margin-top: 8px; }
.stat-desc { font-size: 12px; color: var(--text-placeholder); margin-top: 3px; }

/* 面板 */
.section-row { margin-top: 16px; }
.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border-color-light);
  border-radius: var(--radius-lg);
  padding: 20px 22px;
  height: 100%;
}
.panel-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 18px; }
.panel-title { display: flex; align-items: center; gap: 9px; font-size: 15px; font-weight: 600; color: var(--ink-900); }
.title-mark { width: 3px; height: 15px; border-radius: 2px; background: var(--brand-500); }
.doc-no { color: var(--ink-700); font-size: 13px; }
.amount { font-weight: 600; color: var(--ink-900); font-variant-numeric: tabular-nums; }
.order-table :deep(.el-table__header th) { background: var(--bg-muted); color: var(--ink-700); font-weight: 500; }

/* 经营概览 */
.overview .ov-row { display: flex; justify-content: space-between; align-items: center; padding: 8px 0; font-size: 13px; color: var(--text-regular); }
.overview .ov-row b { color: var(--ink-900); font-size: 14px; }
.overview .ov-row b.profit { color: var(--brand-600); }
.margin-block { padding: 12px 0 4px; }
.margin-head { display: flex; justify-content: space-between; font-size: 13px; color: var(--text-regular); margin-bottom: 8px; }
.margin-head b { color: var(--brand-600); font-size: 14px; }
.margin-track { height: 7px; background: var(--bg-muted); border-radius: var(--radius-pill); overflow: hidden; }
.margin-fill { height: 100%; background: linear-gradient(90deg, var(--brand-400), var(--brand-600)); border-radius: var(--radius-pill); transition: width var(--dur-slow) var(--ease); }
.ov-divider { margin: 12px 0; }

/* 快捷入口 */
.quick-panel {
  margin-top: 16px;
  background: var(--bg-surface);
  border: 1px solid var(--border-color-light);
  border-radius: var(--radius-lg);
  padding: 20px 22px;
}
.quick-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 14px; }

/* ---------- 窄屏：卡片降级、面板通栏、留白收紧 ---------- */
@media (max-width: 1100px) {
  .quick-grid { grid-template-columns: repeat(3, 1fr); }
}
/* md 断点以下是单列堆叠，需要补上列间距 */
@media (max-width: 991px) {
  .section-row .el-col + .el-col .panel { margin-top: 14px; }
}
@media (max-width: 900px) {
  .greet-title { font-size: 21px; }
  .greeting { margin-bottom: 18px; }
  .stat-card { padding: 16px 16px 18px; }
  .stat-value { font-size: 24px; }
  .panel { padding: 16px 16px 18px; }
}
@media (max-width: 640px) {
  .greet-title { font-size: 19px; }
  .greet-badge { display: none; }
  .stat-value { font-size: 22px; }
  .stat-label { margin-top: 6px; }
  .stat-desc { display: none; }
  .quick-grid { grid-template-columns: repeat(2, 1fr); gap: 10px; }
}

/* 首屏骨架屏：与真实卡片/概览同尺寸，数据回来后不跳动 */
.dash-skel {
  display: block;
  border-radius: var(--radius-sm);
  background: linear-gradient(
    90deg,
    var(--bg-muted) 25%,
    color-mix(in srgb, var(--ink-400) 38%, var(--bg-muted)) 37%,
    var(--bg-muted) 63%
  );
  background-size: 400% 100%;
  animation: dash-skel-shimmer 1.4s ease-in-out infinite;
}
@keyframes dash-skel-shimmer {
  0% { background-position: 100% 50%; }
  100% { background-position: 0 50%; }
}
@media (prefers-reduced-motion: reduce) {
  .dash-skel { animation: none; }
}
.skel-pill { width: 46px; height: 18px; border-radius: var(--radius-pill); }
.skel-value { width: 58%; height: 32px; margin: 3px 0 2px; }
.skel-label { width: 42%; height: 15px; margin-top: 10px; }
.skel-desc { width: 56%; height: 11px; margin-top: 11px; }
.overview-skel .ov-row { height: 36px; }
.skel-ov-label { width: 72px; height: 12px; }
.skel-ov-val { width: 112px; height: 14px; }
.skel-ov-val.short { width: 84px; }
.skel-ov-pct { width: 48px; height: 14px; }
.skel-ov-track { height: 7px; width: 100%; border-radius: var(--radius-pill); }
.quick-item {
  display: flex; flex-direction: column; align-items: center; gap: 10px;
  padding: 18px 8px;
  border: 1px solid var(--border-color-light);
  border-radius: var(--radius-md);
  cursor: pointer;
  font-size: 13px; font-weight: 500; color: var(--ink-700);
  background: var(--bg-surface);
}
.quick-icon { width: 44px; height: 44px; border-radius: 12px; display: flex; align-items: center; justify-content: center; }
</style>
