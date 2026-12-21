<template>
  <el-card v-loading="loading">
    <div class="toolbar">
      <el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD"
        placeholder="报表日（默认今天）" style="width: 180px; margin-right: 12px" @change="load" />
      <el-button @click="load">查询</el-button>
      <el-button @click="date = ''; load()">今天</el-button>
      <el-tag v-if="view.balanced" type="success" effect="plain" class="flag">借贷平衡</el-tag>
      <el-tag v-else type="danger" effect="plain" class="flag">不平 ¥ {{ $money(view.diff || 0) }}</el-tag>
      <span class="hint">期末 = 截至 {{ view.date || '今天' }}；年初 = 截至 {{ view.beginDate || '—' }}</span>
    </div>

    <el-alert v-if="(view.unmapped || []).length" type="warning" :closable="false" show-icon class="unmapped">
      <template #title>
        有 {{ view.unmapped?.length }} 个科目未归集到报表行（合计已包含，明细行未列出）：
        <span v-for="u in view.unmapped" :key="u.code" class="unmapped-item">
          {{ u.code }} {{ u.name }} ¥ {{ $money(u.endAmount || 0) }}
        </span>
      </template>
    </el-alert>

    <div class="sheet">
      <section class="col">
        <div class="col-title">资产</div>
        <table class="report">
          <thead>
            <tr><th class="name">项目</th><th class="amt">期末余额</th><th class="amt">年初余额</th></tr>
          </thead>
          <tbody>
            <tr v-for="(r, i) in assets" :key="i" :class="{ total: r.total }">
              <td class="name" :style="{ paddingLeft: r.total ? '12px' : '28px' }">
                {{ r.name }}
                <span v-if="r.codes" class="codes">{{ r.codes }}</span>
              </td>
              <td class="amt">{{ money(r.endAmount) }}</td>
              <td class="amt">{{ money(r.beginAmount) }}</td>
            </tr>
          </tbody>
        </table>
      </section>

      <section class="col">
        <div class="col-title">负债和所有者权益</div>
        <table class="report">
          <thead>
            <tr><th class="name">项目</th><th class="amt">期末余额</th><th class="amt">年初余额</th></tr>
          </thead>
          <tbody>
            <tr v-for="(r, i) in liabEquity" :key="i" :class="{ total: r.total, grand: r.name === '负债和所有者权益合计' }">
              <td class="name" :style="{ paddingLeft: r.total ? '12px' : '28px' }">
                {{ r.name }}
                <span v-if="r.codes" class="codes">{{ r.codes }}</span>
              </td>
              <td class="amt">{{ money(r.endAmount) }}</td>
              <td class="amt">{{ money(r.beginAmount) }}</td>
            </tr>
          </tbody>
        </table>
      </section>
    </div>

    <el-alert style="margin-top: 4px" type="info" :closable="false"
      title="口径：数据来自已记账凭证（VOID 不计入）。「本年利润」= 4103 + 全部未结转的损益科目净额（结转后损益归零，不重复计算）。年初余额 = 上一年 12 月 31 日的余额，账套在本年度启用的年初即为 0。资产类科目若出现贷方余额（如应收账款为负）照原样列示，不做重分类。" />
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { balanceSheet, type BalanceSheetView } from '@/api/finance'
import { money as fmt } from '@/utils/format'

const date = ref('')
const view = ref<BalanceSheetView>({ rows: [] })
const loading = ref(false)

const assets = computed(() => (view.value.rows || []).filter(r => r.section === 'ASSET'))
const liabEquity = computed(() => (view.value.rows || []).filter(r => r.section === 'LIABILITY' || r.section === 'EQUITY'))

function money(v?: number) {
  return '¥ ' + fmt(v || 0)
}

async function load() {
  loading.value = true
  try {
    view.value = await balanceSheet({ date: date.value || undefined }) as any as BalanceSheetView
  } finally { loading.value = false }
}

onMounted(() => load())
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 16px; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.flag { margin-left: 4px; }
.unmapped { margin-bottom: 12px; }
.unmapped-item { margin-right: 12px; }

.sheet { display: grid; grid-template-columns: 1fr 1fr; gap: 20px; }
.col-title {
  font-size: 14px; font-weight: 600; color: var(--el-text-color-primary);
  padding: 8px 12px; background: var(--el-fill-color-light); border-radius: 4px 4px 0 0;
}
.report { width: 100%; border-collapse: collapse; font-size: 13px; }
.report th, .report td { border: 1px solid var(--el-border-color-lighter); padding: 8px 12px; }
.report th { background: var(--el-fill-color-lighter); font-weight: 600; color: var(--el-text-color-regular); }
.report .name { text-align: left; }
.report .amt { text-align: right; width: 150px; font-variant-numeric: tabular-nums; }
.report tr.total td { font-weight: 600; background: var(--el-fill-color-lighter); }
.report tr.grand td { color: var(--el-color-primary); }
.codes { margin-left: 8px; color: var(--el-text-color-placeholder); font-size: 11px; }

@media (max-width: 1200px) {
  .sheet { grid-template-columns: 1fr; }
}
</style>
