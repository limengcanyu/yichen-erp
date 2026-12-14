<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="开始日期" end-placeholder="结束日期" style="width: 280px; margin-right: 12px" />
      <el-button @click="load">查询</el-button>
      <el-button @click="range = []; load()">全部</el-button>
      <span class="hint">数据来自已记账凭证：收入 6001、成本 6401</span>
    </div>

    <el-row :gutter="16">
      <el-col :span="6">
        <el-card shadow="never" class="metric">
          <div class="label">营业收入</div>
          <div class="value">¥ {{ num(report.revenue) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="metric">
          <div class="label">营业成本</div>
          <div class="value">¥ {{ num(report.cost) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="metric">
          <div class="label">毛利润</div>
          <div class="value profit">¥ {{ num(report.grossProfit) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="metric">
          <div class="label">毛利率</div>
          <div class="value">{{ num(report.margin) }}%</div>
        </el-card>
      </el-col>
    </el-row>

    <el-alert style="margin-top: 16px" type="info" :closable="false"
      title="说明：本报表按凭证发生额统计（非会计期间结转），已冲销凭证不计入。" />
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { profitReport, type ProfitReport } from '@/api/finance'

const range = ref<string[]>([])
const report = ref<ProfitReport>({})
const loading = ref(false)

function num(v?: number) { return Number(v || 0).toFixed(2) }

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
.toolbar { margin-bottom: 16px; display: flex; align-items: center; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.metric { text-align: center; }
.label { color: #909399; font-size: 13px; }
.value { margin-top: 8px; font-size: 24px; font-weight: 600; }
.profit { color: #67c23a; }
</style>
