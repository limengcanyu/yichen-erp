<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">所属期间</span>
        <el-date-picker v-model="period" type="month" value-format="YYYY-MM" placeholder="默认本月"
          :clearable="false" style="width: 140px" @change="reload()" />
        <span class="field-label" style="margin-left: 8px">城建税率</span>
        <el-select v-model="cityRate" style="width: 150px" @change="reload()">
          <el-option label="沿用上次（默认 7%）" value="" />
          <el-option label="市区 7%" :value="0.07" />
          <el-option label="县城 / 镇 5%" :value="0.05" />
          <el-option label="其他 1%" :value="0.01" />
        </el-select>
        <el-button :loading="loading" @click="reload()">刷新</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canGenerate" @click="doGenerate">
          计提附加税费
        </el-button>
        <span class="spacer" />
        <el-tag size="small" :type="periodTagType">{{ periodStatusText }}</el-tag>
        <el-tag v-if="preview?.existingDocNo" size="small" type="success">已计提 {{ preview.existingDocNo }}</el-tag>
      </div>

      <div class="rate-hint">
        <span class="muted">
          默认税率来自税率配置：城建 {{ rateText(cityRateFromConfig) }} / 教育 {{ rateText(eduRate) }} /
          地方 {{ rateText(localEduRate) }}<template v-if="rateLabel">（{{ rateLabel }}）</template>
        </span>
        <el-button link type="primary" @click="goRate">去设置</el-button>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">销项净额</div>
          <div class="value">{{ money(preview?.outputNet) }}</div>
          <div class="sub">来自增值税申报底稿</div>
        </div>
        <div class="metric-card">
          <div class="label">进项净额</div>
          <div class="value">{{ money(preview?.inputNet) }}</div>
          <div class="sub">来自增值税申报底稿</div>
        </div>
        <div class="metric-card">
          <div class="label">上期留抵</div>
          <div class="value">{{ money(preview?.openingCredit) }}</div>
          <div class="sub">先抵留抵再算基数</div>
        </div>
        <div class="metric-card">
          <div class="label">本期应纳增值税</div>
          <div class="value" :class="numClass(preview?.payable)">{{ money(preview?.payable) }}</div>
          <div class="sub">{{ Number(preview?.payable || 0) < 0 ? '负数即留抵，本期不计提' : '即附加税费的计税基数' }}</div>
        </div>
        <div class="metric-card">
          <div class="label">本期附加税费合计</div>
          <div class="value">{{ money(preview?.totalAmount) }}</div>
          <div class="sub">城建 + 教育费附加 + 地方教育附加</div>
        </div>
      </div>

      <el-alert v-if="preview?.periodClosed" type="warning" :closable="false" show-icon style="margin-top: 12px"
        title="本期已关账" description="关账后不能再计提或作废；如需调整，请先在「会计期间」反关账。" />

      <el-alert v-if="preview?.skipped && !preview?.periodClosed" type="info" :closable="false" show-icon
        style="margin-top: 12px" :title="preview.reason || '本期无需计提'" />

      <el-alert v-if="preview?.existingDocNo" type="info" :closable="false" show-icon style="margin-top: 12px"
        :title="`本期已有有效计提单 ${preview.existingDocNo}`"
        description="同一期间只允许一张有效单。如需按新基数重提，请先作废原单（红冲凭证）再重新计提。" />

      <div class="card-title" style="margin-top: 16px">三项税额（各自四舍五入到分后再相加）</div>
      <el-table :data="taxRows" border size="small" show-summary :summary-method="summary" style="width: 640px">
        <el-table-column prop="name" label="项目" width="200" />
        <el-table-column label="税率" width="100" align="right">
          <template #default="{ row }">{{ rateText(row.rate) }}</template>
        </el-table-column>
        <el-table-column label="应交金额" width="160" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="应交科目" min-width="160">
          <template #default="{ row }"><span class="muted">{{ row.subject }}</span></template>
        </el-table-column>
      </el-table>

      <div class="card-title" style="margin-top: 16px">计提台账</div>
      <el-table v-loading="histLoading" :data="history" border size="small">
        <el-table-column prop="docNo" label="单号" width="146" />
        <el-table-column prop="period" label="期间" width="90" />
        <el-table-column prop="asOfDate" label="基准日" width="110" />
        <el-table-column label="计税基数" width="118" align="right">
          <template #default="{ row }">{{ money(row.baseAmount) }}</template>
        </el-table-column>
        <el-table-column label="城建税" width="108" align="right">
          <template #default="{ row }">{{ money(row.cityTax) }}</template>
        </el-table-column>
        <el-table-column label="教育费附加" width="110" align="right">
          <template #default="{ row }">{{ money(row.eduTax) }}</template>
        </el-table-column>
        <el-table-column label="地方教育附加" width="112" align="right">
          <template #default="{ row }">{{ money(row.localEduTax) }}</template>
        </el-table-column>
        <el-table-column label="合计" width="106" align="right">
          <template #default="{ row }">{{ money(row.totalAmount) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="86">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'POSTED' ? 'success' : 'info'">
              {{ row.status === 'POSTED' ? '已计提' : '已作废' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作 / 作废日期" width="132" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 'POSTED'" link type="danger"
              :disabled="preview?.periodClosed" @click="doReverse(row)">作废</el-button>
            <span v-else class="muted">{{ row.reversedDate || '—' }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">还没有计提单</span>
        </template>
      </el-table>

      <div class="card-title" style="margin-top: 16px">口径说明</div>
      <ul class="notes">
        <li>计税基数取 <b>增值税申报底稿</b> 的本期应纳额（正数部分），两项对的是同一个数，不各算一遍。</li>
        <li>城建税 7%（市区）/ 5%（县城、镇）/ 1%（其他）；教育费附加 3%、地方教育附加 2%，三项税率随单据落快照。</li>
        <li>三项<b>各自</b>四舍五入到分再相加，不是「基数 × 合计税率」一次取整——后者会让合计与明细差 1 分。</li>
        <li>计提凭证：借 <b>6403 税金及附加</b>（合计 1 行）/ 贷 <b>2221-03、2221-04、2221-05</b>（各 1 行）。</li>
        <li>留抵月份（应纳 ≤ 0）不建单不出凭证；同一期间只允许一张有效单，反计提会红冲原凭证。</li>
        <li>本页不做消费税、小规模减免与缴税凭证。</li>
      </ul>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import {
  surchargeGenerate, surchargeList, surchargePreview, surchargeRateGet, surchargeReverse,
  type SurchargePreview, type SurchargeRate, type SurchargeRow
} from '@/api/finance'
import { money } from '@/utils/format'

/**
 * 附加税费计提（M148）。
 *
 * <p>回答一个问题：这个月增值税之外，城建税与两项教育费附加该记多少。基数直接读 M147 的应纳额，
 * 所以页面把销项 / 进项 / 留抵三张卡一起摆出来——用户能自己看出基数是怎么来的。</p>
 *
 * <p>留抵月份不是错误：接口返回 <code>skipped</code> + 原因，页面用浅色提示而不是红色报警。</p>
 */
const period = ref(currentPeriod())
const cityRate = ref<number | ''>('')
const loading = ref(false)
const saving = ref(false)
const preview = ref<SurchargePreview | null>(null)
const history = ref<SurchargeRow[]>([])
const histLoading = ref(false)
const router = useRouter()

/** 税率配置（M149）：只用来在顶上说明「这些默认值是哪来的」，本页计算仍走后端 */
const rate = ref<SurchargeRate | null>(null)
const cityRateFromConfig = computed(() => Number(rate.value?.cityRate ?? 0.07))
const eduRate = computed(() => Number(rate.value?.eduRate ?? 0.03))
const localEduRate = computed(() => Number(rate.value?.localEduRate ?? 0.02))
const rateLabel = computed(() => (rate.value?.configured ? '' : '尚未配置，用系统默认'))

const taxRows = computed(() => {
  const p = preview.value
  return [
    { name: '城市维护建设税', rate: p?.cityRate, amount: p?.cityTax, subject: '2221-03' },
    { name: '教育费附加', rate: p?.eduRate, amount: p?.eduTax, subject: '2221-04' },
    { name: '地方教育附加', rate: p?.localEduRate, amount: p?.localEduTax, subject: '2221-05' }
  ]
})

const canGenerate = computed(() => {
  const p = preview.value
  return !!p && !p.skipped && !p.periodClosed && !p.existingDocNo && !saving.value
})

const periodStatusText = computed(() => {
  const p = preview.value
  if (!p) return '—'
  if (p.periodClosed) return `期间 ${p.period} 已关账`
  if (p.skipped) return `期间 ${p.period} 无需计提`
  return `期间 ${p.period} 开放`
})
const periodTagType = computed(() => {
  const p = preview.value
  if (p?.periodClosed) return 'info'
  if (p?.skipped) return 'warning'
  return 'success'
})

function currentPeriod() {
  const d = new Date()
  return `${d.getFullYear()}-${`${d.getMonth() + 1}`.padStart(2, '0')}`
}

function rateParams() {
  return cityRate.value === '' ? {} : { cityRate: Number(cityRate.value) }
}

async function reload() {
  loading.value = true
  try {
    // 坑 68：月份选择器挂载会回写 v-model，初值一律显式传参，不读当前 ref
    preview.value = await surchargePreview({ period: period.value || undefined, ...rateParams() })
    rate.value = await surchargeRateGet()
    await loadHistory()
  } catch {
    // 错误提示由 request 拦截器统一弹
  } finally {
    loading.value = false
  }
}

/** 税率配置在「税款缴纳」页（M149），这里只给一个入口，不在两个页面各写一份配置弹窗 */
function goRate() {
  router.push('/finance/tax-payment')
}

async function loadHistory() {
  histLoading.value = true
  try {
    const res = await surchargeList({ period: period.value || undefined, pageNum: 1, pageSize: 20 })
    history.value = res?.records || []
  } finally {
    histLoading.value = false
  }
}

async function doGenerate() {
  const p = preview.value
  if (!p) return
  await ElMessageBox.confirm(
    `将按应纳增值税 ${money(p.baseAmount)} 计提 ${money(p.totalAmount)}`
      + `（城建 ${money(p.cityTax)} / 教育 ${money(p.eduTax)} / 地方 ${money(p.localEduTax)}），并生成凭证。继续？`,
    '计提确认', { type: 'warning' })
  saving.value = true
  try {
    const doc = await surchargeGenerate({ period: period.value || undefined, ...rateParams() })
    if (doc?.skipped) {
      ElMessage.info(doc.reason || '本期无需计提')
    } else {
      ElMessage.success(`已计提 ${doc.docNo}，凭证 ${doc.voucherNo || '—'}`)
    }
    await reload()
  } finally {
    saving.value = false
  }
}

async function doReverse(row: SurchargeRow) {
  if (!row.id) return
  const { value } = await ElMessageBox.prompt('作废原因（可不填）', `作废 ${row.docNo}`, {
    type: 'warning', inputPlaceholder: '例如：应纳额补录后重提'
  })
  saving.value = true
  try {
    await surchargeReverse(row.id, value || undefined)
    ElMessage.success('已作废并红冲')
    await reload()
  } finally {
    saving.value = false
  }
}

function rateText(rate?: number) {
  if (rate === undefined || rate === null) return '—'
  return `${(Number(rate) * 100).toFixed(2)}%`
}

function numClass(v?: number | null) {
  return Number(v || 0) < 0 ? 'neg' : ''
}

function summary({ data }: { data: Array<{ amount?: number }> }) {
  const total = data.reduce((s, r) => s + Number(r.amount || 0), 0)
  return ['合计', '', money(total), '']
}

onMounted(() => reload())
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
.rate-hint {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
  font-size: 13px;
}
.metrics {
  display: flex;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.metric-card {
  flex: 1 1 170px;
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
.notes {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  line-height: 1.7;
}
.muted {
  color: var(--el-text-color-secondary);
}
.neg {
  color: var(--el-color-danger);
  font-weight: 600;
}
</style>
