<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">所属期间</span>
        <el-date-picker v-model="period" type="month" value-format="YYYY-MM" placeholder="默认本月"
          :clearable="false" style="width: 140px" @change="reload()" />
        <el-button :loading="loading" @click="reload()">刷新</el-button>
        <el-button type="primary" :loading="busy" :disabled="!canTransfer" @click="doTransfer">
          增值税月末结转
        </el-button>
        <el-button @click="openRate">税率配置</el-button>
        <span class="spacer" />
        <el-tag size="small" :type="periodTagType">{{ periodStatusText }}</el-tag>
        <el-tag v-if="transfer?.existingDocNo" size="small" type="success">已结转 {{ transfer.existingDocNo }}</el-tag>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">销项净额</div>
          <div class="value">{{ money(transfer?.outputNet) }}</div>
          <div class="sub">来自增值税申报底稿</div>
        </div>
        <div class="metric-card">
          <div class="label">进项净额</div>
          <div class="value">{{ money(transfer?.inputNet) }}</div>
          <div class="sub">来自增值税申报底稿</div>
        </div>
        <div class="metric-card">
          <div class="label">本期应纳增值税</div>
          <div class="value" :class="numClass(transfer?.payable)">{{ money(transfer?.payable) }}</div>
          <div class="sub">{{ Number(transfer?.payable || 0) < 0 ? '负数即留抵，转入 2221-06 借方' : '即将转入 2221-06 未交增值税' }}</div>
        </div>
        <div class="metric-card">
          <div class="label">未交增值税余额</div>
          <div class="value">{{ money(payment?.vatBalance) }}</div>
          <div class="sub">2221-06 当前贷方余额</div>
        </div>
        <div class="metric-card">
          <div class="label">本期已缴合计</div>
          <div class="value">{{ money(payment?.paidTotal) }}</div>
          <div class="sub">含增值税、附加税与所得税</div>
        </div>
      </div>

      <el-alert v-if="transfer?.periodClosed" type="warning" :closable="false" show-icon style="margin-top: 12px"
        title="本期已关账" description="关账后不能再结转或缴纳；如需调整，请先在「会计期间」反关账。" />

      <el-alert v-if="transfer?.skipped && !transfer?.periodClosed" type="info" :closable="false" show-icon
        style="margin-top: 12px" :title="transfer.reason || '本期无需结转'" />

      <el-alert v-if="transfer?.existingDocNo" type="info" :closable="false" show-icon style="margin-top: 12px"
        :title="`本期已有有效结转单 ${transfer.existingDocNo}`"
        description="同一期间只允许一张有效结转单。如需按新底稿重转，请先作废原单（红冲凭证）再重新结转。" />

      <div class="card-title" style="margin-top: 16px">结转台账</div>
      <el-table v-loading="busy" :data="transfers" border size="small">
        <el-table-column prop="docNo" label="单号" min-width="146" />
        <el-table-column prop="period" label="期间" width="90" />
        <el-table-column prop="asOfDate" label="结转日" width="110" />
        <el-table-column label="销项净额" width="118" align="right">
          <template #default="{ row }">{{ money(row.outputNet) }}</template>
        </el-table-column>
        <el-table-column label="进项净额" width="118" align="right">
          <template #default="{ row }">{{ money(row.inputNet) }}</template>
        </el-table-column>
        <el-table-column label="转入 2221-06" width="130" align="right">
          <template #default="{ row }">
            <span :class="numClass(row.payable)">{{ money(row.payable) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="凭证号" width="150">
          <template #default="{ row }"><span class="muted">{{ row.voucherNo || '—' }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="86">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'POSTED' ? 'success' : 'info'">
              {{ row.status === 'POSTED' ? '已结转' : '已作废' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作 / 作废日期" width="132" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 'POSTED'" link type="danger"
              :disabled="transfer?.periodClosed" @click="doReverseTransfer(row)">反结转</el-button>
            <span v-else class="muted">{{ row.reversedDate || '—' }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">本期还没做月末结转</span>
        </template>
      </el-table>

      <div class="card-title" style="margin-top: 20px">缴纳税款</div>
      <div class="pay-row">
        <span class="field-label">增值税</span>
        <el-input-number v-model="payForm.vatAmount" :min="0" :precision="2" :controls="false"
          style="width: 120px" />
        <span class="field-label">城建税</span>
        <el-input-number v-model="payForm.cityTax" :min="0" :precision="2" :controls="false"
          style="width: 110px" />
        <span class="field-label">教育附加</span>
        <el-input-number v-model="payForm.eduTax" :min="0" :precision="2" :controls="false"
          style="width: 110px" />
        <span class="field-label">地方附加</span>
        <el-input-number v-model="payForm.localEduTax" :min="0" :precision="2" :controls="false"
          style="width: 110px" />
        <span class="field-label">所得税</span>
        <el-input-number v-model="payForm.incomeTax" :min="0" :precision="2" :controls="false"
          style="width: 110px" />
      </div>
      <div class="pay-row" style="margin-top: 8px">
        <span class="field-label">缴款日</span>
        <el-date-picker v-model="payForm.payDate" type="date" value-format="YYYY-MM-DD" :clearable="false"
          style="width: 140px" />
        <span class="field-label">方式</span>
        <el-select v-model="payForm.payMethod" style="width: 110px">
          <el-option label="银行存款" value="BANK" />
          <el-option label="库存现金" value="CASH" />
        </el-select>
        <span class="field-label">合计</span>
        <span class="pay-total">{{ money(payTotal) }}</span>
        <span class="spacer" />
        <el-button @click="fillBalances">按余额填充</el-button>
        <el-button type="primary" :loading="busy" :disabled="!canPay" @click="doPay">缴纳税款</el-button>
      </div>

      <div class="metrics" style="margin-top: 12px">
        <div class="metric-card">
          <div class="label">未交增值税</div>
          <div class="value">{{ money(payment?.vatBalance) }}</div>
          <div class="sub">2221-06 · {{ payment?.transferred ? '本期已结转' : '本期未结转，缴纳前请先结转' }}</div>
        </div>
        <div class="metric-card">
          <div class="label">应交城建税</div>
          <div class="value">{{ money(payment?.cityBalance) }}</div>
          <div class="sub">2221-03 · 来自附加税费计提</div>
        </div>
        <div class="metric-card">
          <div class="label">应交教育费附加</div>
          <div class="value">{{ money(payment?.eduBalance) }}</div>
          <div class="sub">2221-04 · 来自附加税费计提</div>
        </div>
        <div class="metric-card">
          <div class="label">应交地方教育附加</div>
          <div class="value">{{ money(payment?.localEduBalance) }}</div>
          <div class="sub">2221-05 · 来自附加税费计提</div>
        </div>
        <div class="metric-card">
          <div class="label">应交企业所得税</div>
          <div class="value">{{ money(payment?.incomeTaxBalance) }}</div>
          <div class="sub">2221-07 · 来自「企业所得税」页面的季度预缴</div>
        </div>
        <div class="metric-card">
          <div class="label">五项可缴合计</div>
          <div class="value">{{ money(payment?.availableTotal) }}</div>
          <div class="sub">只统计正数余额</div>
        </div>
      </div>

      <div class="card-title" style="margin-top: 16px">缴纳台账</div>
      <el-table v-loading="busy" :data="payments" border size="small">
        <el-table-column prop="docNo" label="单号" min-width="146" />
        <el-table-column prop="period" label="期间" width="80" />
        <el-table-column prop="payDate" label="缴款日" width="108" />
        <el-table-column label="方式" width="78">
          <template #default="{ row }">{{ row.payMethod === 'CASH' ? '现金' : '银行' }}</template>
        </el-table-column>
        <el-table-column label="增值税" width="108" align="right">
          <template #default="{ row }">{{ money(row.vatAmount) }}</template>
        </el-table-column>
        <el-table-column label="附加税" width="104" align="right">
          <template #default="{ row }">
            <el-tooltip placement="top" :content="surchargeDetail(row)">
              <span>{{ money(Number(row.cityTax || 0) + Number(row.eduTax || 0) + Number(row.localEduTax || 0)) }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="所得税" width="100" align="right">
          <template #default="{ row }">{{ money(row.incomeTaxAmount) }}</template>
        </el-table-column>
        <el-table-column label="合计" width="108" align="right">
          <template #default="{ row }">{{ money(row.totalAmount) }}</template>
        </el-table-column>
        <el-table-column label="凭证号" width="140">
          <template #default="{ row }"><span class="muted">{{ row.voucherNo || '—' }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'POSTED' ? 'success' : 'info'">
              {{ row.status === 'POSTED' ? '已缴纳' : '已作废' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作 / 作废日期" width="132" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 'POSTED'" link type="danger"
              :disabled="payment?.periodClosed" @click="doReversePayment(row)">作废</el-button>
            <span v-else class="muted">{{ row.reversedDate || '—' }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">本期还没缴过税</span>
        </template>
      </el-table>

      <div class="card-title" style="margin-top: 16px">口径说明</div>
      <ul class="notes">
        <li><b>月末结转</b>：把 2221-01 进项、2221-02 销项的期间净额轧差转入 <b>2221-06 未交增值税</b>，金额直接取增值税申报底稿，不重算。</li>
        <li>结转凭证不动申报口径：底稿读的是本期发生额，结转凭证已从底稿取数里排除，否则销项会被自己冲成 0。</li>
        <li>留抵月份（应纳为负）差额记 2221-06 <b>借方</b>，形成可抵扣留抵；销项进项都为 0 时不出凭证。</li>
        <li><b>缴纳</b>：借 2221-06 + 2221-03/04/05 + 2221-07（各自 &gt; 0 才拼行）/ 贷 1001 或 1002，五项金额一律不得超过各科目当前余额。</li>
        <li>缴纳不关联计提单：计提回答「该提多少」，缴纳回答「实际付多少」，分次缴、跨期缴都是常态。</li>
        <li><b>所得税</b>：季度预缴在「企业所得税」页面计提（借 6801 / 贷 2221-07），缴纳并入这张缴款单第五项，冲 2221-07；两个缴纳入口会让「本期已缴多少」出现两个数。</li>
        <li>已缴纳的期间不能反结转（2221-06 已被冲掉），需先作废对应的缴纳单；反做一律换 bizType 红冲。</li>
      </ul>

      <div class="card-title" style="margin-top: 16px">与 M147 底稿的对应</div>
      <p class="muted" style="font-size: 13px; line-height: 1.7; margin: 0">
        底稿应纳 {{ money(payment?.payableFromFiling) }}，已结转 {{ payment?.transferred ? '是' : '否' }}
        （{{ payment?.transferDocNo || '—' }}），未交增值税余额 {{ money(payment?.vatBalance) }}。
      </p>
    </el-card>

    <el-dialog v-model="rateVisible" title="附加税费率配置" width="420px">
      <div class="rate-row">
        <span class="field-label">城建税</span>
        <el-select v-model="rateForm.cityRate" style="width: 180px">
          <el-option label="市区 7%" :value="0.07" />
          <el-option label="县城 / 镇 5%" :value="0.05" />
          <el-option label="其他 1%" :value="0.01" />
        </el-select>
      </div>
      <div class="rate-row">
        <span class="field-label">教育费附加</span>
        <el-input-number v-model="rateForm.eduRate" :min="0" :max="0.1" :step="0.01" :precision="4"
          style="width: 180px" />
      </div>
      <div class="rate-row">
        <span class="field-label">地方教育附加</span>
        <el-input-number v-model="rateForm.localEduRate" :min="0" :max="0.1" :step="0.01" :precision="4"
          style="width: 180px" />
      </div>
      <p class="muted" style="font-size: 13px; line-height: 1.6">
        只影响「附加税费计提」页面的默认税率；已计提的单据保留各自的税率快照，不被本次修改影响。
        {{ rateConfigured ? '' : '当前尚未配置，显示系统默认 7% / 3% / 2%。' }}
      </p>
      <template #footer>
        <el-button @click="rateVisible = false">取消</el-button>
        <el-button type="primary" :loading="busy" @click="saveRate">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  surchargeRateGet, surchargeRateSave, taxPaymentList, taxPaymentPay, taxPaymentPreview, taxPaymentReverse,
  vatTransfer, vatTransferList, vatTransferPreview, vatTransferReverse,
  type SurchargeRate, type TaxPaymentDoc, type TaxPaymentPreview, type TaxPaymentRow,
  type VatTransferPreview, type VatTransferRow
} from '@/api/finance'
import { money } from '@/utils/format'

/**
 * 税款缴纳（M149）。
 *
 * <p>三块内容：<b>增值税月末结转</b>（2221-01/02 → 2221-06）、<b>税款缴纳</b>（借应交科目 / 贷现金银行卡）、
 * <b>附加税费率配置</b>（只影响计提页默认值）。</p>
 *
 * <p>为什么结转金额不在这里算：M147 底稿已经把销项/进项/应纳算过一遍，两处各算一次就会有两个数（坑 62）。
 * 页面上的三张卡直接来自底稿，用户能自己核对「要转的和申报的是不是同一个数」。</p>
 */
const period = ref(currentPeriod())
const loading = ref(false)
const busy = ref(false)

const transfer = ref<VatTransferPreview | null>(null)
const transfers = ref<VatTransferRow[]>([])
const payment = ref<TaxPaymentPreview | null>(null)
const payments = ref<TaxPaymentRow[]>([])

const payForm = ref({
  payDate: today(),
  payMethod: 'BANK',
  vatAmount: 0,
  cityTax: 0,
  eduTax: 0,
  localEduTax: 0,
  incomeTax: 0
})

const rateVisible = ref(false)
const rateConfigured = ref(false)
const rateForm = ref({ cityRate: 0.07, eduRate: 0.03, localEduRate: 0.02 })

const payTotal = computed(() => Number(payForm.value.vatAmount || 0) + Number(payForm.value.cityTax || 0)
  + Number(payForm.value.eduTax || 0) + Number(payForm.value.localEduTax || 0)
  + Number(payForm.value.incomeTax || 0))

const canTransfer = computed(() => {
  const t = transfer.value
  return !!t && !t.skipped && !t.periodClosed && !t.existingDocNo && !busy.value
})

const canPay = computed(() => {
  const p = payment.value
  if (!p || p.periodClosed || busy.value) return false
  return payTotal.value > 0
})

const periodStatusText = computed(() => {
  const t = transfer.value
  if (!t) return '—'
  if (t.periodClosed) return `期间 ${t.period} 已关账`
  if (t.skipped) return `期间 ${t.period} 无需结转`
  return `期间 ${t.period} 开放`
})
const periodTagType = computed(() => {
  const t = transfer.value
  if (t?.periodClosed) return 'info'
  if (t?.skipped) return 'warning'
  return 'success'
})

function currentPeriod() {
  const d = new Date()
  return `${d.getFullYear()}-${`${d.getMonth() + 1}`.padStart(2, '0')}`
}

function today() {
  const d = new Date()
  return `${d.getFullYear()}-${`${d.getMonth() + 1}`.padStart(2, '0')}-${`${d.getDate()}`.padStart(2, '0')}`
}

async function reload() {
  loading.value = true
  try {
    // 坑 68：月份选择器挂载会回写 v-model，初值一律显式传参
    const key = period.value || undefined
    transfer.value = await vatTransferPreview(key)
    payment.value = await taxPaymentPreview(key)
    const [ts, ps] = await Promise.all([
      vatTransferList({ period: key, pageNum: 1, pageSize: 20 }),
      taxPaymentList({ period: key, pageNum: 1, pageSize: 20 })
    ])
    transfers.value = ts?.records || []
    payments.value = ps?.records || []
  } catch {
    // 错误提示由 request 拦截器统一弹
  } finally {
    loading.value = false
  }
}

function fillBalances() {
  const p = payment.value
  if (!p) return
  payForm.value.vatAmount = positive(p.vatBalance)
  payForm.value.cityTax = positive(p.cityBalance)
  payForm.value.eduTax = positive(p.eduBalance)
  payForm.value.localEduTax = positive(p.localEduBalance)
  payForm.value.incomeTax = positive(p.incomeTaxBalance)
}

function positive(v?: number | null) {
  const n = Number(v || 0)
  return n > 0 ? n : 0
}

async function doTransfer() {
  const t = transfer.value
  if (!t) return
  await ElMessageBox.confirm(
    `将把本期销项 ${money(t.outputNet)} 与进项 ${money(t.inputNet)} 轧差，转入 2221-06 未交增值税`
      + ` ${money(t.payable)}，并生成凭证。继续？`,
    '月末结转确认', { type: 'warning' })
  busy.value = true
  try {
    const doc = await vatTransfer({ period: period.value || undefined })
    if (doc?.skipped) {
      ElMessage.info(doc.reason || '本期无需结转')
    } else {
      ElMessage.success(`已结转 ${doc.docNo}，凭证 ${doc.voucherNo || '—'}`)
    }
    await reload()
  } finally {
    busy.value = false
  }
}

async function doReverseTransfer(row: VatTransferRow) {
  if (!row.id) return
  const { value } = await ElMessageBox.prompt('反结转原因（可不填）', `反结转 ${row.docNo}`, {
    type: 'warning', inputPlaceholder: '例如：底稿补录后重转'
  })
  busy.value = true
  try {
    await vatTransferReverse(row.id, value || undefined)
    ElMessage.success('已反结转并红冲')
    await reload()
  } finally {
    busy.value = false
  }
}

async function doPay() {
  if (payTotal.value <= 0) {
    ElMessage.warning('五项缴纳金额不能都为 0')
    return
  }
  await ElMessageBox.confirm(
    `将缴纳合计 ${money(payTotal.value)}（增值税 ${money(payForm.value.vatAmount)} /`
      + ` 城建 ${money(payForm.value.cityTax)} / 教育 ${money(payForm.value.eduTax)} /`
      + ` 地方 ${money(payForm.value.localEduTax)} / 所得税 ${money(payForm.value.incomeTax)}），并生成凭证。继续？`,
    '缴纳税款确认', { type: 'warning' })
  busy.value = true
  try {
    const doc: TaxPaymentDoc = await taxPaymentPay({
      period: period.value || undefined,
      payDate: payForm.value.payDate || undefined,
      payMethod: payForm.value.payMethod,
      vatAmount: Number(payForm.value.vatAmount || 0),
      cityTax: Number(payForm.value.cityTax || 0),
      eduTax: Number(payForm.value.eduTax || 0),
      localEduTax: Number(payForm.value.localEduTax || 0),
      incomeTax: Number(payForm.value.incomeTax || 0)
    })
    ElMessage.success(`已缴纳 ${doc.docNo}，凭证 ${doc.voucherNo || '—'}`)
    payForm.value.vatAmount = 0
    payForm.value.cityTax = 0
    payForm.value.eduTax = 0
    payForm.value.localEduTax = 0
    payForm.value.incomeTax = 0
    await reload()
  } finally {
    busy.value = false
  }
}

async function doReversePayment(row: TaxPaymentRow) {
  if (!row.id) return
  const { value } = await ElMessageBox.prompt('作废原因（可不填）', `作废 ${row.docNo}`, {
    type: 'warning', inputPlaceholder: '例如：银行退票'
  })
  busy.value = true
  try {
    await taxPaymentReverse(row.id, value || undefined)
    ElMessage.success('已作废并红冲')
    await reload()
  } finally {
    busy.value = false
  }
}

async function openRate() {
  const r: SurchargeRate = await surchargeRateGet()
  rateConfigured.value = !!r?.configured
  rateForm.value = {
    cityRate: Number(r?.cityRate ?? 0.07),
    eduRate: Number(r?.eduRate ?? 0.03),
    localEduRate: Number(r?.localEduRate ?? 0.02)
  }
  rateVisible.value = true
}

async function saveRate() {
  busy.value = true
  try {
    await surchargeRateSave(rateForm.value)
    ElMessage.success('税率已保存，附加税费计提页将按此默认值计算')
    rateVisible.value = false
  } finally {
    busy.value = false
  }
}

function surchargeDetail(row: TaxPaymentRow) {
  return `城建 ${money(row.cityTax)} / 教育 ${money(row.eduTax)} / 地方 ${money(row.localEduTax)}`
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
.pay-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.pay-total {
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  min-width: 90px;
  text-align: right;
}
.rate-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}
.rate-row .field-label {
  width: 96px;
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
