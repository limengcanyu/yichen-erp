<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="开始日期" end-placeholder="结束日期" style="width: 280px; margin-right: 12px" />
      <el-button @click="load">查询</el-button>
      <el-button @click="range = []; load()">全部</el-button>
      <span class="hint">数据来自已记账凭证：收入 6001、成本 6401、本年利润 4103</span>
    </div>

    <div class="metrics">
      <el-card v-for="c in cards" :key="c.label" shadow="never" class="metric">
        <div class="label">{{ c.label }}</div>
        <div class="value" :class="c.cls">{{ c.plain ? c.text : '¥ ' + c.text }}</div>
      </el-card>
    </div>

    <el-alert style="margin-top: 16px" type="info" :closable="false"
      title="说明：本报表按凭证发生额统计，已冲销凭证不计入，且已排除期末结转损益凭证（否则结转一次收入与成本会同时归零）。「本年利润」是 4103 截至期末的贷方净额，由会计期间页的结转动作产生。" />
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { profitReport, type ProfitReport } from '@/api/finance'
import { money as num } from '@/utils/format'

const range = ref<string[]>([])
const report = ref<ProfitReport>({})
const loading = ref(false)

const cards = computed(() => [
  { label: '营业收入', text: num(report.value.revenue), cls: '', plain: false },
  { label: '营业成本', text: num(report.value.cost), cls: '', plain: false },
  { label: '毛利润', text: num(report.value.grossProfit), cls: 'profit', plain: false },
  { label: '毛利率', text: num(report.value.margin) + '%', cls: '', plain: true },
  { label: '本年利润（4103）', text: num(report.value.yearProfit), cls: 'year', plain: false }
])

async function load() {
  loading.value = true
  try {
    report.value = await profitReport({
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined
    }) as any as ProfitReport
  } finally { loading.value = false }
}

onMounted(() => load())
</script>

<style scoped>
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.metrics { display: grid; grid-template-columns: repeat(5, 1fr); gap: 16px; }
.metric { text-align: center; }
.label { color: #909399; font-size: 13px; }
.value { margin-top: 8px; font-size: 24px; font-weight: 600; }
.profit { color: #67c23a; }
.year { color: var(--el-color-primary); }
@media (max-width: 1200px) {
  .metrics { grid-template-columns: repeat(3, 1fr); }
}
</style>
