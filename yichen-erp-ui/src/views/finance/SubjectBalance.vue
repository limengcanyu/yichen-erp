<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker
        v-model="range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="开始日期" end-placeholder="结束日期" style="width: 280px; margin-right: 12px"
      />
      <el-button @click="load">查询</el-button>
      <el-button @click="range = []; load()">全部</el-button>
      <span class="hint">期初余额 = 查询起始日之前的累计（由「期初余额」页录入）；期末余额 = 期初 ± 本期净额。仅统计已记账凭证，已冲销凭证不计入</span>
    </div>

    <el-table :data="rows" v-loading="loading" border>
      <el-table-column prop="subjectCode" label="科目编码" width="120" />
      <el-table-column prop="subjectName" label="科目名称" min-width="140" />
      <el-table-column label="类别" width="110">
        <template #default="{ row }">{{ CATEGORY[row.category] || row.category || '-' }}</template>
      </el-table-column>
      <el-table-column label="期初余额" width="150" align="right">
        <template #default="{ row }">¥ {{ $money(row.openingBalance || 0) }}</template>
      </el-table-column>
      <el-table-column label="借方发生额" width="150" align="right">
        <template #default="{ row }">¥ {{ $money(row.debitTotal || 0) }}</template>
      </el-table-column>
      <el-table-column label="贷方发生额" width="150" align="right">
        <template #default="{ row }">¥ {{ $money(row.creditTotal || 0) }}</template>
      </el-table-column>
      <el-table-column label="期末余额" width="150" align="right">
        <template #default="{ row }">¥ {{ $money(row.balance || 0) }}</template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { subjectBalance, type SubjectBalanceRow } from '@/api/finance'

const CATEGORY: Record<string, string> = {
  ASSET: '资产', LIABILITY: '负债', EQUITY: '所有者权益', INCOME: '收入', EXPENSE: '费用'
}

const range = ref<string[]>([])
const rows = ref<SubjectBalanceRow[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    rows.value = await subjectBalance({
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined
    }) as any as SubjectBalanceRow[]
  } finally {
    loading.value = false
  }
}

onMounted(() => load())
</script>

<style scoped>
.hint { margin-left: auto; color: #909399; font-size: 12px; }
</style>
