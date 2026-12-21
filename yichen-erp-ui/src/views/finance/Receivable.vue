<template>
  <el-card>
    <div class="toolbar">
      <el-input v-model="keyword" placeholder="搜索应收单号/来源单号..." clearable style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="未核销" value="OPEN" />
        <el-option label="部分核销" value="PARTIAL" />
        <el-option label="已结清" value="SETTLED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('fin:settle')" :loading="backfilling" @click="doBackfill">历史补账</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="应收单号" min-width="150" />
      <el-table-column prop="bizNo" label="来源出库单" min-width="150" />
      <el-table-column label="客户" min-width="140">
        <template #default="{ row }">{{ customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="应收金额" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
      </el-table-column>
      <el-table-column label="已核销" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.settledAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="已开票" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.invoicedAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="未结金额" width="130" align="right">
        <template #default="{ row }">
          <span class="due">¥ {{ $money((Number(row.amount || 0) - Number(row.settledAmount || 0))) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="dueDate" label="到期日" width="120" />
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'SETTLED' ? 'success' : row.status === 'PARTIAL' ? 'warning' : 'info'">
            {{ STATUS[row.status] || row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="170" fixed="right">
        <template #default="{ row }">
          <el-button v-if="hasPerm('fin:settle') && row.status !== 'SETTLED'" link type="primary" @click="openSettle(row)">收款核销</el-button>
          <el-button link @click="openHistory(row)">核销记录</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <el-dialog v-model="settleVisible" title="收款核销" width="460px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="应收单号">{{ current?.docNo }}</el-form-item>
        <el-form-item label="未结金额">¥ {{ $money(remaining) }}</el-form-item>
        <el-form-item label="本次收款" required>
          <el-input-number v-model="form.amount" :min="0.01" :precision="2" :max="remaining > 0 ? remaining : undefined" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="收款日期">
          <el-date-picker v-model="form.settleDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="方式">
          <el-select v-model="form.method" style="width: 100%">
            <el-option label="现金" value="CASH" />
            <el-option label="银行" value="BANK" />
            <el-option label="其他" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="form.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <div class="hint">核销日期决定凭证日期；落在已关账期间会被拒绝，请先反关账或改核销日期。</div>
      <template #footer>
        <el-button @click="settleVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveSettle">确认核销</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="historyVisible" :title="`核销记录 - ${current?.docNo}`" size="560px">
      <el-table :data="history" border size="small">
        <el-table-column prop="docNo" label="核销单号" min-width="140" />
        <el-table-column prop="settleDate" label="日期" width="120" />
        <el-table-column label="金额" width="120" align="right">
          <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
        </el-table-column>
        <el-table-column prop="method" label="方式" width="90" />
        <el-table-column label="凭证号" min-width="150">
          <template #default="{ row }">
            <span v-if="row.voucherDocNo">{{ row.voucherDocNo }}</span>
            <el-tag v-else type="danger" size="small">未记账</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="remark" label="备注" min-width="140" />
      </el-table>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { customerApi, type BaseData } from '@/api/base'
import {
  listReceivables, settleReceivable, listSettlements, backfillSettlements,
  type ArapRecord, type BackfillResult, type Settlement
} from '@/api/finance'

const STATUS: Record<string, string> = { OPEN: '未核销', PARTIAL: '部分核销', SETTLED: '已结清' }
const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<ArapRecord[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const loading = ref(false)
const customers = ref<BaseData[]>([])
const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))

const settleVisible = ref(false)
const saving = ref(false)
const current = ref<ArapRecord | null>(null)
const form = ref<{ amount?: number; settleDate?: string; method: string; remark?: string }>({ method: 'BANK' })
const remaining = computed(() => current.value
  ? Number(current.value.amount || 0) - Number(current.value.settledAmount || 0) : 0)

const historyVisible = ref(false)
const history = ref<Settlement[]>([])
const backfilling = ref(false)

/** 历史补账：把「只核销没记账」的老数据补上，幂等可重复点 */
async function doBackfill() {
  backfilling.value = true
  try {
    const r = await backfillSettlements() as unknown as BackfillResult
    const lines = [
      `扫描核销单 ${r.total ?? 0} 条`,
      `本次补账 ${r.posted ?? 0} 条`,
      `已有凭证 ${r.existed ?? 0} 条`,
      `已关账跳过 ${r.skippedPeriodClosed ?? 0} 条`,
      `失败 ${r.failed ?? 0} 条`
    ]
    if (r.messages && r.messages.length) lines.push('', ...r.messages.slice(0, 10))
    ElMessageBox.alert(h('div', lines.map(t => h('div', t))), '历史核销补账结果',
      { type: r.failed ? 'warning' : 'success' })
    await load(pageNum.value)
  } finally { backfilling.value = false }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listReceivables({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined, status: status.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally { loading.value = false }
}

function openSettle(row: ArapRecord) {
  current.value = row
  form.value = { amount: Number((Number(row.amount || 0) - Number(row.settledAmount || 0)).toFixed(2)), method: 'BANK' }
  settleVisible.value = true
}

async function saveSettle() {
  if (saving.value) return
  if (!form.value.amount || form.value.amount <= 0) { ElMessage.warning('收款金额必须大于 0'); return }
  saving.value = true
  try {
    await settleReceivable(current.value!.id!, form.value as any)
    ElMessage.success('收款核销成功')
    settleVisible.value = false
    await load(pageNum.value)
  } finally { saving.value = false }
}

async function openHistory(row: ArapRecord) {
  current.value = row
  history.value = await listSettlements({ settleType: 'RECEIVE', targetId: row.id! }) as any as Settlement[]
  historyVisible.value = true
}

onMounted(async () => {
  await Promise.all([load(), customerApi.list({ pageNum: 1, pageSize: 200 }).then((r: any) => { customers.value = r.records })])
})
</script>

<style scoped>
.due { color: #f56c6c; font-weight: 600; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.6; margin-top: 4px; }
</style>
