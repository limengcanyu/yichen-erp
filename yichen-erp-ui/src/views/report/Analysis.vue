<template>
  <el-card>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <!-- 账龄分析 -->
      <el-tab-pane label="应收应付账龄" name="aging">
        <div class="toolbar">
          <el-radio-group v-model="agingType" @change="loadAging">
            <el-radio-button value="AR">应收账龄</el-radio-button>
            <el-radio-button value="AP">应付账龄</el-radio-button>
          </el-radio-group>
          <span class="spacer" />
          <span class="field-label">截止日期</span>
          <el-date-picker v-model="agingAsOf" type="date" value-format="YYYY-MM-DD"
            style="width: 150px; margin-right: 12px" @change="loadAging" />
          <el-button @click="loadAging">刷新</el-button>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="6"><el-card shadow="never"><div class="label">未结总额</div><div class="value">¥ {{ money(aging.total) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">未到期</div><div class="value ok">¥ {{ money(aging.notDue) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">已逾期</div><div class="value danger">¥ {{ money(overdueTotal) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">未结单据</div><div class="value">{{ aging.invoiceCount || 0 }} 张</div></el-card></el-col>
        </el-row>

        <el-table :data="aging.rows" v-loading="agingLoading" border show-summary
          :summary-method="agingSummary" class="report-table">
          <el-table-column prop="partnerName" label="往来单位" min-width="180" fixed />
          <el-table-column label="未结总额" width="130" align="right">
            <template #default="{ row }">¥ {{ money(row.total) }}</template>
          </el-table-column>
          <el-table-column label="未到期" width="120" align="right">
            <template #default="{ row }">{{ money(row.notDue) }}</template>
          </el-table-column>
          <el-table-column label="逾期 1-30 天" width="135" align="right">
            <template #default="{ row }">{{ money(row.d1To30) }}</template>
          </el-table-column>
          <el-table-column label="31-60 天" width="120" align="right">
            <template #default="{ row }">{{ money(row.d31To60) }}</template>
          </el-table-column>
          <el-table-column label="61-90 天" width="120" align="right">
            <template #default="{ row }">{{ money(row.d61To90) }}</template>
          </el-table-column>
          <el-table-column label="90 天以上" width="125" align="right">
            <template #default="{ row }"><span class="danger">{{ money(row.over90) }}</span></template>
          </el-table-column>
          <el-table-column prop="invoiceCount" label="单据数" width="90" align="center" />
          <template #empty>
            <TableSkeleton v-if="agingLoading" />
            <span v-else>暂无数据</span>
          </template>
        </el-table>
        <div class="note">账龄 = 截止日 − 到期日。到期日由账期决定（出库/入库日 + 账期天数，订单可覆盖往来方默认）；<b>0 天账期即现结</b>，到期日就是业务日。数据来自未结清应收/应付（未结金额 = 金额 − 已核销）。</div>
      </el-tab-pane>

      <!-- 采购价格趋势 -->
      <el-tab-pane label="采购价格趋势" name="price">
        <div class="toolbar">
          <el-select v-model="materialId" filterable placeholder="选择物料" style="width: 260px; margin-right: 12px"
            @change="loadPrice">
            <el-option v-for="m in materials" :key="m.id" :value="m.id!"
              :label="`${m.code} / ${m.name}`" />
          </el-select>
          <el-date-picker v-model="priceRange" type="daterange" value-format="YYYY-MM-DD"
            start-placeholder="开始日期" end-placeholder="结束日期" style="width: 260px; margin-right: 12px" />
          <el-button @click="loadPrice">查询</el-button>
          <el-button @click="resetPriceRange">近 6 个月</el-button>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="6"><el-card shadow="never"><div class="label">加权平均价</div><div class="value">¥ {{ price(priceData.avgPrice) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">采购数量</div><div class="value">{{ money(priceData.totalQuantity) }} {{ priceData.unit || '' }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">采购金额</div><div class="value">¥ {{ money(priceData.totalAmount) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">数据月份</div><div class="value">{{ priceData.points?.length || 0 }} 个月</div></el-card></el-col>
        </el-row>

        <div v-if="priceData.points?.length" class="chart-wrap">
          <div class="chart-title">
            {{ priceData.materialCode }} · {{ priceData.materialName }} 月度采购均价
            <span class="legend"><i class="dot avg" />均价 <i class="dot high" />最高价 <i class="dot low" />最低价</span>
          </div>
          <svg viewBox="0 0 780 270" class="chart" role="img">
            <line v-for="g in gridLines" :key="g.y" x1="55" :y1="g.y" x2="755" :y2="g.y" class="grid" />
            <text v-for="g in gridLines" :key="`t${g.y}`" x="48" :y="g.y + 4" text-anchor="end" class="axis">
              {{ g.label }}
            </text>
            <polyline :points="priceLine('maxPrice')" class="line high" />
            <polyline :points="priceLine('minPrice')" class="line low" />
            <polyline :points="priceLine('avgPrice')" class="line avg" />
            <g v-for="(p, i) in priceData.points" :key="p.month">
              <circle :cx="xAt(i)" :cy="yAt(p.avgPrice)" r="4" class="dot-avg">
                <title>{{ p.month }} 均价 ¥{{ price(p.avgPrice) }}</title>
              </circle>
              <text :x="xAt(i)" y="255" text-anchor="middle" class="axis">{{ p.month }}</text>
            </g>
          </svg>
        </div>
        <el-empty v-else description="所选区间暂无已审核采购入库数据" />
        <div class="note">按采购入库单的入库日期归集到月份；均价 = 当月入库金额 / 入库数量（加权平均）。</div>
      </el-tab-pane>

      <!-- 库存周转 -->
      <el-tab-pane label="库存周转" name="turnover">
        <div class="toolbar">
          <el-date-picker v-model="turnoverRange" type="daterange" value-format="YYYY-MM-DD"
            start-placeholder="开始日期" end-placeholder="结束日期" style="width: 260px; margin-right: 12px" />
          <el-button @click="loadTurnover">查询</el-button>
          <el-button @click="resetTurnoverRange">近 90 天</el-button>
          <span class="hint">周转率 = 期间销售出库成本 / 期间平均库存金额（日结快照均值）</span>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="6"><el-card shadow="never"><div class="label">期间出库成本</div><div class="value">¥ {{ money(turnover.totalOutboundCost) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">平均库存金额</div><div class="value">¥ {{ money(turnover.totalAvgStockValue) }}</div><div class="sub">期末 ¥ {{ money(turnover.totalStockValue) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">物料数</div><div class="value">{{ turnover.materialCount || 0 }}</div><div class="sub">{{ turnover.snapshotMaterialCount || 0 }} 个有日结快照</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">慢周转物料</div><div class="value warn">{{ turnover.slowMovingCount || 0 }}</div></el-card></el-col>
        </el-row>

        <el-table :data="turnover.rows" v-loading="turnoverLoading" border class="report-table">
          <el-table-column prop="materialCode" label="物料编码" width="140" />
          <el-table-column prop="materialName" label="物料名称" min-width="170" />
          <el-table-column label="期间出库数量" width="130" align="right">
            <template #default="{ row }">{{ money(row.outboundQty) }}</template>
          </el-table-column>
          <el-table-column label="出库成本" width="130" align="right">
            <template #default="{ row }">¥ {{ money(row.outboundCost) }}</template>
          </el-table-column>
          <el-table-column label="当前库存" width="120" align="right">
            <template #default="{ row }">{{ money(row.stockQty) }} {{ row.unit || '' }}</template>
          </el-table-column>
          <el-table-column label="平均库存金额" width="140" align="right">
            <template #default="{ row }">
              <span>¥ {{ money(row.avgStockValue) }}</span>
              <el-tag v-if="!row.snapshotBased" size="small" type="warning" class="approx-tag" title="区间内无日结快照，回退为当前库存近似">近似</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="周转率" width="110" align="right">
            <template #default="{ row }">{{ row.turnoverRate == null ? '-' : $qty(row.turnoverRate) }}</template>
          </el-table-column>
          <el-table-column label="周转天数" width="110" align="right">
            <template #default="{ row }">
              <span :class="{ warn: row.turnoverDays == null && Number(row.stockValue) > 0 }">
                {{ row.turnoverDays == null ? '—' : Number(row.turnoverDays).toFixed(1) }}
              </span>
            </template>
          </el-table-column>
          <template #empty>
            <TableSkeleton v-if="turnoverLoading" />
            <span v-else>暂无数据</span>
          </template>
        </el-table>
        <div class="note">
          平均库存金额取区间内各日结快照均值（非变动日沿用前一日结存），比用期末库存更贴近真实周转；
          标记「近似」的物料区间内无快照，已回退为期末库存口径。无出库但有库存的物料周转率记为 0，用于识别呆滞库存。
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { materialApi, type BaseData } from '@/api/base'
import { money, price } from '@/utils/format'
import {
  agingReport, purchasePriceReport, turnoverReport,
  type AgingResponse, type PriceTrendResponse, type TurnoverResponse
} from '@/api/report'

const activeTab = ref('aging')
const agingLoading = ref(false)
const turnoverLoading = ref(false)

const agingType = ref<'AR' | 'AP'>('AR')
const agingAsOf = ref('')
const aging = ref<AgingResponse>({})
const overdueTotal = computed(() => Number(aging.value.total || 0) - Number(aging.value.notDue || 0))

const materials = ref<BaseData[]>([])
const materialId = ref<number>()
const priceRange = ref<string[]>([])
const priceData = ref<PriceTrendResponse>({})

const turnoverRange = ref<string[]>([])
const turnover = ref<TurnoverResponse>({})

function defaultRange(days: number) {
  const end = new Date()
  const start = new Date(end.getTime() - days * 86400000)
  return [fmt(start), fmt(end)]
}
function fmt(d: Date) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
function monthsRange(months: number) {
  const end = new Date()
  const start = new Date(end)
  start.setMonth(start.getMonth() - months)
  return [fmt(start), fmt(end)]
}

async function loadAging() {
  agingLoading.value = true
  try {
    aging.value = await agingReport({
      type: agingType.value, asOf: agingAsOf.value || undefined
    }) as any as AgingResponse
  } finally { agingLoading.value = false }
}

function agingSummary({ columns, data }: any) {
  return columns.map((col: any, i: number) => {
    if (i === 0) return '合计'
    if (i === columns.length - 1) return data.reduce((s: number, r: any) => s + Number(r.invoiceCount || 0), 0)
    const key = ['total', 'notDue', 'd1To30', 'd31To60', 'd61To90', 'over90'][i - 1]
    if (!key) return ''
    return money(data.reduce((s: number, r: any) => s + Number(r[key] || 0), 0))
  })
}

async function loadPrice() {
  if (!materialId.value) { priceData.value = {}; return }
  priceData.value = await purchasePriceReport({
    materialId: materialId.value,
    from: priceRange.value?.[0] || undefined,
    to: priceRange.value?.[1] || undefined
  }) as any as PriceTrendResponse
}
function resetPriceRange() {
  priceRange.value = monthsRange(6)
  loadPrice()
}

async function loadTurnover() {
  turnoverLoading.value = true
  try {
    turnover.value = await turnoverReport({
      from: turnoverRange.value?.[0] || undefined,
      to: turnoverRange.value?.[1] || undefined
    }) as any as TurnoverResponse
  } finally { turnoverLoading.value = false }
}
function resetTurnoverRange() {
  turnoverRange.value = defaultRange(89)
  loadTurnover()
}

const chartValues = computed(() => {
  const pts = priceData.value.points || []
  const vals = pts.flatMap(p => [Number(p.avgPrice || 0), Number(p.maxPrice || 0), Number(p.minPrice || 0)])
  if (!vals.length) return { min: 0, max: 1 }
  const min = Math.min(...vals)
  const max = Math.max(...vals)
  const pad = Math.max((max - min) * 0.15, max * 0.05, 0.01)
  return { min: Math.max(0, min - pad), max: max + pad }
})
const gridLines = computed(() => {
  const { min, max } = chartValues.value
  return [0, 1, 2, 3, 4].map(i => {
    const value = max - (max - min) * i / 4
    return { y: 20 + i * 45, label: value.toFixed(2) }
  })
})
function xAt(i: number) {
  const n = priceData.value.points?.length || 1
  return n === 1 ? 405 : 70 + i * (660 / (n - 1))
}
function yAt(v?: number) {
  const { min, max } = chartValues.value
  const val = Number(v || 0)
  return 200 - ((val - min) / (max - min || 1)) * 180
}
function priceLine(field: 'avgPrice' | 'maxPrice' | 'minPrice') {
  return (priceData.value.points || []).map((p, i) => `${xAt(i)},${yAt(p[field])}`).join(' ')
}

function onTabChange(name: string) {
  if (name === 'aging') loadAging()
  if (name === 'price' && materialId.value) loadPrice()
  if (name === 'turnover') loadTurnover()
}

onMounted(async () => {
  agingAsOf.value = fmt(new Date())
  priceRange.value = monthsRange(6)
  turnoverRange.value = defaultRange(89)
  await Promise.all([
    loadAging(),
    loadTurnover(),
    materialApi.list({ pageNum: 1, pageSize: 200 }).then((r: any) => {
      materials.value = r.records || []
      if (materials.value.length) {
        materialId.value = materials.value[0].id!
        return loadPrice()
      }
    })
  ]).catch(() => ElMessage.warning('部分报表加载失败'))
})
</script>

<style scoped>
.spacer { flex: 1; }
.field-label { color: #606266; font-size: 13px; margin-right: 8px; }
.metrics { margin-bottom: 16px; }
.metrics .el-card { text-align: center; }
.label { color: #909399; font-size: 13px; }
.value { margin-top: 6px; font-size: 22px; font-weight: 600; }
.value.ok { color: #67c23a; }
.value.danger { color: #f56c6c; }
.value.warn { color: #e6a23c; }
.metrics .sub { margin-top: 4px; font-size: 11px; color: var(--text-secondary, #909399); }
.approx-tag { margin-left: 6px; transform: scale(.9); }
.danger { color: #f56c6c; }
.warn { color: #e6a23c; font-weight: 600; }
.report-table { width: 100%; }
.note { margin-top: 12px; color: #909399; font-size: 12px; line-height: 1.7; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.chart-wrap { border: 1px solid #ebeef5; border-radius: 6px; padding: 12px 16px; }
.chart-title { font-weight: 600; color: #303133; margin-bottom: 4px; }
.legend { margin-left: 18px; font-weight: 400; font-size: 12px; color: #909399; }
.dot { display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin: 0 4px 0 10px; }
.dot.avg, .dot-avg { fill: #409eff; background: #409eff; }
.dot.high { background: #f56c6c; }
.dot.low { background: #67c23a; }
.chart { width: 100%; height: 270px; }
.grid { stroke: #ebeef5; stroke-width: 1; }
.axis { fill: #909399; font-size: 11px; }
.line { fill: none; stroke-width: 2; }
.line.avg { stroke: #409eff; }
.line.high { stroke: #f56c6c; stroke-dasharray: 5 4; stroke-width: 1.4; }
.line.low { stroke: #67c23a; stroke-dasharray: 5 4; stroke-width: 1.4; }
</style>
