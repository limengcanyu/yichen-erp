<template>
  <el-card>
    <div class="toolbar">
      <el-radio-group v-model="basis" style="margin-right: 12px" @change="onBasisChange">
        <el-radio-button value="REQUEST">客户要求日</el-radio-button>
        <el-radio-button value="COMMIT">我方承诺日</el-radio-button>
      </el-radio-group>
      <el-date-picker
        v-model="range"
        type="daterange"
        value-format="YYYY-MM-DD"
        :start-placeholder="rangeStartLabel"
        :end-placeholder="rangeEndLabel"
        style="width: 260px; margin-right: 12px"
        @change="loadAttainment"
      />
      <span class="field-label">临期天数</span>
      <el-input-number v-model="dueSoonDays" :min="1" :max="30" :step="1" controls-position="right"
        style="width: 100px; margin-right: 12px" @change="refreshAll" />
      <span class="field-label">维度</span>
      <el-select v-model="dimension" style="width: 120px; margin-right: 12px" @change="loadAttainment">
        <el-option label="总览" value="NONE" />
        <el-option label="按客户" value="CUSTOMER" />
        <el-option label="按物料" value="MATERIAL" />
        <el-option label="按业务员" value="SALESMAN" />
      </el-select>
      <el-button :loading="loading" @click="refreshAll">刷新</el-button>
      <span class="spacer" />
      <el-button :loading="exporting" @click="exportCsv">导出 CSV</el-button>
    </div>

    <div class="basis-hint">
      当前基准：<b>{{ basisTitle }}</b>。换基准 = 换问题，两个达成率不是同一个数——
      客户要求日看「客户期望的那天我们做到了吗」，我方承诺日看「我们自己答应的那天做到了吗」。
    </div>

    <el-row :gutter="16" class="metrics">
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">{{ lineCountLabel }}</div>
          <div class="value">{{ data.promisedLines ?? 0 }}</div>
          <div class="sub">{{ lineCountSub }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">已结案</div>
          <div class="value">{{ data.closedLines ?? 0 }}</div>
          <div class="sub">按期 {{ data.onTimeLines ?? 0 }} · 逾期 {{ data.lateLines ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">达成率</div>
          <div class="value" :class="rateClass">{{ rateText }}</div>
          <div class="sub">按期 / 已结案（不含未交完）</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">平均延迟</div>
          <div class="value" :class="{ warn: (data.avgLateDays ?? 0) > 0 }">
            {{ data.avgLateDays == null ? '—' : data.avgLateDays + ' 天' }}
          </div>
          <div class="sub">最长 {{ data.maxLateDays ?? 0 }} 天</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">未结案</div>
          <div class="value">{{ data.openLines ?? 0 }}</div>
          <div class="sub">临期 {{ data.openDueSoonLines ?? 0 }} · 逾期 {{ data.openOverdueLines ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">逾期未交</div>
          <div class="value" :class="{ danger: (data.openOverdueLines ?? 0) > 0 }">{{ data.openOverdueLines ?? 0 }}</div>
          <div class="sub">基准日已过仍未交完</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 维度聚合：维度行之和等于上方总览（漏掉 null 组会立刻对不上） -->
    <el-table v-if="dimension !== 'NONE'" :data="data.rows || []" v-loading="loading" border
      style="margin-bottom: 14px">
      <el-table-column label="维度" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">
          {{ row.dimName }}<span v-if="row.dimCode" class="dim-code">（{{ row.dimCode }}）</span>
        </template>
      </el-table-column>
      <el-table-column prop="lines" label="行数" width="80" align="right" />
      <el-table-column prop="closedLines" label="已结案" width="90" align="right" />
      <el-table-column prop="onTimeLines" label="按期" width="80" align="right" />
      <el-table-column prop="lateLines" label="逾期完成" width="90" align="right" />
      <el-table-column label="达成率" width="90" align="right">
        <template #default="{ row }">
          <span :class="rateClassOf(row.attainmentRate)">{{ rateTextOf(row.attainmentRate) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="平均延迟" width="100" align="right">
        <template #default="{ row }">
          {{ row.avgLateDays == null ? '—' : row.avgLateDays + ' 天' }}
        </template>
      </el-table-column>
      <el-table-column prop="openOverdueLines" label="逾期未交" width="100" align="right">
        <template #default="{ row }">
          <span :class="{ danger: row.openOverdueLines > 0 }">{{ row.openOverdueLines }}</span>
        </template>
      </el-table-column>
      <template #empty>
        <span>该区间内没有可归集的{{ basisTitle }}行</span>
      </template>
    </el-table>

    <div class="bucket-line">
      <span class="bucket-title">逾期完成延迟分布</span>
      <span v-for="b in data.byLateBucket || []" :key="b.bucket" class="bucket-item">
        {{ b.bucket }} 天 <b>{{ b.lines }}</b>
      </span>
      <span class="bucket-note">分母只含「已交付的承诺行」；未交完的行在这里不算逾期。</span>
    </div>

    <el-alert
      v-if="(data.missingBasisLines ?? 0) > 0"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="`有 ${data.missingBasisLines} 行没有我方承诺日（金额合计 ${money(data.missingBasisAmount)}），已从达成率分母剔除`"
      description="这些行是客户确实下了单、但交期承诺没在系统里留痕的订单。切到「客户要求日」基准可以看到它们的履约情况。"
    />

    <el-alert
      v-if="(data.closedUnfinishedLines ?? 0) > 0"
      type="info"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="`有 ${data.closedUnfinishedLines} 行随订单关闭而终止（未发完）`"
      description="关闭是主动放弃履行，既不算违约也不进逾期清单，此处仅提示。"
    />

    <el-alert
      v-if="(data.noDeliveryDateLines ?? 0) > 0"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="`有 ${data.noDeliveryDateLines} 行已交付但查不到已审核出库单，已从达成率分母剔除`"
      description="通常是历史数据或直接改库造成的。请核对订单行的已发数量与出库单是否一致，否则达成率会失真。"
    />

    <div class="toolbar">
      <el-radio-group v-model="lineStatus" @change="loadLines(1)">
        <el-radio-button value="OVERDUE">逾期未交</el-radio-button>
        <el-radio-button value="DUE_SOON">临期</el-radio-button>
      </el-radio-group>
      <el-input
        v-model="keyword"
        placeholder="搜索订单号 / 客户 / 物料..."
        clearable
        style="width: 220px; margin-left: 12px; margin-right: 12px"
        @keyup.enter="loadLines(1)"
        @clear="loadLines(1)"
      />
      <el-button @click="loadLines(1)">搜索</el-button>
    </div>

    <el-table :data="rows" v-loading="linesLoading" border>
      <el-table-column label="订单号" width="150">
        <template #default="{ row }">
          <el-link type="primary" @click="goOrder(row.orderNo)">{{ row.orderNo }}</el-link>
        </template>
      </el-table-column>
      <el-table-column prop="orderDate" label="订单日期" width="115" />
      <el-table-column prop="customerName" label="客户" min-width="130" show-overflow-tooltip />
      <el-table-column label="物料" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">{{ row.materialCode }} / {{ row.materialName }}</template>
      </el-table-column>
      <el-table-column label="数量" width="110" align="right">
        <template #default="{ row }">{{ row.quantity }} {{ row.unit || '' }}</template>
      </el-table-column>
      <el-table-column label="已交" width="100" align="right">
        <template #default="{ row }">{{ row.deliveredQty ?? 0 }}</template>
      </el-table-column>
      <el-table-column prop="deliveryDate" label="要求日" width="110" />
      <el-table-column prop="promisedDate" label="承诺日" width="110" />
      <el-table-column v-if="lineStatus === 'OVERDUE'" label="逾期天数" width="100" align="center">
        <template #default="{ row }"><span class="danger">{{ row.overdueDays }} 天</span></template>
      </el-table-column>
      <el-table-column v-else label="剩余天数" width="100" align="center">
        <template #default="{ row }">{{ remainDays(basisDateOf(row)) }} 天</template></el-table-column>
      <template #empty>
        <TableSkeleton v-if="linesLoading" />
        <span v-else>{{ emptyText }}</span>
      </template>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="lineTotal"
      :page-sizes="[10, 20, 50]"
      :page-size="linePageSize"
      :current-page="linePageNum"
      @size-change="onLineSizeChange"
      @current-change="loadLines"
    />

    <div class="note">
      达成率按所选<b>基准日</b>归集（不是出库日）：基准日归属哪个月就由哪个月负责，否则只要把日期往后拖，逾期就会「跑到下个月」。
      已交付取订单行的已发数量，实际交付日取该行最后一批<b>已审核</b>出库单的业务日期（不是审核时间）——
      承诺的语义是「哪天能交完」，所以分批发货看第三批，而不是第一批。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useRouter } from 'vue-router'
import {
  promiseAttainment, promiseLines,
  type PromiseAttainment, type PromiseLine
} from '@/api/sales'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { money } from '@/utils/format'

const router = useRouter()

function isoDate(d: Date) {
  const y = d.getFullYear()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${y}-${m}-${day}`
}

const today = new Date()
const defaultFrom = new Date(today)
defaultFrom.setDate(defaultFrom.getDate() - 23)
const defaultTo = new Date(today)
defaultTo.setDate(defaultTo.getDate() + 7)

const range = ref<[string, string]>([isoDate(defaultFrom), isoDate(defaultTo)])
const dueSoonDays = ref(3)
/** 基准：页面默认「客户要求日」（覆盖率 100%，是用户最该看的）；接口不传时仍是 COMMIT 保持既有契约 */
const basis = ref<'REQUEST' | 'COMMIT'>('REQUEST')
const dimension = ref<'NONE' | 'CUSTOMER' | 'MATERIAL' | 'SALESMAN'>('NONE')

const loading = ref(false)
const data = ref<PromiseAttainment>({})
const rows = ref<PromiseLine[]>([])
const lineTotal = ref(0)
const linePageNum = ref(1)
const linePageSize = ref(20)
const lineStatus = ref<'OVERDUE' | 'DUE_SOON'>('OVERDUE')
const keyword = ref('')
const linesLoading = ref(false)
const exporting = ref(false)
const loadedAny = ref(false)

const rateText = computed(() => rateTextOf(data.value.attainmentRate))
const rateClass = computed(() => rateClassOf(data.value.attainmentRate))

function rateTextOf(rate?: number | null) {
  if (rate === null || rate === undefined) return '—'
  return (Number(rate) * 100).toFixed(1) + '%'
}
function rateClassOf(rate?: number | null) {
  if (rate === null || rate === undefined) return ''
  const n = Number(rate)
  return n >= 0.95 ? 'ok' : n >= 0.8 ? 'warn' : 'danger'
}

const basisTitle = computed(() => (basis.value === 'REQUEST' ? '客户要求日' : '我方承诺日'))
const rangeStartLabel = computed(() => (basis.value === 'REQUEST' ? '要求起始日' : '承诺起始日'))
const rangeEndLabel = computed(() => (basis.value === 'REQUEST' ? '要求截止日' : '承诺截止日'))
const lineCountLabel = computed(() => (basis.value === 'REQUEST' ? '履约行数' : '承诺行数'))
const lineCountSub = computed(() =>
  basis.value === 'REQUEST' ? '按客户要求日归集的订单行' : '区间内已承诺的订单行'
)

const emptyText = computed(() => {
  if (!loadedAny.value) return '暂无数据'
  return lineStatus.value === 'OVERDUE'
    ? `区间内没有「${basisTitle.value}已过仍未交完」的行（这才是好消息）`
    : `${dueSoonDays.value} 天内没有即将到期且未交完的行`
})

async function loadAttainment() {
  loading.value = true
  try {
    const res = await promiseAttainment({
      from: range.value?.[0],
      to: range.value?.[1],
      basis: basis.value,
      dimension: dimension.value
    }) as any
    data.value = res || {}
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    loading.value = false
  }
}

async function loadLines(page = 1) {
  linePageNum.value = page
  linesLoading.value = true
  try {
    const res = await promiseLines({
      status: lineStatus.value,
      dueSoonDays: dueSoonDays.value,
      pageNum: linePageNum.value,
      pageSize: linePageSize.value,
      keyword: keyword.value || undefined,
      basis: basis.value
    }) as any
    rows.value = res.records || []
    lineTotal.value = Number(res.total || 0)
    loadedAny.value = true
  } catch {
    rows.value = []
    lineTotal.value = 0
  } finally {
    linesLoading.value = false
  }
}

/** 换基准 = 换一整套口径：总览与清单都要重取，只重取一个会出现「表格按新基准、清单还按旧基准」 */
function onBasisChange() {
  refreshAll()
}

function onLineSizeChange(size: number) {
  linePageSize.value = size
  loadLines(1)
}

function refreshAll() {
  loadAttainment()
  loadLines(linePageNum.value)
}

function remainDays(date?: string) {
  if (!date) return '—'
  const diff = Math.round((new Date(date + 'T00:00:00').getTime() - new Date(isoDate(new Date()) + 'T00:00:00').getTime()) / 86400000)
  return diff
}

/** 清单里的「剩余天数」跟基准走：客户要求日 vs 我方承诺日 */
function basisDateOf(row: PromiseLine) {
  return basis.value === 'REQUEST' ? row.deliveryDate : row.promisedDate
}

function goOrder(orderNo?: string) {
  if (!orderNo) return
  router.push({ path: '/sales/orders', query: { keyword: orderNo } })
}

async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows: all, truncated } = await collectAll<PromiseLine>((pageNum, pageSize) =>
      promiseLines({
        status: lineStatus.value,
        dueSoonDays: dueSoonDays.value,
        pageNum,
        pageSize,
        keyword: keyword.value || undefined,
        basis: basis.value
      }) as any
    )
    const columns: CsvColumn<PromiseLine>[] = [
      { title: '订单号', value: row => row.orderNo },
      { title: '订单日期', value: row => row.orderDate },
      { title: '客户', value: row => row.customerName },
      { title: '物料编码', value: row => row.materialCode },
      { title: '物料名称', value: row => row.materialName },
      { title: '数量', value: row => row.quantity ?? 0 },
      { title: '已交', value: row => row.deliveredQty ?? 0 },
      { title: '单位', value: row => row.unit },
      { title: '要求日', value: row => row.deliveryDate },
      { title: '承诺日', value: row => row.promisedDate },
      { title: '状态', value: row => row.status },
      { title: '逾期天数', value: row => row.overdueDays ?? 0 }
    ]
    const title = (lineStatus.value === 'OVERDUE' ? '逾期未交-' : '临期-') + basisTitle.value
    downloadCsv(stampedName(title), toCsv(columns, all))
    ElMessage.success(truncated ? `已导出 ${all.length} 行（超出单次上限，余下未导出）` : `已导出 ${all.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

onMounted(() => {
  loadAttainment()
  loadLines(1)
})
</script>

<style scoped>
.spacer { flex: 1; }
.field-label { color: #606266; font-size: 13px; margin-right: 8px; }
.basis-hint { margin-bottom: 12px; font-size: 12px; color: var(--text-secondary, #909399); line-height: 1.6; }
.basis-hint b { color: var(--text-primary, #303133); }
.dim-code { color: var(--text-secondary, #909399); font-size: 12px; }
.metrics { margin-bottom: 16px; }
.metrics .el-card { text-align: center; }
.label { color: #909399; font-size: 13px; }
.value { margin-top: 6px; font-size: 22px; font-weight: 600; }
.value.ok { color: #67c23a; }
.value.danger { color: #f56c6c; }
.value.warn { color: #e6a23c; }
.sub { margin-top: 4px; font-size: 11px; color: var(--text-secondary, #909399); }
.bucket-line { margin-bottom: 14px; font-size: 13px; color: #606266; }
.bucket-title { font-weight: 600; margin-right: 12px; }
.bucket-item { margin-right: 14px; }
.bucket-item b { color: #303133; }
.bucket-note { color: #909399; font-size: 12px; }
.danger { color: #f56c6c; font-weight: 600; }
.pager { margin-top: 16px; justify-content: flex-end; }
.note { margin-top: 12px; color: #909399; font-size: 12px; line-height: 1.7; }
</style>
