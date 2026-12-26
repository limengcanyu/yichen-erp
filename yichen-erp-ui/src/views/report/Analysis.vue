<template>
  <el-card>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <!-- 账龄分析（M50：按账龄天数分档 + 逾期单列 + 时点重放 + 明细钻取） -->
      <el-tab-pane label="应收应付账龄" name="aging">
        <div class="toolbar">
          <el-radio-group v-model="agingType" @change="loadAging">
            <el-radio-button value="RECEIVABLE">应收账龄</el-radio-button>
            <!-- 应付没有「采购员」主数据，按业务员分组只对开（M84） -->
            <el-radio-button value="PAYABLE" :disabled="agingGroup === 'SALESMAN'">应付账龄</el-radio-button>
          </el-radio-group>
          <span class="field-label">分组</span>
          <el-radio-group v-model="agingGroup" size="small" @change="onGroupChange">
            <el-radio-button value="PARTNER">按往来单位</el-radio-button>
            <el-radio-button value="SALESMAN">按业务员</el-radio-button>
          </el-radio-group>
          <span class="field-label">截止日</span>
          <el-date-picker v-model="agingAsOf" type="date" value-format="YYYY-MM-DD"
            :disabled-date="(d: Date) => d.getTime() > Date.now()"
            style="width: 140px" @change="loadAging" />
          <span class="field-label">账龄基准</span>
          <el-radio-group v-model="agingBasis" size="small" @change="loadAging">
            <el-radio-button value="BIZ_DATE">按业务日期</el-radio-button>
            <el-radio-button value="DUE_DATE">按到期日</el-radio-button>
          </el-radio-group>
          <el-input v-model="agingKeyword" placeholder="编码 / 名称" clearable
            style="width: 160px" @keyup.enter="loadAging" @clear="loadAging" />
          <el-input v-model="agingMinOutstanding" placeholder="金额下限" clearable
            style="width: 110px" @keyup.enter="loadAging" @clear="loadAging" />
          <el-checkbox v-model="agingOnlyOverdue" @change="loadAging">只看逾期</el-checkbox>
          <el-button type="primary" @click="loadAging">查询</el-button>
          <el-button :loading="agingExporting" :disabled="agingGroup !== 'PARTNER'" @click="exportAging">
            导出 Excel
          </el-button>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="6"><el-card shadow="never"><div class="label">未结合计</div><div class="value">¥ {{ money(aging.total?.outstanding) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">其中逾期</div><div class="value danger">¥ {{ money(aging.total?.overdueAmount) }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">未结单据</div><div class="value">{{ currentTotal.openCount || 0 }} 张 / {{ groupCount }} {{ groupUnit }}</div></el-card></el-col>
          <el-col :span="6"><el-card shadow="never"><div class="label">数据口径</div><div class="value sm">{{ basisLabel }}</div></el-card></el-col>
        </el-row>

        <el-table v-if="agingGroup === 'PARTNER'" :data="aging.rows" v-loading="agingLoading" border class="report-table">
          <el-table-column label="往来单位" min-width="200" fixed>
            <template #default="{ row }">
              <div class="partner">
                <span class="code">{{ row.partnerCode || '—' }}</span>
                <span class="name" :title="row.partnerName">{{ row.partnerName || row.partnerId }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="0-30 天" width="118" align="right">
            <template #default="{ row }">{{ cellMoney(row.bucket0To30) }}</template>
          </el-table-column>
          <el-table-column label="31-60 天" width="118" align="right">
            <template #default="{ row }">{{ cellMoney(row.bucket31To60) }}</template>
          </el-table-column>
          <el-table-column label="61-90 天" width="118" align="right">
            <template #default="{ row }">{{ cellMoney(row.bucket61To90) }}</template>
          </el-table-column>
          <el-table-column label="90 天以上" width="118" align="right">
            <template #default="{ row }"><span :class="{ danger: Number(row.bucketOver90) > 0 }">{{ cellMoney(row.bucketOver90) }}</span></template>
          </el-table-column>
          <el-table-column label="未结合计" width="122" align="right">
            <template #default="{ row }"><b>{{ cellMoney(row.outstanding) }}</b></template>
          </el-table-column>
          <el-table-column label="其中逾期" width="118" align="right">
            <template #default="{ row }"><span :class="{ danger: Number(row.overdueAmount) > 0 }">{{ cellMoney(row.overdueAmount) }}</span></template>
          </el-table-column>
          <el-table-column label="最长逾期" width="96" align="center">
            <template #default="{ row }">
              <span v-if="row.maxOverdueDays > 0" class="danger">{{ row.maxOverdueDays }} 天</span>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column prop="openCount" label="单据数" width="80" align="center" />
          <el-table-column label="操作" width="80" align="center" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openDetail(row)">明细</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <TableSkeleton v-if="agingLoading" />
            <span v-else>暂无未结清的往来款项</span>
          </template>
        </el-table>
        <!-- 按业务员（M84）：同一份未结算法，只是聚合键换成「应收上的签单人快照」 -->
        <el-table v-if="agingGroup === 'SALESMAN'" :data="salesmanAging.rows" v-loading="agingLoading" border class="report-table">
          <el-table-column label="业务员" min-width="180" fixed>
            <template #default="{ row }">
              <div class="salesman-cell">
                <span class="name" :title="row.salesmanName">{{ row.salesmanName }}</span>
                <el-tag v-if="row.salesmanStatus === 'DISABLED'" size="small" type="info" effect="plain">已停用</el-tag>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="0-30 天" width="118" align="right">
            <template #default="{ row }">{{ cellMoney(row.bucket0To30) }}</template>
          </el-table-column>
          <el-table-column label="31-60 天" width="118" align="right">
            <template #default="{ row }">{{ cellMoney(row.bucket31To60) }}</template>
          </el-table-column>
          <el-table-column label="61-90 天" width="118" align="right">
            <template #default="{ row }">{{ cellMoney(row.bucket61To90) }}</template>
          </el-table-column>
          <el-table-column label="90 天以上" width="118" align="right">
            <template #default="{ row }"><span :class="{ danger: Number(row.bucketOver90) > 0 }">{{ cellMoney(row.bucketOver90) }}</span></template>
          </el-table-column>
          <el-table-column label="未结合计" width="122" align="right">
            <template #default="{ row }"><b>{{ cellMoney(row.outstanding) }}</b></template>
          </el-table-column>
          <el-table-column label="其中逾期" width="118" align="right">
            <template #default="{ row }"><span :class="{ danger: Number(row.overdueAmount) > 0 }">{{ cellMoney(row.overdueAmount) }}</span></template>
          </el-table-column>
          <el-table-column label="最长逾期" width="96" align="center">
            <template #default="{ row }">
              <span v-if="row.maxOverdueDays > 0" class="danger">{{ row.maxOverdueDays }} 天</span>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column prop="openCount" label="单据数" width="80" align="center" />
          <template #empty>
            <TableSkeleton v-if="agingLoading" />
            <span v-else>暂无未结清的应收款项</span>
          </template>
        </el-table>

        <div v-if="agingGroup === 'SALESMAN' && salesmanAging.truncated" class="truncate-tip">
          业务员过多，仅显示未结合计最高的 {{ salesmanAging.rows?.length || 0 }} 人（合计含全部）。
        </div>

        <div class="note">
          账龄 = 截止日 − 业务日期（出库/入库日），分档用它；逾期 = 截止日 − 到期日，只进「其中逾期」与「最长逾期」。
          两者不是同一个数：账龄 20 天、逾期 5 天是正常的（出库 20 天前、账期 15 天）。
          已核销按<b>截止日时点</b>重放（当天之后收的款、当天之后才作废的核销都不计入），所以能查任意历史日期；
          金额取当前口径（退货冲减后无历史可还原）。四档之和恒等于未结合计。
          <span v-if="agingGroup === 'SALESMAN'">
            <br />按业务员是<b>应收单上的签单人快照</b>归集，不是客户当前归属业务员：换个业务员跟这个客户，
            历史欠款仍算在原来签单的人头上。历史单据没有签单人快照，统一计入「未分派（历史单）」，
            与「按往来单位」的合计逐分相等。
          </span>
        </div>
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

    <!-- 四档合计条：让「四档之和 = 未结合计」肉眼可对 -->
    <div v-if="activeTab === 'aging' && aging.rows?.length" class="sum-bar">
      <span class="sum-item">合计</span>
      <span class="sum-item">0-30 <b>{{ cellMoney(aging.total?.bucket0To30) }}</b></span>
      <span class="sum-item">31-60 <b>{{ cellMoney(aging.total?.bucket31To60) }}</b></span>
      <span class="sum-item">61-90 <b>{{ cellMoney(aging.total?.bucket61To90) }}</b></span>
      <span class="sum-item">90 以上 <b>{{ cellMoney(aging.total?.bucketOver90) }}</b></span>
      <span class="sum-item total">未结 <b>{{ cellMoney(aging.total?.outstanding) }}</b></span>
      <span class="sum-item">其中逾期 <b class="danger">{{ cellMoney(aging.total?.overdueAmount) }}</b></span>
    </div>

    <!-- 账龄明细抽屉 -->
    <el-drawer v-model="detailVisible" :title="detailTitle" size="1000px" destroy-on-close>
      <el-table :data="detailRows" v-loading="detailLoading" border size="small">
        <el-table-column prop="docNo" label="应收/应付单号" width="140" show-overflow-tooltip />
        <el-table-column prop="bizNo" label="业务单号" width="150" show-overflow-tooltip />
        <el-table-column prop="bizDate" label="业务日期" width="105" />
        <el-table-column prop="dueDate" label="到期日" width="105">
          <template #default="{ row }">{{ row.dueDate || '—' }}</template>
        </el-table-column>
        <el-table-column prop="ageDays" label="账龄" width="70" align="right" />
        <el-table-column label="逾期" width="70" align="right">
          <template #default="{ row }">
            <span :class="{ danger: row.overdueDays > 0 }">{{ row.overdueDays > 0 ? row.overdueDays : '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="原始金额" width="105" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="已核销" width="105" align="right">
          <template #default="{ row }">{{ money(row.settledAmount) }}</template>
        </el-table-column>
        <el-table-column label="未结" width="105" align="right">
          <template #default="{ row }"><b>{{ money(row.outstanding) }}</b></template>
        </el-table-column>
      </el-table>
      <div class="note">已核销按截止日 {{ aging.asOf || '今天' }} 时点重放；未结 = 原始金额 − 当时已核销。</div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { materialApi, type BaseData } from '@/api/base'
import { money, price } from '@/utils/format'
import { downloadExcel } from '@/utils/download'
import {
  agingReport, agingDetailReport, agingBySalesmanReport, purchasePriceReport, turnoverReport,
  type AgingSummary, type AgingType, type AgingBasis,
  type AgingDetailRow, type AgingPartnerRow, type AgingSalesmanSummary,
  type PriceTrendResponse, type TurnoverResponse
} from '@/api/report'

const activeTab = ref('aging')
const agingLoading = ref(false)
const agingExporting = ref(false)
const turnoverLoading = ref(false)

const agingType = ref<AgingType>('RECEIVABLE')
const agingAsOf = ref('')
const agingBasis = ref<AgingBasis>('BIZ_DATE')
const agingKeyword = ref('')
const agingMinOutstanding = ref('')
const agingOnlyOverdue = ref(false)
/** 分组维度（M84）：按往来单位 / 按业务员。同一份未结算法，只换聚合键 */
type AgingGroup = 'PARTNER' | 'SALESMAN'
const agingGroup = ref<AgingGroup>('PARTNER')
const aging = ref<AgingSummary>({})
const salesmanAging = ref<AgingSalesmanSummary>({})
/** 导出（M92）：筛选条件与查询同参；合计同样是「当前筛选结果的合计」（坑 64） */
async function exportAging() {
  agingExporting.value = true
  try {
    await downloadExcel('/v1/reports/aging/export', {
      type: agingType.value,
      asOf: agingAsOf.value || undefined,
      basis: agingBasis.value,
      keyword: agingKeyword.value || undefined,
      minOutstanding: agingMinOutstanding.value || undefined,
      onlyOverdue: agingOnlyOverdue.value || undefined
    }, `${agingType.value === 'PAYABLE' ? '应付' : '应收'}账龄_${agingAsOf.value || 'today'}.xlsx`)
  } finally { agingExporting.value = false }
}

const basisLabel = computed(() => agingBasis.value === 'DUE_DATE' ? '按到期日算账龄' : '按业务日期算账龄')

/** 指标卡要跟着分组换数据源：两边的 total 结构不同（家数 vs 人数） */
const currentTotal = computed<any>(() =>
  (agingGroup.value === 'SALESMAN' ? salesmanAging.value.total : aging.value.total) || {})
const groupCount = computed(() =>
  agingGroup.value === 'SALESMAN'
    ? Number(currentTotal.value.salesmanCount || 0)
    : Number(currentTotal.value.partnerCount || 0))
const groupUnit = computed(() => (agingGroup.value === 'SALESMAN' ? '人' : '家'))

// 明细抽屉
const detailVisible = ref(false)
const detailLoading = ref(false)
const detailRows = ref<AgingDetailRow[]>([])
const detailTitle = ref('')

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

/**
 * 切换分组（M84）。
 * <p>「按业务员」只有应收——应付侧没有采购员主数据。当前停在应付时先拉回应收，
 * 否则用户会看到一个空表还以为「这个月没人欠钱」。
 */
function onGroupChange() {
  if (agingGroup.value === 'SALESMAN' && agingType.value === 'PAYABLE') {
    agingType.value = 'RECEIVABLE'
    ElMessage.info('应付账龄暂不支持按业务员分组，已切回应收')
  }
  loadAging()
}

async function loadAging() {
  agingLoading.value = true
  try {
    const min = agingMinOutstanding.value ? Number(agingMinOutstanding.value) : undefined
    const params = {
      asOf: agingAsOf.value || undefined,
      basis: agingBasis.value,
      keyword: agingKeyword.value || undefined,
      minOutstanding: Number.isFinite(min as number) ? min : undefined,
      onlyOverdue: agingOnlyOverdue.value || undefined
    }
    if (agingGroup.value === 'SALESMAN') {
      salesmanAging.value = await agingBySalesmanReport(params) as any as AgingSalesmanSummary
    } else {
      aging.value = await agingReport({ ...params, type: agingType.value }) as any as AgingSummary
    }
  } finally { agingLoading.value = false }
}

/** 金额格子：0 显示 —（避免整片 0.00 干扰读数） */
function cellMoney(v: any) {
  const n = Number(v || 0)
  return n === 0 ? '—' : money(n)
}

async function openDetail(row: AgingPartnerRow) {
  detailVisible.value = true
  detailLoading.value = true
  detailTitle.value = `账龄明细 — ${row.partnerName || row.partnerId}（${aging.value.asOf || '今天'}）`
  try {
    detailRows.value = (await agingDetailReport({
      type: agingType.value,
      partnerId: row.partnerId!,
      asOf: agingAsOf.value || undefined,
      basis: agingBasis.value
    })) as any as AgingDetailRow[]
  } finally { detailLoading.value = false }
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
.sum-bar { display: flex; flex-wrap: wrap; gap: 18px; align-items: center; margin-top: 10px;
  padding: 8px 14px; background: #fafafa; border: 1px solid #ebeef5; border-radius: 4px; font-size: 12px; color: #606266; }
.sum-bar .sum-item b { margin-left: 4px; font-family: var(--font-mono, monospace); color: #303133; }
.sum-bar .sum-item.total { margin-left: auto; }
.partner { display: flex; flex-direction: column; line-height: 1.4; }
/* 业务员列：姓名 + 状态标横排，一行放下，避免撑高行 */
.salesman-cell { display: flex; align-items: center; gap: 6px; line-height: 1.4; }
.salesman-cell .name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.truncate-tip { margin-top: 8px; padding: 6px 12px; background: #fdf6ec; border: 1px solid #faecd8;
  border-radius: 4px; color: #b88230; font-size: 12px; }
.partner .code { font-size: 11px; color: #909399; }
.partner .name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.value.sm { font-size: 14px; font-weight: 500; }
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
