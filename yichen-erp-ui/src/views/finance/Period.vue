<template>
  <el-card>
    <el-alert
      type="info" :closable="false" show-icon class="tip"
      title="关账挡的是「往该月写账、改账、冲账」：手工凭证补录、成本重估回填原日期、凭证明细冲销都会被拒绝。业务单据按审核日入账，不受上月关账影响。"
    />

    <div class="toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="hint">反关账只能反最近一个已关期间，且必须填写原因</span>
    </div>

    <el-table :data="rows" v-loading="loading" border :row-class-name="rowClass">
      <el-table-column prop="period" label="会计期间" width="120" />
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'CLOSED' ? 'info' : 'success'" size="small">
            {{ row.status === 'CLOSED' ? '已关账' : '未关账' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="凭证数" width="90" align="right">
        <template #default="{ row }">{{ row.voucherCount || 0 }}</template>
      </el-table-column>
      <el-table-column label="借方合计" width="150" align="right">
        <template #default="{ row }">¥ {{ $money(row.debitTotal || 0) }}</template>
      </el-table-column>
      <el-table-column label="贷方合计" width="150" align="right">
        <template #default="{ row }">
          <span :class="{ mismatch: !balanced(row) }">¥ {{ $money(row.creditTotal || 0) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="平衡" width="80" align="center">
        <template #default="{ row }">
          <el-tag v-if="balanced(row)" type="success" size="small" effect="plain">平</el-tag>
          <el-tag v-else type="danger" size="small">不平</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="关账时间" min-width="170">
        <template #default="{ row }">
          <span v-if="row.status === 'CLOSED'">{{ fmtTime(row.closedTime) }}</span>
          <span v-else-if="row.closedTime" class="was-closed">曾于 {{ fmtTime(row.closedTime) }} 关账</span>
          <span v-else>-</span>
        </template>
      </el-table-column>
      <el-table-column label="备注 / 反关原因" min-width="180">
        <template #default="{ row }">{{ row.reopenReason || row.remark || '-' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="110" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="row.status !== 'CLOSED' && hasPerm('fin:period:close')"
            link type="primary" :disabled="isFuture(row.period)" @click="onClose(row)"
          >关账</el-button>
          <el-button
            v-if="row.status === 'CLOSED' && row.canReopen && hasPerm('fin:period:reopen')"
            link type="warning" @click="onReopen(row)"
          >反关账</el-button>
        </template>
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
import { ElMessage, ElMessageBox } from 'element-plus'
import { listPeriods, closePeriod, reopenPeriod, type FinPeriod } from '@/api/finance'
import { useUserStore } from '@/store/user'

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const rows = ref<FinPeriod[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    rows.value = await listPeriods() as unknown as FinPeriod[]
  } finally {
    loading.value = false
  }
}

function balanced(row: FinPeriod) {
  return Number(row.debitTotal || 0) === Number(row.creditTotal || 0)
}

function fmtTime(v?: string) {
  return v ? v.replace('T', ' ').slice(0, 16) : '-'
}

function isFuture(period?: string) {
  if (!period) return false
  const now = new Date()
  const cur = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
  return period > cur
}

function rowClass({ row }: { row: FinPeriod }) {
  return row.status === 'CLOSED' ? 'closed-row' : ''
}

async function onClose(row: FinPeriod) {
  const msg = `期间 ${row.period}：${row.voucherCount || 0} 张已记账凭证，借方合计 ¥ ${row.debitTotal || 0}。关账后该期间不能再记账、冲销。`
  const ok = await ElMessageBox.confirm(msg, '确认关账', { type: 'warning' })
    .then(() => true).catch(() => false)
  if (!ok) return
  await closePeriod(row.period!, '')
  ElMessage.success(`期间 ${row.period} 已关账`)
  load()
}

async function onReopen(row: FinPeriod) {
  const res = await ElMessageBox.prompt(
    `反关账会把 ${row.period} 重新打开，之后可再往该期间记账。请填写原因（会留档）：`,
    '反关账', { inputPlaceholder: '如：发现漏记一笔运费', inputValidator: (v: string) => (v && v.trim() ? true : '原因不能为空') }
  ).catch(() => null)
  if (!res) return
  await reopenPeriod(row.period!, res.value.trim())
  ElMessage.success(`期间 ${row.period} 已反关账`)
  load()
}

onMounted(() => load())
</script>

<style scoped>
.tip { margin-bottom: 12px; }
.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.mismatch { color: var(--el-color-danger); font-weight: 600; }
:deep(.closed-row) { color: #909399; }
.was-closed { color: #c0c4cc; font-size: 12px; }
</style>
