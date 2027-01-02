<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">所属期间</span>
        <el-date-picker v-model="period" type="month" value-format="YYYY-MM" placeholder="默认本月"
          :clearable="false" style="width: 140px" @change="reload()" />
        <el-button type="primary" :loading="loading" @click="reload()">刷新</el-button>
        <span class="spacer" />
        <el-tag size="small" :type="periodTagType">{{ periodStatusText }}</el-tag>
        <el-tag v-if="view" size="small" :type="view.docConsistent ? 'success' : 'warning'">
          {{ view.docConsistent ? '账载与单据一致' : '账载与单据有差额' }}
        </el-tag>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">销项净额</div>
          <div class="value">{{ money(view?.outputNet) }}</div>
          <div class="sub">销项 {{ money(view?.outputTax) }} − 退货冲减 {{ money(view?.outputReverse) }}</div>
        </div>
        <div class="metric-card">
          <div class="label">进项净额</div>
          <div class="value">{{ money(view?.inputNet) }}</div>
          <div class="sub">进项 {{ money(view?.inputTax) }} − 退货冲减 {{ money(view?.inputReverse) }}</div>
        </div>
        <div class="metric-card">
          <div class="label">上期留抵</div>
          <div class="value">{{ money(view?.openingCredit) }}</div>
          <div class="sub">2221 各明细科目在本期之前借方净额</div>
        </div>
        <div class="metric-card">
          <div class="label">本期应纳</div>
          <div class="value" :class="numClass(view?.payable)">{{ money(view?.payable) }}</div>
          <div class="sub">销项净额 − 进项净额 − 上期留抵</div>
        </div>
        <div class="metric-card">
          <div class="label">期末留抵</div>
          <div class="value">{{ money(view?.closingCredit) }}</div>
          <div class="sub">应纳为负时转成留抵，下期继续抵</div>
        </div>
      </div>

      <el-alert v-if="view && !view.docConsistent" type="warning" :closable="false" show-icon
        style="margin-top: 12px" title="账载与单据不一致（主表读凭证、附表读单据，差额照列不抹平）">
        <template #default>
          <p class="alert-text">
            销项差额 {{ money(view.docDiffOutput) }}、进项差额 {{ money(view.docDiffInput) }}。
            常见原因：① 未拆税的历史单据行（见下方清单，税额无从取数）；② 手工调账凭证只改了账没改单；
            ③ 退货单尚未审核记账。差额是诊断信号，不是要抹平的误差。
          </p>
        </template>
      </el-alert>

      <div class="card-title" style="margin-top: 16px">按税率分档（取自单据行快照，不是物料当前税率）</div>
      <el-table :data="rows" border size="small">
        <el-table-column label="方向" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.direction === 'OUTPUT' ? 'warning' : 'success'">
              {{ row.direction === 'OUTPUT' ? '销项' : '进项' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="税率" width="100" align="right">
          <template #default="{ row }">{{ rateText(row.taxRate) }}</template>
        </el-table-column>
        <el-table-column prop="lineCount" label="行数" width="80" align="right" />
        <el-table-column label="不含税金额" width="140" align="right">
          <template #default="{ row }">{{ money(row.netAmount) }}</template>
        </el-table-column>
        <el-table-column label="税额" width="140" align="right">
          <template #default="{ row }">{{ money(row.taxAmount) }}</template>
        </el-table-column>
        <el-table-column label="价税合计" width="160" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="占主表净额" min-width="160" align="right">
          <template #default="{ row }">
            <span class="muted">{{ shareText(row) }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">本期没有已拆税的单据行</span>
        </template>
      </el-table>

      <div class="card-title" style="margin-top: 16px">未拆税的历史单据行（只统计金额，不计税额）</div>
      <el-table :data="historyRows" border size="small">
        <el-table-column label="方向" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.direction === 'OUTPUT' ? 'warning' : 'success'">
              {{ row.direction === 'OUTPUT' ? '销项' : '进项' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="单据" width="140">
          <template #default="{ row }">{{ docTypeText(row.docType) }}</template>
        </el-table-column>
        <el-table-column prop="lineCount" label="行数" width="80" align="right" />
        <el-table-column label="金额" width="150" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="说明" min-width="200">
          <template #default>
            <span class="muted">缺税率 / 税额，不可反推</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">没有未拆税的历史行</span>
        </template>
      </el-table>

      <p v-if="historyCount > 0" class="footnote">
        合计 {{ historyCount }} 行 / {{ money(historyAmount) }}。M144 价税分离之前入账的行没有税率与税额，
        账上按含税价全额进存货或成本，申报时不可反推，需按当期可抵扣凭证口径单独确定。
      </p>

      <div class="card-title" style="margin-top: 16px">口径说明</div>
      <ul class="notes">
        <li>主表取 <b>2221-01 进项税额</b> / <b>2221-02 销项税额</b> 的已过账凭证行：销项净额 = 贷 − 借，进项净额 = 借 − 贷。</li>
        <li>退货单审核后做反向分录，自动冲减销项 / 进项；<b>期末结转</b>（转出未交增值税）的凭证不计入申报数。</li>
        <li>应纳 = 销项净额 − 进项净额 − 上期留抵；负数即期末留抵，结转到下期继续抵，不生成应收退税。</li>
        <li>附表金额来自销售出库 / 销售退货 / 采购入库 / 采购退货的明细行，税率取行上的快照。</li>
        <li>本页只出底稿，不生成申报表文件，也不写任何凭证。</li>
      </ul>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { vatFiling, type VatFiling, type VatRateRow } from '@/api/finance'
import { money } from '@/utils/format'

/**
 * 增值税申报底稿（M147）。
 *
 * <p>回答一个问题：这个月该交多少增值税。账载口径（凭证 2221-01/02）与单据口径（四类明细行）
 * 并列展示，差额不抹平——它就是在提示「有一边的数据不完整」。</p>
 *
 * <p>期间状态只做提示（NONE 表示还没建期间行），不阻止出数：报表是读历史，不是记账动作。</p>
 */
const period = ref(currentPeriod())
const loading = ref(false)
const view = ref<VatFiling | null>(null)

const rows = computed(() => view.value?.rows || [])
const historyRows = computed(() => view.value?.historyRows || [])
const historyCount = computed(() => view.value?.historyCount || 0)
const historyAmount = computed(() => view.value?.historyAmount || 0)

const periodStatusText = computed(() => {
  const status = view.value?.periodStatus
  if (status === 'OPEN') return `期间 ${view.value?.period} 开放`
  if (status === 'CLOSED') return `期间 ${view.value?.period} 已关账`
  if (status === 'NONE') return `期间 ${view.value?.period} 未建期间行`
  return '—'
})
const periodTagType = computed(() => {
  const status = view.value?.periodStatus
  if (status === 'CLOSED') return 'info'
  if (status === 'NONE') return 'warning'
  return 'success'
})

function currentPeriod() {
  const d = new Date()
  return `${d.getFullYear()}-${`${d.getMonth() + 1}`.padStart(2, '0')}`
}

async function reload() {
  loading.value = true
  try {
    // 坑 68：value-format 的月份选择器挂载会回写一次 v-model，初值要显式传参，不读当前 ref
    view.value = await vatFiling(period.value || undefined)
  } catch {
    // 错误提示由 request 拦截器统一弹；这里必须 catch，否则变未处理 rejection
  } finally {
    loading.value = false
  }
}

function rateText(rate?: number) {
  if (rate === undefined || rate === null) return '未拆税'
  return `${(Number(rate) * 100).toFixed(2)}%`
}

function shareText(row: VatRateRow) {
  const base = row.direction === 'OUTPUT' ? view.value?.outputNet : view.value?.inputNet
  const tax = Number(row.taxAmount || 0)
  if (!base) return '—'
  return `${((tax / Number(base)) * 100).toFixed(1)}%`
}

function docTypeText(type?: string) {
  if (type === 'SD') return '销售出库'
  if (type === 'SR') return '销售退货'
  if (type === 'PR') return '采购入库'
  if (type === 'PT') return '采购退货'
  return type || '—'
}


function numClass(v?: number | null) {
  return Number(v || 0) < 0 ? 'neg' : ''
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
.alert-text {
  margin: 0;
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
</style>
