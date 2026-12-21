<template>
  <el-card v-loading="loading">
    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="起始日（必填）" end-placeholder="截止日（默认今天）"
        style="width: 280px; margin-right: 12px" @change="onRangeChange" />
      <el-button @click="load">查询</el-button>
      <el-button @click="setThisMonth">本月</el-button>
      <el-button @click="setThisYear">本年</el-button>
      <el-tag v-if="view.balanced" type="success" effect="plain" class="flag">口径自洽</el-tag>
      <el-tag v-else type="danger" effect="plain" class="flag">不平 ¥ {{ money(view.diff) }}</el-tag>
      <span class="hint">{{ view.from || '—' }} ~ {{ view.to || '—' }}</span>
    </div>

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
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { cashFlow, type CashFlowSection, type CashFlowView } from '@/api/finance'
import { money as fmt } from '@/utils/format'

const range = ref<[string, string] | null>(null)
const view = ref<CashFlowView>({ sections: [] })
const loading = ref(false)

const sections = computed<CashFlowSection[]>(() => view.value.sections || [])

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
  range.value = [`${y}-${m}-01`, fmtDate(d)]
  load()
}

function setThisYear() {
  const d = new Date()
  range.value = [`${d.getFullYear()}-01-01`, fmtDate(d)]
  load()
}

function fmtDate(d: Date) {
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

async function load() {
  const from = range.value && range.value[0]
  if (!from) return
  loading.value = true
  try {
    view.value = await cashFlow({ from, to: range.value?.[1] || undefined })
  } finally { loading.value = false }
}

onMounted(() => setThisMonth())
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 16px; }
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
.flow tfoot td { border: 1px solid var(--el-border-color-lighter); padding: 8px 12px; }
.flow tfoot tr.grand td { font-weight: 600; background: var(--el-fill-color-lighter); color: var(--el-color-primary); }
</style>
