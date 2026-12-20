<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker
        v-model="range"
        type="daterange"
        value-format="YYYY-MM-DD"
        start-placeholder="承诺起始日"
        end-placeholder="承诺截止日"
        style="width: 260px; margin-right: 12px"
        @change="loadAttainment"
      />
      <span class="field-label">临期天数</span>
      <el-input-number v-model="dueSoonDays" :min="1" :max="30" :step="1" controls-position="right"
        style="width: 100px; margin-right: 12px" @change="loadAttainment" />
      <el-button :loading="loading" @click="refreshAll">刷新</el-button>
      <span class="spacer" />
      <el-button :loading="exporting" @click="exportCsv">导出 CSV</el-button>
    </div>

    <el-row :gutter="16" class="metrics">
      <el-col :span="4">
        <el-card shadow="never">
          <div class="label">承诺行数</div>
          <div class="value">{{ data.promisedLines ?? 0 }}</div>
          <div class="sub">区间内已承诺的订单行</div>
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
          <div class="label">承诺逾期未发</div>
          <div class="value" :class="{ danger: (data.openOverdueLines ?? 0) > 0 }">{{ data.openOverdueLines ?? 0 }}</div>
          <div class="sub">该追的就是这些</div>
        </el-card>
      </el-col>
    </el-row>

    <div class="bucket-line">
      <span class="bucket-title">逾期完成延迟分布</span>
      <span v-for="b in data.byLateBucket || []" :key="b.bucket" class="bucket-item">
        {{ b.bucket }} 天 <b>{{ b.lines }}</b>
      </span>
      <span class="bucket-note">分母只含「已交付的承诺行」；未交完的行在这里不算逾期。</span>
    </div>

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
        <el-radio-button value="OVERDUE">承诺逾期未发</el-radio-button>
        <el-radio-button value="DUE_SOON">承诺临期</el-radio-button>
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
        <template #default="{ row }">{{ remainDays(row.promisedDate) }} 天</template>
      </el-table-column>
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
      达成率按<b>承诺日</b>归集（不是出库日）：承诺归属哪个月就由哪个月负责，否则只要把承诺往后拖，逾期就会「跑到下个月」。
      已交付取订单行的已发数量，实际交付日取该行最后一批<b>已审核</b>出库单的业务日期（不是审核时间）。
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

const rateText = computed(() => {
  const rate = data.value.attainmentRate
  if (rate === null || rate === undefined) return '—'
  return (Number(rate) * 100).toFixed(1) + '%'
})
const rateClass = computed(() => {
  const rate = data.value.attainmentRate
  if (rate === null || rate === undefined) return ''
  const n = Number(rate)
  return n >= 0.95 ? 'ok' : n >= 0.8 ? 'warn' : 'danger'
})
const emptyText = computed(() => {
  if (!loadedAny.value) return '暂无数据'
  return lineStatus.value === 'OVERDUE'
    ? '区间内没有「承诺日已过仍未交完」的行（这才是好消息）'
    : `${dueSoonDays.value} 天内没有即将到期且未交完的承诺行`
})

async function loadAttainment() {
  loading.value = true
  try {
    const res = await promiseAttainment({
      from: range.value?.[0],
      to: range.value?.[1]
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
      keyword: keyword.value || undefined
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

function onLineSizeChange(size: number) {
  linePageSize.value = size
  loadLines(1)
}

function refreshAll() {
  loadAttainment()
  loadLines(linePageNum.value)
}

function remainDays(promised?: string) {
  if (!promised) return '—'
  const diff = Math.round((new Date(promised + 'T00:00:00').getTime() - new Date(isoDate(new Date()) + 'T00:00:00').getTime()) / 86400000)
  return diff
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
        keyword: keyword.value || undefined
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
    const title = lineStatus.value === 'OVERDUE' ? '承诺逾期未发' : '承诺临期'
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
