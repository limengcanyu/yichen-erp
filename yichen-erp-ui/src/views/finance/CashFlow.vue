<template>
  <el-card v-loading="loading">
    <div class="toolbar">
      <el-radio-group v-model="tab" size="small">
        <el-radio-button value="direct">直接法（主表）</el-radio-button>
        <el-radio-button value="indirect">间接法（净利润调节表）</el-radio-button>
      </el-radio-group>
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="起始日（必填）" end-placeholder="截止日（默认今天）"
        style="width: 280px; margin-left: 12px" @change="onRangeChange" />
      <el-button @click="load()">查询</el-button>
      <el-button @click="setThisMonth">本月</el-button>
      <el-button @click="setThisYear">本年</el-button>
      <el-button :loading="exporting" @click="doExport">导出 Excel</el-button>
      <template v-if="tab === 'direct'">
        <el-tag v-if="view.balanced" type="success" effect="plain" class="flag">口径自洽</el-tag>
        <el-tag v-else type="danger" effect="plain" class="flag">不平 ¥ {{ money(view.diff) }}</el-tag>
      </template>
      <el-tag v-else-if="indirect?.reconciled" type="success" effect="plain" class="flag">与直接法一致</el-tag>
      <el-tag v-else type="warning" effect="plain" class="flag">差额 ¥ {{ money(indirect?.diff) }}</el-tag>
      <span class="hint">{{ view.from || '—' }} ~ {{ view.to || '—' }}</span>
    </div>

    <!-- ============ 直接法 ============ -->
    <template v-if="tab === 'direct'">
      <el-alert v-if="(view.unmapped || []).length" type="warning" :closable="false" show-icon class="unmapped">
        <template #title>
          以下 {{ view.unmapped?.length }} 个科目有现金流但未配置归类（金额已计入净增加额，但没进任何项目）：
          <span v-for="u in view.unmapped" :key="u.subjectCode" class="unmapped-item">
            {{ u.subjectCode }} {{ u.subjectName }} {{ signed(u.amount) }}
          </span>
        </template>
      </el-alert>

      <table class="flow">
        <thead>
          <tr><th class="name">项目</th><th class="amt">本期金额</th></tr>
        </thead>
        <tbody>
          <template v-for="s in sections" :key="s.category">
            <tr class="sec-head">
              <td class="name">{{ s.categoryName }}</td>
              <td class="amt">{{ signed(s.net) }}</td>
            </tr>
            <tr v-for="(r, i) in flatRows(s)" :key="s.category + '-' + i">
              <td class="name indent">{{ r.item }}</td>
              <td class="amt">{{ signed(r.amount) }}</td>
            </tr>
            <tr v-if="!flatRows(s).length" class="empty">
              <td class="name indent" colspan="2">本期无发生</td>
            </tr>
          </template>
        </tbody>
        <tfoot>
          <tr class="grand">
            <td class="name">现金及现金等价物净增加额</td>
            <td class="amt">{{ signed(view.netIncrease) }}</td>
          </tr>
          <tr>
            <td class="name">加：期初现金及现金等价物余额</td>
            <td class="amt">{{ money(view.openingCash) }}</td>
          </tr>
          <tr class="grand">
            <td class="name">期末现金及现金等价物余额</td>
            <td class="amt">{{ money(view.closingCash) }}</td>
          </tr>
        </tfoot>
      </table>

      <el-alert style="margin-top: 12px" type="info" :closable="false"
        title="口径（直接法）：现金流 = 含现金科目（1001 库存现金 / 1002 银行存款）的凭证，按「对方科目」的归类分摊到项目；一张凭证只算一笔净现金流，账户之间划转不算。期初凭证（账套启用前的余额）不当作流入，只计入期初余额。三节净额 + 未归类合计 = 期末现金 − 期初现金，不等即为「不平」。" />
    </template>

    <!-- ============ 间接法 ============ -->
    <template v-else>
      <table class="flow">
        <thead>
          <tr><th class="name">项目</th><th class="amt">本期金额</th></tr>
        </thead>
        <tbody>
          <tr v-for="r in indirectRows" :key="r.key" :class="{ 'grand-row': r.subtotal }">
            <td class="name" :class="{ indent: !r.subtotal }">{{ r.name }}</td>
            <td class="amt">{{ signed(r.amount) }}</td>
          </tr>
          <tr v-if="!indirectRows.length" class="empty">
            <td class="name" colspan="2">暂无数据</td>
          </tr>
        </tbody>
      </table>

      <div class="recon">
        <span>直接法经营活动净额</span>
        <b>{{ signed(indirect?.directOperatingNet) }}</b>
        <span class="sep">·</span>
        <span>间接法算得</span>
        <b>{{ signed(indirect?.operatingNet) }}</b>
        <span class="sep">·</span>
        <span>差额</span>
        <b :class="{ bad: !indirect?.reconciled }">{{ money(indirect?.diff) }}</b>
      </div>

      <el-alert v-if="indirect && !indirect.reconciled" type="warning" :closable="false" show-icon class="unmapped">
        <template #title>
          两种方法差了 ¥ {{ money(indirect.diff) }}，常见三种原因：
          ① 往来科目混用（如赊购设备记进了应付账款，需要明细科目区分货款/设备款）；
          ② 新科目没进间接法清单（折旧摊销、处置、存货、应收、应付五组）；
          ③ 现金科目的「是否现金」标记没配。逐笔核对上面各行金额即可定位。
        </template>
      </el-alert>

      <el-alert v-if="(indirect?.otherDetail || []).length" type="warning" :closable="false" show-icon class="unmapped">
        <template #title>
          以下 {{ indirect?.otherDetail?.length }} 个科目不在间接法清单内，金额已计入「其他经营性项目的变动」：
          <span v-for="o in indirect?.otherDetail" :key="o.subjectCode" class="unmapped-item">
            {{ o.subjectCode }} {{ o.subjectName }} {{ signed(o.amount) }}
          </span>
        </template>
      </el-alert>

      <el-alert style="margin-top: 12px" type="info" :closable="false"
        title="口径（间接法）：以净利润为起点，加回不付现的费用（折旧摊销、处置损失），再调整营运资本的增减（存货、经营性应收、经营性应付）。恒等式为「经营活动净额 = 净利润 + 经营类非现金非损益科目的贷−借」，由凭证借贷恒等推导得出，不做倒挤，因此与直接法经营活动净额的差额有诊断意义。结转损益凭证与账套期初凭证都不参与。" />
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  cashFlow,
  type CashFlowIndirectRow,
  type CashFlowSection,
  type CashFlowView
} from '@/api/finance'
import { money as fmt } from '@/utils/format'
import { downloadExcel } from '@/utils/download'

