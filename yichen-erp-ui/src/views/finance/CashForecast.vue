<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">预测基准日</span>
        <el-date-picker v-model="asOf" type="date" value-format="YYYY-MM-DD" placeholder="默认今天"
          :clearable="false" style="width: 150px" @change="reload" />
        <span class="field-label" style="margin-left: 8px">含逾期</span>
        <el-switch v-model="includeOverdue" size="small" @change="reload" />
        <span class="field-label" style="margin-left: 8px">明细范围</span>
        <el-select v-model="days" style="width: 120px" @change="reload">
          <el-option :value="30" label="30 天内" />
          <el-option :value="90" label="90 天内" />
          <el-option :value="180" label="180 天内" />
          <el-option :value="365" label="365 天内" />
          <el-option :value="3650" label="全部" />
        </el-select>
        <el-button :loading="loading" @click="reload">刷新</el-button>

        <span class="spacer" />
        <el-tag v-if="view?.asOf" size="small" type="info">基准日 {{ view.asOf }}</el-tag>
        <el-tag v-if="hasGap" size="small" type="danger">期末缺口 {{ money(gapAmount) }}</el-tag>
        <el-tag v-else-if="view" size="small" type="success">头寸为正</el-tag>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">起点余额</div>
          <div class="value">{{ money(view?.openingCash) }}</div>
          <div class="sub">现金及银行存款科目（is_cash）合计</div>
        </div>
        <div class="metric-card">
          <div class="label">未来流入</div>
          <div class="value">{{ money(view?.inflowTotal) }}</div>
          <div class="sub">未结应收 + 未动作应收票据</div>
        </div>
        <div class="metric-card">
          <div class="label">未来流出</div>
          <div class="value">{{ money(view?.outflowTotal) }}</div>
          <div class="sub">未结应付 + 已开未兑付应付票据</div>
        </div>
        <div class="metric-card">
          <div class="label">期末头寸</div>
          <div class="value" :class="hasGap ? 'neg' : 'pos'">{{ money(view?.positionEnd) }}</div>
          <div class="sub">起点 + 流入 − 流出（不含无到期日）</div>
        </div>
      </div>

      <el-alert v-if="hasGap" type="error" :closable="false" show-icon style="margin-top: 10px"
        :title="gapTitle" />

      <el-table :data="buckets" border size="small" style="margin-top: 12px">
        <el-table-column prop="bucketLabel" label="时间桶" width="130" />
        <el-table-column label="流入" width="130" align="right">
          <template #default="{ row }">{{ money(row.inflow) }}</template>
        </el-table-column>
        <el-table-column label="流出" width="130" align="right">
          <template #default="{ row }">{{ money(row.outflow) }}</template>
        </el-table-column>
        <el-table-column label="净额" width="130" align="right">
          <template #default="{ row }">
            <span :class="numClass(row.net)">{{ money(row.net) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="累计头寸" width="140" align="right">
          <template #default="{ row }">
            <span v-if="row.included" :class="numClass(row.position)">{{ money(row.position) }}</span>
            <span v-else class="muted">不计入</span>
          </template>
        </el-table-column>
        <el-table-column label="笔数（收 / 付）" width="130" align="center">
          <template #default="{ row }">{{ row.countIn || 0 }} / {{ row.countOut || 0 }}</template>
        </el-table-column>
        <el-table-column label="最早到期日" min-width="120">
          <template #default="{ row }">
            <span :class="row.firstDueDate ? '' : 'muted'">{{ row.firstDueDate || '—' }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">没有未结往来</span>
        </template>
      </el-table>

      <div class="split">
        <div class="half">
          <div class="card-title">起点余额构成</div>
          <el-table :data="accounts" border size="small">
            <el-table-column prop="code" label="科目" width="90" />
            <el-table-column prop="name" label="名称" min-width="120" />
            <el-table-column label="余额" width="130" align="right">
              <template #default="{ row }">{{ money(row.balance) }}</template>
            </el-table-column>
            <template #empty>
              <span class="muted">账上还没有现金类科目余额</span>
            </template>
          </el-table>
        </div>
        <div class="half">
          <div class="card-title">口径与提示</div>
          <ul class="notes">
            <li v-for="n in notes" :key="n">{{ n }}</li>
          </ul>
        </div>
      </div>

      <p class="footnote">
        起点余额取总账「现金及银行存款」科目；流入/流出只认<b>已成立</b>的债权债务，按到期日分桶，
        累计头寸为负即资金缺口。工资、房租、税金等未开单支出不在预测内——那属于经营预算，不该由系统猜。
      </p>
    </el-card>

    <el-card style="margin-top: 12px">
      <div class="toolbar" style="margin-bottom: 10px">
        <div class="card-title" style="margin-bottom: 0">逐笔明细</div>
        <span class="spacer" />
        <el-select v-model="typeFilter" style="width: 130px">
          <el-option value="" label="全部类型" />
          <el-option value="AR" label="未结应收" />
          <el-option value="AP" label="未结应付" />
          <el-option value="BR" label="应收票据" />
          <el-option value="BP" label="应付票据" />
        </el-select>
        <el-input v-model="keyword" placeholder="单号或往来单位" clearable style="width: 200px" />
      </div>
      <el-table v-loading="loading" :data="filteredItems" border size="small">
        <el-table-column label="类型" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="row.direction === 'IN' ? 'success' : 'warning'">
              {{ typeLabel(row.type) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="docNo" label="单号" width="170" show-overflow-tooltip />
        <el-table-column prop="partyName" label="往来单位" min-width="180" show-overflow-tooltip />
        <el-table-column prop="dueDate" label="到期日" width="110">
          <template #default="{ row }">
            <span :class="row.dueDate ? '' : 'muted'">{{ row.dueDate || '无' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="金额" width="130" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="方向" width="80" align="center">
          <template #default="{ row }">{{ row.direction === 'IN' ? '收' : '付' }}</template>
        </el-table-column>
        <el-table-column label="所属桶" width="120">
          <template #default="{ row }">{{ bucketLabel(row.bucketKey) }}</template>
        </el-table-column>
        <el-table-column label="逾期" width="90" align="right">
          <template #default="{ row }">
            <span :class="row.overdueDays > 0 ? 'neg' : 'muted'">
              {{ row.overdueDays > 0 ? `${row.overdueDays} 天` : '—' }}
            </span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">没有明细（或都被上面的筛选条件滤掉了）</span>
        </template>
      </el-table>
      <p v-if="view?.truncated" class="footnote">
        明细只展开到基准日后 {{ view.days }} 天或前 2000 笔；上面的汇总数字仍是全量。
      </p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { forecastCash, type CashForecast } from '@/api/finance'
import { money } from '@/utils/format'

/**
 * 资金计划（M143，未来现金头寸预测）。
 *
 * <p>回答一个问题：接下来一段时间钱够不够。口径是「已成立的债权债务按到期日排队」，
 * 起点是总账现金余额，累计为负就是缺口。工资/房租/税金不在内（后端固定文案，页面不自己造）。</p>
 *
 * <p>两个开关必须显式：①「含逾期」决定逾期应收应付是否进累计（桶内金额始终照列）；
 * ②「明细范围」只影响下面的明细表，卡片与桶表的汇总永远是全量。</p>
 */
const asOf = ref(today())
const includeOverdue = ref(true)
const days = ref(90)
const loading = ref(false)
const view = ref<CashForecast | null>(null)
const typeFilter = ref('')
const keyword = ref('')

const buckets = computed(() => view.value?.buckets || [])
const accounts = computed(() => view.value?.accounts || [])
const notes = computed(() => view.value?.notes || [])
const hasGap = computed(() => (view.value?.gaps?.length || 0) > 0)
const gapAmount = computed(() => {
  const gaps = view.value?.gaps || []
  return gaps.reduce((max, g) => Math.max(max, Number(g.shortfall || 0)), 0)
})
const gapTitle = computed(() => {
  const first = (view.value?.gaps || [])[0]
  if (!first) return ''
  return `资金缺口：「${first.bucketLabel}」桶从 ${first.firstDueDate || '该期间'} 起缺 ${money(first.shortfall)}，需提前安排回款或融资`
})
const filteredItems = computed(() => {
  const list = view.value?.items || []
  const kw = keyword.value.trim().toLowerCase()
  return list.filter((i) => {
    if (typeFilter.value && i.type !== typeFilter.value) return false
    if (!kw) return true
    const text = `${i.docNo || ''} ${i.partyName || ''}`.toLowerCase()
    return text.includes(kw)
  })
})

function today() {
  const d = new Date()
  const m = `${d.getMonth() + 1}`.padStart(2, '0')
  const day = `${d.getDate()}`.padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

async function reload() {
  loading.value = true
  try {
    view.value = await forecastCash({
      asOf: asOf.value || undefined,
      includeOverdue: includeOverdue.value,
      days: days.value
    })
  } catch {
    // 出错文案由 request 拦截器统一弹（页面再弹会双条）；
    // 这里必须 catch：不捕获会变成未处理的 promise rejection，控制台报 pageerror。
    // 保留上一次结果，用户改回合法基准日即恢复。
  } finally {
    loading.value = false
  }
}

function typeLabel(type?: string) {
  if (type === 'AR') return '未结应收'
  if (type === 'AP') return '未结应付'
  if (type === 'BR') return '应收票据'
  if (type === 'BP') return '应付票据'
  return type || '—'
}

function bucketLabel(key?: string) {
  const hit = (view.value?.buckets || []).find((b) => b.bucketKey === key)
  return hit?.bucketLabel || key || '—'
}

function numClass(v?: number | null) {
  return Number(v || 0) < 0 ? 'neg' : ''
}

onMounted(reload)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.toolbar .spacer {
  flex: 1 1 auto;
}
.field-label {
  color: var(--el-text-color-regular);
  font-size: 13px;
}
.card-title {
  font-size: 14px;
  font-weight: 600;
  margin-bottom: 10px;
}
.metrics {
  display: flex;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.metric-card {
  flex: 1 1 180px;
  padding: 10px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  background: var(--el-bg-color);
}
.metric-card .label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
.metric-card .value {
  font-size: 22px;
  font-weight: 600;
  margin: 4px 0;
  font-variant-numeric: tabular-nums;
}
.metric-card .sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.split {
  display: flex;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.split .half {
  flex: 1 1 380px;
  min-width: 320px;
}
.notes {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  line-height: 1.7;
}
.footnote {
  margin-top: 10px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.7;
}
.muted {
  color: var(--el-text-color-secondary);
}
.neg {
  color: var(--el-color-danger);
  font-weight: 600;
}
.pos {
  color: var(--el-color-success);
}
</style>
