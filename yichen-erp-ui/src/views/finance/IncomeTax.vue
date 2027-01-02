<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">所属期间</span>
        <el-date-picker v-model="period" type="month" value-format="YYYY-MM" placeholder="默认本月"
          :clearable="false" style="width: 140px" @change="reload()" />
        <span class="field-label" style="margin-left: 8px">所得税率</span>
        <el-select v-model="rateChoice" style="width: 190px" @change="onRateChange">
          <el-option label="法定 25%" :value="0.25" />
          <el-option label="小微 10%（年应纳税所得额 ≤ 300 万）" :value="0.1" />
          <el-option label="小微 5%" :value="0.05" />
          <el-option label="沿用上一张单的税率" value="" />
        </el-select>
        <span class="field-label" style="margin-left: 8px">季度</span>
        <span class="quarter-text">{{ preview?.quarter || '—' }}</span>
        <el-button :loading="loading" @click="reload()">刷新</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canGenerate" @click="doGenerate">
          计提预缴
        </el-button>
        <span class="spacer" />
        <el-tag size="small" :type="periodTagType">{{ periodStatusText }}</el-tag>
        <el-tag v-if="preview?.existingDocNo" size="small" type="success">已预缴 {{ preview.existingDocNo }}</el-tag>
      </div>

      <el-alert v-if="preview?.periodClosed" type="warning" :closable="false" show-icon style="margin-top: 12px"
        title="该期间已关账，不能计提所得税预缴" />
      <el-alert v-else-if="preview?.skipped" type="info" :closable="false" show-icon style="margin-top: 12px"
        :title="preview?.reason || '本次无需预缴'" />

      <div class="metrics">
        <div class="metric-card">
          <div class="label">本年累计利润总额</div>
          <div class="value" :class="numClass(preview?.yearProfit)">{{ money(preview?.yearProfit) }}</div>
          <div class="sub">取利润表「三、利润总额」，不是另一套算法</div>
        </div>
        <div class="metric-card">
          <div class="label">年累计应纳税额</div>
          <div class="value">{{ money(preview?.taxAmount) }}</div>
          <div class="sub">max(0, 利润) × 税率 {{ rateText(preview?.taxRate) }}</div>
        </div>
        <div class="metric-card">
          <div class="label">本年已预缴</div>
          <div class="value">{{ money(preview?.provisionedBefore) }}</div>
          <div class="sub">本年有效预缴单合计</div>
        </div>
        <div class="metric-card">
          <div class="label">本次应预缴</div>
          <div class="value">{{ money(preview?.currentAmount) }}</div>
          <div class="sub">年累计应纳 − 本年已预缴</div>
        </div>
        <div class="metric-card">
          <div class="label">应交所得税余额（2221-07）</div>
          <div class="value">{{ money(preview?.payableBalance) }}</div>
          <div class="sub">已计提未缴纳；缴纳到「税款缴纳」页面</div>
        </div>
      </div>

      <div class="formula">
        <span class="muted">
          本次应预缴 = 本年累计应纳税额 {{ money(preview?.taxAmount) }} − 本年已预缴
          {{ money(preview?.provisionedBefore) }} = <b>{{ money(preview?.currentAmount) }}</b>
          ｜ 计税基数（税基）{{ money(preview?.taxableProfit) }}，预缴基准日 {{ preview?.asOfDate || '—' }}
        </span>
      </div>

      <div class="card-title" style="margin-top: 16px">预缴台账</div>
      <el-table v-loading="loading" :data="history" border size="small">
        <el-table-column prop="docNo" label="单号" min-width="146" />
        <el-table-column prop="quarter" label="季度" width="76" />
        <el-table-column prop="asOfDate" label="预缴日" width="104" />
        <el-table-column label="本年累计利润" width="116" align="right">
          <template #default="{ row }">{{ money(row.yearProfit) }}</template>
        </el-table-column>
        <el-table-column label="税率" width="72" align="right">
          <template #default="{ row }">{{ rateText(row.taxRate) }}</template>
        </el-table-column>
        <el-table-column label="年累计应纳" width="116" align="right">
          <template #default="{ row }">{{ money(row.taxAmount) }}</template>
        </el-table-column>
        <el-table-column label="本次预缴" width="110" align="right">
          <template #default="{ row }">{{ money(row.currentAmount) }}</template>
        </el-table-column>
        <el-table-column label="凭证号" width="152">
          <template #default="{ row }"><span class="muted">{{ row.voucherNo || '—' }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="78">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'POSTED' ? 'success' : 'info'">
              {{ row.status === 'POSTED' ? '已预缴' : '已作废' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作 / 作废日期" width="120" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 'POSTED'" link type="danger"
              :disabled="preview?.periodClosed" @click="doReverse(row)">作废</el-button>
            <span v-else class="muted">{{ row.reversedDate || '—' }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">还没有做过所得税预缴</span>
        </template>
      </el-table>

      <div class="card-title" style="margin-top: 16px">口径说明</div>
      <ul class="notes">
        <li><b>基数</b>：本年 1 月 1 日至预缴基准日的利润总额，直接取利润表，不自己算收入减成本——两处各算一次必然分叉。</li>
        <li><b>按季累计</b>：季度预缴申报的是「本年累计应纳」，本次应预缴 = 年累计应纳 − 本年已预缴。按「本季利润 × 税率」算会在第二季度把第一季的利润重复计一遍。</li>
        <li><b>亏损不预缴</b>：利润总额为负或为 0 时不建单、不出凭证；本年累计已缴足时也不建单。</li>
        <li><b>税率随单快照</b>：默认 25%，小微可改 5% / 10%；改税率不影响已出单据，退款重算要作废原单重提。</li>
        <li><b>凭证</b>：借 6801 所得税费用 / 贷 2221-07 应交企业所得税；这是利润表「减：所得税费用」行的唯一记账来源。</li>
        <li><b>缴纳</b>：不在这里做，到「税款缴纳」页面按第五项「所得税」缴，冲 2221-07；两个缴纳入口会让「本期已缴多少」出现两个数。</li>
        <li><b>关账检查</b>：季末月会核对「年累计应纳是否已预缴足」，差额超过 1 分就提示，可填原因放行；非季末月不判。</li>
      </ul>
    </el-card>
  </div>
</template>

<script setup lang="ts">
/**
 * 企业所得税季度预缴（M150）。
 *
 * <p>页面上只有一件事：把「本年累计利润总额 × 税率 − 已预缴」算清楚，让财务点一下出凭证。
 * 三块内容：<b>预缴预览</b>（利润、应纳、已预缴、本次）、<b>预缴台账</b>（含作废）、<b>口径说明</b>。</p>
 *
 * <p>为什么缴纳不在这里：M149 的税款缴纳页已经有一张缴款单能承接多个税种，再加一个缴纳入口
 * 就会出现「本期已缴多少」的两个数（坑 62）。这里只做计提（借 6801 / 贷 2221-07）。</p>
 */
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  incomeTaxGenerate, incomeTaxList, incomeTaxPreview, incomeTaxReverse,
  type IncomeTaxPreview, type IncomeTaxRow
} from '@/api/finance'

const period = ref(currentPeriod())
const rateChoice = ref<number | ''>('')
const loading = ref(false)
const saving = ref(false)
const preview = ref<IncomeTaxPreview | null>(null)
const history = ref<IncomeTaxRow[]>([])

const canGenerate = computed(() => {
  const p = preview.value
  return !!p && !p.skipped && !p.periodClosed && !p.existingDocNo && !saving.value
})

const periodStatusText = computed(() => {
  const p = preview.value
  if (!p) return '—'
  if (p.periodClosed) return `期间 ${p.period} 已关账`
  if (p.existingDocNo) return `${p.quarter} 已预缴`
  if (p.skipped) return '本次无需预缴'
  return `${p.quarter} 可预缴`
})
const periodTagType = computed(() => {
  const p = preview.value
  if (p?.periodClosed) return 'info'
  if (p?.existingDocNo) return 'success'
  if (p?.skipped) return 'warning'
  return 'success'
})

function currentPeriod() {
  const d = new Date()
  return `${d.getFullYear()}-${`${d.getMonth() + 1}`.padStart(2, '0')}`
}

function money(v?: number | null) {
  const n = Number(v || 0)
  return n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

function rateText(v?: number | null) {
  const n = Number(v || 0)
  return `${(n * 100).toFixed(2).replace(/\.00$/, '')}%`
}

function numClass(v?: number | null) {
  return Number(v || 0) < 0 ? 'neg' : ''
}

async function reload(next?: string) {
  loading.value = true
  try {
    // 坑 68：月份选择器挂载会回写 v-model，初值一律显式传参，不读当前 ref
    const key = next || period.value || undefined
    preview.value = await incomeTaxPreview({ period: key, ...rateParams() })
    const page = await incomeTaxList({ period: key, pageNum: 1, pageSize: 20 })
    history.value = page?.records || []
  } catch {
    // 错误提示由 request 拦截器统一弹
  } finally {
    loading.value = false
  }
}

function rateParams() {
  return rateChoice.value === '' ? {} : { taxRate: Number(rateChoice.value) }
}

function onRateChange() {
  reload()
}

async function doGenerate() {
  const p = preview.value
  if (!p) return
  await ElMessageBox.confirm(
    `将按 ${p.quarter} 本年累计利润 ${money(p.yearProfit)} × 税率 ${rateText(p.taxRate)}`
      + ` 预缴所得税 ${money(p.currentAmount)}，并生成凭证（借 6801 / 贷 2221-07）。继续？`,
    '所得税预缴确认', { type: 'warning' })
  saving.value = true
  try {
    const doc = await incomeTaxGenerate({
      period: period.value || undefined,
      ...rateParams()
    })
    if (doc?.id) {
      ElMessage.success(`已预缴 ${doc.docNo}，凭证 ${doc.voucherNo || '—'}`)
    } else {
      ElMessage.info(doc?.remark || '本次无需预缴')
    }
    await reload()
  } finally {
    saving.value = false
  }
}

async function doReverse(row: IncomeTaxRow) {
  if (!row.id) return
  const { value } = await ElMessageBox.prompt('作废原因（可不填）', `作废 ${row.docNo}`, {
    type: 'warning', inputPlaceholder: '例如：利润表补录后重算'
  })
  saving.value = true
  try {
    await incomeTaxReverse(row.id, value || undefined)
    ElMessage.success('已作废并红冲')
    await reload()
  } finally {
    saving.value = false
  }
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
.quarter-text {
  font-weight: 600;
  color: var(--el-color-primary);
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
.formula {
  margin-top: 10px;
  font-size: 13px;
  line-height: 1.7;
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
}
</style>