const tab = ref<'direct' | 'indirect'>('direct')
const range = ref<[string, string] | null>(null)
const view = ref<CashFlowView>({ sections: [] })
const loading = ref(false)
const exporting = ref(false)

const sections = computed<CashFlowSection[]>(() => view.value.sections || [])
const indirect = computed(() => view.value.indirect)
const indirectRows = computed<CashFlowIndirectRow[]>(() => indirect.value?.rows || [])

/** 流入正 / 流出负，现金流报表里负数用括号更符合会计习惯 */
function signed(v?: number) {
  const n = v || 0
  if (n === 0) return '—'
  return (n < 0 ? '(' : '') + '¥ ' + fmt(Math.abs(n)) + (n < 0 ? ')' : '')
}

function money(v?: number) {
  const n = v || 0
  return (n < 0 ? '(' : '') + '¥ ' + fmt(Math.abs(n)) + (n < 0 ? ')' : '')
}

function flatRows(s: CashFlowSection) {
  return s.rows || []
}

function onRangeChange() {
  if (range.value && range.value[0]) load()
}

function setThisMonth() {
  const d = new Date()
  const y = d.getFullYear()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const next: [string, string] = [`${y}-${m}-01`, fmtDate(d)]
  range.value = next
  // 显式传区间：date-picker 挂载时可能回写 v-model 把刚设的初值清空
  load(next)
}

function setThisYear() {
  const d = new Date()
  const next: [string, string] = [`${d.getFullYear()}-01-01`, fmtDate(d)]
  range.value = next
  load(next)
}

function fmtDate(d: Date) {
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

async function load(explicit?: [string, string] | null) {
  const r = explicit ?? range.value
  const from = r && r[0]
  if (!from) return
  loading.value = true
  try {
    view.value = await cashFlow({ from, to: r?.[1] || undefined })
  } finally { loading.value = false }
}

/** 导出（M92）：一个文件两个 sheet（直接法 + 补充资料），主页/间接法 tab 都导同一份 */
async function doExport() {
  const r = range.value
  const from = r && r[0]
  if (!from) { ElMessage.warning('请先选择起始日'); return }
  exporting.value = true
  try {
    await downloadExcel('/v1/finance/reports/cash-flow/export',
      { from, to: r?.[1] || undefined }, `现金流量表_${from}_${r?.[1] || '今天'}.xlsx`)
  } finally { exporting.value = false }
}

onMounted(() => setThisMonth())
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 16px; flex-wrap: wrap; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.flag { margin-left: 4px; }
.unmapped { margin-bottom: 12px; }
.unmapped-item { margin-right: 12px; }

.flow { width: 100%; border-collapse: collapse; font-size: 13px; }
.flow th, .flow td { border: 1px solid var(--el-border-color-lighter); padding: 8px 12px; }
.flow th { background: var(--el-fill-color-lighter); font-weight: 600; color: var(--el-text-color-regular); text-align: left; }
.flow th.amt { text-align: right; }
.flow .name { text-align: left; }
.flow .amt { text-align: right; width: 200px; font-variant-numeric: tabular-nums; }
.flow .indent { padding-left: 28px; }
.flow .sec-head td { font-weight: 600; background: var(--el-fill-color-light); }
.flow .empty td { color: var(--el-text-color-placeholder); }
.flow tbody tr.grand-row td { font-weight: 600; background: var(--el-fill-color-lighter); color: var(--el-color-primary); }
.flow tfoot td { border: 1px solid var(--el-border-color-lighter); padding: 8px 12px; }
.flow tfoot tr.grand td { font-weight: 600; background: var(--el-fill-color-lighter); color: var(--el-color-primary); }

.recon {
  display: flex; align-items: center; gap: 8px; margin-top: 12px;
  font-size: 13px; color: var(--el-text-color-regular);
  padding: 8px 12px; background: var(--el-fill-color-lighter); border-radius: 4px;
}
.recon b { font-variant-numeric: tabular-nums; }
.recon b.bad { color: var(--el-color-warning); }
.recon .sep { color: var(--el-text-color-placeholder); }
</style>
