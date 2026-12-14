<template>
  <div v-loading="loading">
    <el-row :gutter="16">
      <el-col :span="6" v-for="card in cards" :key="card.title">
        <el-card class="stat-card" shadow="hover">
          <div class="stat-icon" :style="{ background: card.color }">
            <el-icon :size="22"><component :is="card.icon" /></el-icon>
          </div>
          <div class="stat-label">{{ card.title }}</div>
          <div class="stat-value">{{ card.value }}</div>
          <div class="stat-desc">{{ card.desc }}</div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="16" style="margin-top:16px">
      <el-col :span="14">
        <el-card shadow="never">
          <template #header>
            <div class="card-header">
              <span>最近销售订单</span>
              <el-button link type="primary" @click="$router.push('/sales/orders')">查看全部 →</el-button>
            </div>
          </template>
          <el-table :data="recentSales" size="small" border>
            <el-table-column prop="docNo" label="单号" width="150" />
            <el-table-column prop="orderDate" label="日期" width="120" />
            <el-table-column label="金额" align="right">
              <template #default="{ row }">¥ {{ money(row.totalAmount) }}</template>
            </el-table-column>
            <el-table-column label="状态" width="100" align="center">
              <template #default="{ row }">
                <el-tag :type="statusTag(row.status)" size="small">{{ statusText(row.status) }}</el-tag>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-if="!recentSales.length" description="暂无销售订单" :image-size="60" />
        </el-card>
      </el-col>
      <el-col :span="10">
        <el-card shadow="never">
          <template #header><span>经营概览</span></template>
          <div class="overview">
            <div class="ov-row"><span>营业收入</span><b>¥ {{ money(profit.revenue) }}</b></div>
            <div class="ov-row"><span>营业成本</span><b>¥ {{ money(profit.cost) }}</b></div>
            <div class="ov-row"><span>毛利润</span><b class="profit">¥ {{ money(profit.grossProfit) }}</b></div>
            <div class="ov-row"><span>毛利率</span><b>{{ Number(profit.margin || 0).toFixed(1) }}%</b></div>
            <el-divider />
            <div class="ov-row"><span>库存 SKU</span><b>{{ stockSku }}</b></div>
            <div class="ov-row"><span>库存总量</span><b>{{ stockQty }}</b></div>
            <div class="ov-row"><span>客户 / 供应商</span><b>{{ customers }} / {{ suppliers }}</b></div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card class="welcome-card" style="margin-top:16px" shadow="never">
      <template #header><span>欢迎使用易宸 ERP</span></template>
      <p>采购、销售、库存、财务、经营分析等核心模块已接入真实数据。使用左侧菜单进入各功能，或直接访问接口文档：</p>
      <p><code>http://localhost:18080/doc.html</code></p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, computed } from 'vue'
import { Money, TrendCharts, WarningFilled, Wallet } from '@element-plus/icons-vue'
import { listSalesOrders } from '@/api/sales'
import { listStocks, listWarnings } from '@/api/inventory'
import { listReceivables, profitReport } from '@/api/finance'
import { customerApi, supplierApi } from '@/api/base'

const loading = ref(true)
const recentSales = ref<any[]>([])
const profit = ref<any>({ revenue: 0, cost: 0, grossProfit: 0, margin: 0 })
const warningCount = ref(0)
const receivableTotal = ref(0)
const pendingCount = ref(0)
const stockSku = ref(0)
const stockQty = ref(0)
const customers = ref(0)
const suppliers = ref(0)

const money = (v: any) => Number(v || 0).toFixed(2)
const statusText = (s: string) => ({ DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已审批', POSTED: '已过账', VOID: '已作废', CLOSED: '已关闭' }[s] || s)
const statusTag = (s: string) => ({ APPROVED: 'success', POSTED: 'success', DRAFT: 'info', SUBMITTED: 'warning', VOID: 'danger', CLOSED: 'info' }[s] || 'info')

// 每个请求独立兜底，任一接口失败不影响整页
const safe = async (fn: () => Promise<any>, fallback: any): Promise<any> => {
  try { return await fn() } catch { return fallback }
}

const cards = computed(() => [
  { title: '销售收入', value: '¥ ' + money(profit.value.revenue), desc: '累计营业收入', icon: TrendCharts, color: '#e8f3ff' },
  { title: '待审批单据', value: String(pendingCount.value), desc: '草稿 / 待提交', icon: Money, color: '#fff4e5' },
  { title: '库存预警', value: String(warningCount.value), desc: '低于安全库存', icon: WarningFilled, color: '#fef0f0' },
  { title: '应收余额', value: '¥ ' + money(receivableTotal.value), desc: '未核销金额', icon: Wallet, color: '#f0f9eb' }
])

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

  // 统计各业务模块草稿/待审批单据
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
.stat-card { text-align: center; position: relative; padding-top: 8px; }
.stat-icon { width: 44px; height: 44px; border-radius: 12px; display: inline-flex; align-items: center; justify-content: center; color: #409eff; margin-bottom: 6px; }
.stat-label { color: #909399; font-size: 13px; }
.stat-value { font-size: 26px; font-weight: 600; margin: 6px 0; color: #303133; }
.stat-desc { color: #c0c4cc; font-size: 12px; }
.card-header { display: flex; justify-content: space-between; align-items: center; }
.overview .ov-row { display: flex; justify-content: space-between; padding: 7px 2px; font-size: 14px; color: #606266; }
.overview .ov-row b { color: #303133; }
.overview .ov-row b.profit { color: #d46b08; }
.welcome-card p { color: #606266; line-height: 1.8; margin: 4px 0; }
code { background: #f5f7fa; padding: 2px 6px; border-radius: 4px; }
</style>
