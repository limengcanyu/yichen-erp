<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="开始日期" end-placeholder="结束日期" style="width: 260px" />
      <el-button-group>
        <el-button @click="quick('month')">本月</el-button>
        <el-button @click="quick('quarter')">本季</el-button>
        <el-button @click="quick('year')">本年</el-button>
      </el-button-group>
      <el-button type="primary" :loading="loading" @click="load()">查询</el-button>
      <el-button :loading="exporting" @click="doExport">导出 Excel</el-button>
      <span class="hint">{{ periodText }}</span>
    </div>

    <!-- 未映射损益科目：报表仍把它计入营业利润，但要让用户知道映射表缺行 -->
    <el-alert v-if="report.unmapped?.length" type="warning" :closable="false" class="unmapped">
      <template #title>
        有 {{ report.unmapped.length }} 个损益科目不在报表映射表里，已合并计入「其他损益（未映射）」并参与利润计算
      </template>
      <div class="unmapped-list">
        <span v-for="u in report.unmapped" :key="u.subjectCode" class="unmapped-item">
          <b>{{ u.subjectCode }}</b> {{ u.subjectName }}
          （{{ u.category === 'EXPENSE' ? '费用类 借方' : '收入类 贷方' }} {{ money(u.current) }}）
        </span>
      </div>
    </el-alert>

    <div class="metrics">
      <div v-for="c in cards" :key="c.label" class="metric">
        <div class="label">{{ c.label }}</div>
        <div class="value" :class="c.cls">{{ money(c.value) }}</div>
        <div class="sub">{{ c.sub || '&nbsp;' }}</div>
      </div>
    </div>

    <el-table :data="report.rows" v-loading="loading" border size="small" class="stmt"
      :row-class-name="rowClass">
      <el-table-column prop="name" label="项目" min-width="280">
        <template #default="{ row }">
          <span :style="{ paddingLeft: (row.level || 0) * 18 + 'px' }" :class="{ bold: row.subtotal }">
            {{ row.name }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="本期金额" width="180" align="right">
        <template #default="{ row }">
          <span :class="[row.subtotal ? 'bold' : '', numCls(row.current)]">{{ money(row.current) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="本年累计" width="180" align="right">
        <template #default="{ row }">
          <span :class="[row.subtotal ? 'bold' : '', numCls(row.ytd)]">{{ money(row.ytd) }}</span>
        </template>
      </el-table-column>
    </el-table>

    <div class="foot">
      口径：期间发生额（收入取贷方净额、费用取借方净额），已排除期末结转损益凭证；
      「本期」= {{ report.from || '—' }} ~ {{ report.to || '—' }}，
      「本年累计」= {{ report.yearStart || '—' }} ~ {{ report.to || '—' }}。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { profitReport, type ProfitStatement } from '@/api/finance'
import { money as fmtMoney } from '@/utils/format'
import { downloadExcel } from '@/utils/download'

const range = ref<string[]>([])
const report = ref<ProfitStatement>({ rows: [], metrics: {}, unmapped: [], balanced: true })
const loading = ref(false)

function ymd(d: Date) {
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

const periodText = computed(() => {
  const [f, t] = range.value || []
  return f && t ? `${f} ~ ${t}` : '默认本月'
})

const cards = computed(() => {
  const m = report.value.metrics || {}
  return [
    { label: '营业收入', value: m.revenue ?? 0, cls: '', sub: '' },
    { label: '营业成本', value: m.cost ?? 0, cls: '', sub: '' },
    { label: '毛利', value: m.grossProfit ?? 0, cls: 'gross', sub: '毛利率 ' + pct(m.grossMargin) },
    { label: '营业利润', value: m.operatingProfit ?? 0, cls: 'operate', sub: '' },
    { label: '净利润', value: m.netProfit ?? 0, cls: 'net', sub: '净利率 ' + pct(m.netMargin) }
  ]
})

/** 后端比率已是百分数（40.00），无分母时为 null */
function pct(v?: number | null) {
  return v === null || v === undefined ? '—' : v.toFixed(2) + '%'
}

function money(v?: number | string | null) {
  if (v === null || v === undefined) return '—'
  return fmtMoney(v as number)
}

/** 负数标红（未映射损益里的费用类、亏损的小计） */
function numCls(v?: number) {
  return typeof v === 'number' && v < 0 ? 'neg' : ''
}

function rowClass({ row }: { row: ProfitStatement['rows'][number] }) {
  return row.subtotal ? 'subtotal-row' : ''
}

function quick(kind: 'month' | 'quarter' | 'year') {
  const now = new Date()
  const y = now.getFullYear()
  const m = now.getMonth()
  // 截止日不能晚于今天（后端硬校验），所以月末/年末都要被今天截断，否则一进页面就报错
  const cap = (d: Date) => (d.getTime() > now.getTime() ? now : d)
  let next: string[]
  if (kind === 'month') {
    next = [ymd(new Date(y, m, 1)), ymd(cap(new Date(y, m + 1, 0)))]
  } else if (kind === 'quarter') {
    const qStart = Math.floor(m / 3) * 3
    next = [ymd(new Date(y, qStart, 1)), ymd(cap(new Date(y, qStart + 3, 0)))]
  } else {
    next = [ymd(new Date(y, 0, 1)), ymd(cap(new Date(y, 11, 31)))]
  }
  range.value = next
  // 首屏必须把区间显式传下去：日期控件挂载时可能把 v-model 初值清空，
  // 只读 range.value 会导致第一次请求丢掉 from/to
  load(next)
}

const exporting = ref(false)

/** 导出（M92）：区间取当前页面同一份 range，空值交给后端默认 */
async function doExport() {
  const [from, to] = range.value || []
  exporting.value = true
  try {
    await downloadExcel('/v1/finance/reports/profit/export', { from, to },
      `利润表_${from || '本年初'}_${to || '今天'}.xlsx`)
  } finally { exporting.value = false }
}

async function load(explicit?: string[]) {
  loading.value = true
  try {
    const [from, to] = explicit || range.value || []
    report.value = await profitReport({ from, to }) as unknown as ProfitStatement
  } finally {
    loading.value = false
  }
}

onMounted(() => quick('month'))
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }

.unmapped { margin-top: 12px; }
.unmapped-list { margin-top: 6px; display: flex; flex-wrap: wrap; gap: 4px 16px; font-size: 12px; }
.unmapped-item { color: #606266; }

.metrics { display: grid; grid-template-columns: repeat(5, 1fr); gap: 16px; margin: 16px 0; }
.metric {
  padding: 12px 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  background: var(--el-fill-color-blank);
}
.metric .label { color: #909399; font-size: 13px; }
.metric .value { margin-top: 6px; font-size: 22px; font-weight: 600; font-variant-numeric: tabular-nums; }
.metric .sub { margin-top: 2px; color: #909399; font-size: 12px; }
.metric .gross { color: #67c23a; }
.metric .operate { color: var(--el-color-primary); }
.metric .net { color: #e6a23c; }

.stmt { margin-top: 4px; font-variant-numeric: tabular-nums; }
.stmt :deep(.subtotal-row) { background: var(--el-fill-color-light); }
.bold { font-weight: 600; }
.neg { color: var(--el-color-danger); }

.foot { margin-top: 10px; color: #909399; font-size: 12px; line-height: 1.6; }

@media (max-width: 1200px) {
  .metrics { grid-template-columns: repeat(3, 1fr); }
}
</style>
