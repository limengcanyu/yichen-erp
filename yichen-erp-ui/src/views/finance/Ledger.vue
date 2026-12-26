<template>
  <el-card>
    <div class="toolbar">
      <el-select
        v-model="subjectCode" filterable clearable placeholder="选择科目（编码或名称）"
        style="width: 280px" @change="query"
      >
        <el-option
          v-for="s in subjects" :key="s.code"
          :label="`${s.code} ${s.name}`" :value="s.code"
        >
          <span class="opt-code">{{ s.code }}</span>
          <span class="opt-name">{{ s.name }}</span>
          <span class="opt-cat">{{ CATEGORY[s.category || ''] || '' }}</span>
          <span v-if="s.status === 'DISABLED'" class="opt-off">停用</span>
        </el-option>
      </el-select>
      <el-date-picker
        v-model="range" type="daterange" value-format="YYYY-MM-DD" :clearable="false"
        start-placeholder="开始日期" end-placeholder="截止日期"
        style="width: 260px; margin: 0 12px" @change="query"
      />
      <el-checkbox v-model="includeChildren" style="margin-right: 12px" @change="query">含下级科目</el-checkbox>
      <el-button type="primary" :loading="loading" @click="query">查询</el-button>
      <el-button :loading="exporting" :disabled="!subjectCode" @click="doExport">导出 Excel</el-button>
      <span class="hint">只统计已记账凭证；已冲销（VOID）凭证不计入，期末结转凭证计入</span>
    </div>

    <el-empty v-if="!subjectCode" description="请先选择一个科目，再查看明细账 / 总账" />

    <template v-else>
      <el-tabs v-model="tab">
        <!-- ------------------------------------------------------------ 明细账 -->
        <el-tab-pane label="明细账" name="detail" lazy>
          <el-alert
            v-if="futureTip" type="warning" :closable="false" show-icon
            class="future-tip" :title="futureTip"
          />

          <div v-if="detail" class="opening-bar">
            <span class="bar-label">期初余额（{{ currentFrom || '不限' }} 之前）</span>
            <span class="bar-amount">
              ¥ {{ $money(Math.abs(detail.openingBalance || 0)) }}
              <span :class="['dir', dirClass(detail.openingDirection)]">{{ detail.openingDirection || '平' }}</span>
            </span>
            <span v-if="detail.childCodes?.length" class="bar-extra">
              含下级：{{ detail.childCodes.join(', ') }}
            </span>
          </div>

          <el-table :data="detail?.rows || []" v-loading="loading" border size="small" max-height="520">
            <el-table-column prop="voucherDate" label="日期" width="104" />
            <el-table-column prop="docNo" label="凭证号" width="150" show-overflow-tooltip />
            <el-table-column prop="bizTypeName" label="业务类型" width="110" />
            <el-table-column prop="bizNo" label="业务单号" width="150" show-overflow-tooltip />
            <el-table-column prop="summary" label="摘要" min-width="220" show-overflow-tooltip />
            <el-table-column v-if="includeChildren" label="科目" width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.subjectCode }} {{ row.subjectName }}</template>
            </el-table-column>
            <el-table-column label="借方" width="120" align="right">
              <template #default="{ row }">{{ row.debitAmount ? $money(row.debitAmount) : '' }}</template>
            </el-table-column>
            <el-table-column label="贷方" width="120" align="right">
              <template #default="{ row }">{{ row.creditAmount ? $money(row.creditAmount) : '' }}</template>
            </el-table-column>
            <el-table-column label="方向" width="56" align="center">
              <template #default="{ row }">
                <span :class="['dir', dirClass(row.direction)]">{{ row.direction }}</span>
              </template>
            </el-table-column>
            <el-table-column label="余额" width="130" align="right">
              <template #default="{ row }">{{ $money(Math.abs(row.balance || 0)) }}</template>
            </el-table-column>
            <template #empty>
              <TableSkeleton v-if="loading" />
              <span v-else>该科目在所选期间内没有分录</span>
            </template>
          </el-table>

          <div v-if="detail" class="summary-bar">
            <span>本期合计 <b>借 {{ $money(detail.periodDebit || 0) }}</b> / <b>贷 {{ $money(detail.periodCredit || 0) }}</b>
              （{{ detail.totalRows }} 笔）</span>
            <span>本年累计 <b>借 {{ $money(detail.yearDebit || 0) }}</b> / <b>贷 {{ $money(detail.yearCredit || 0) }}</b>
              （{{ detail.yearFrom }} ~ {{ detail.yearTo }}）</span>
            <span class="closing">期末余额
              <b>¥ {{ $money(Math.abs(detail.closingBalance || 0)) }}</b>
              <span :class="['dir', dirClass(detail.closingDirection)]">{{ detail.closingDirection || '平' }}</span>
            </span>
          </div>
        </el-tab-pane>

        <!-- ------------------------------------------------------------ 总账 -->
        <el-tab-pane label="总账" name="general" lazy>
          <el-alert
            v-if="futureTip" type="warning" :closable="false" show-icon
            class="future-tip" :title="futureTip"
          />
          <el-table :data="general?.months || []" v-loading="loading" border size="small">
            <el-table-column prop="month" label="月份" width="110" />
            <el-table-column label="月初余额" width="140" align="right">
              <template #default="{ row }">{{ $money(Math.abs(row.openingBalance || 0)) }}</template>
            </el-table-column>
            <el-table-column label="本期借方" width="140" align="right">
              <template #default="{ row }">{{ row.debit ? $money(row.debit) : '' }}</template>
            </el-table-column>
            <el-table-column label="本期贷方" width="140" align="right">
              <template #default="{ row }">{{ row.credit ? $money(row.credit) : '' }}</template>
            </el-table-column>
            <el-table-column label="月末余额" width="140" align="right">
              <template #default="{ row }">{{ $money(Math.abs(row.closingBalance || 0)) }}</template>
            </el-table-column>
            <el-table-column label="方向" width="60" align="center">
              <template #default="{ row }">
                <span :class="['dir', dirClass(row.closingDirection)]">{{ row.closingDirection }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="voucherCount" label="凭证张数" width="100" align="right" />
            <el-table-column label="备注" min-width="160">
              <template #default="{ row }">
                <span v-if="row.partial" class="partial">当月未结，月末余额截至 {{ general?.asOf }}</span>
              </template>
            </el-table-column>
            <template #empty>
              <TableSkeleton v-if="loading" />
              <span v-else>该期间没有月份数据</span>
            </template>
          </el-table>

          <div v-if="general" class="summary-bar">
            <span>区间 {{ general.from }} ~ {{ general.to }}</span>
            <span>合计 <b>借 {{ $money(general.totalDebit || 0) }}</b> / <b>贷 {{ $money(general.totalCredit || 0) }}</b></span>
            <span class="closing">期末余额
              <b>¥ {{ $money(Math.abs(general.closingBalance || 0)) }}</b>
              <span :class="['dir', dirClass(general.closingDirection)]">{{ general.closingDirection || '平' }}</span>
            </span>
          </div>
        </el-tab-pane>
      </el-tabs>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getGeneralLedger, getLedger, listSubjects,
  type GeneralLedgerView, type LedgerView, type SubjectOption
} from '@/api/finance'
import { ensureBizTypes } from '@/utils/voucher'
import { money } from '@/utils/format'
import { downloadExcel } from '@/utils/download'

const CATEGORY: Record<string, string> = {
  ASSET: '资产', LIABILITY: '负债', EQUITY: '所有者权益', INCOME: '收入', EXPENSE: '费用'
}

const subjects = ref<SubjectOption[]>([])
const subjectCode = ref('')
const range = ref<string[]>([])
const includeChildren = ref(false)
const tab = ref<'detail' | 'general'>('detail')
const loading = ref(false)
const exporting = ref(false)
const detail = ref<LedgerView | null>(null)
const general = ref<GeneralLedgerView | null>(null)
const futureTip = ref('')
const currentFrom = ref('')

function dirClass(dir?: string) {
  if (dir === '借') return 'dir-debit'
  if (dir === '贷') return 'dir-credit'
  return 'dir-flat'
}

function today(): string {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

function monthStart(): string {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-01`
}

/** 默认区间 = 本年 1-1 ~ 今天（D8）：总账要看全年空月，明细账也能一眼看到全年发生额 */
function yearStart(): string {
  return `${new Date().getFullYear()}-01-01`
}

/** 查询：日期区间一律显式传参，不读 v-model（el-date-picker 挂载会回写一次，AGENTS.md 坑 68） */
function query() {
  load(range.value?.[0], range.value?.[1])
}

/** 导出（M92）：按当前 tab 导明细账或总账，日期区间显式取 range，不读 v-model（坑 68） */
async function doExport() {
  if (!subjectCode.value) return
  const from = range.value?.[0]
  const to = range.value?.[1]
  const url = tab.value === 'detail'
    ? '/v1/finance/reports/ledger/export'
    : '/v1/finance/reports/general-ledger/export'
  exporting.value = true
  try {
    await downloadExcel(url, { subjectCode: subjectCode.value, from, to, includeChildren: includeChildren.value },
      `${tab.value === 'detail' ? '明细账' : '总账'}_${subjectCode.value}.xlsx`)
  } finally { exporting.value = false }
}

async function load(from?: string, to?: string) {
  if (!subjectCode.value) {
    detail.value = null
    general.value = null
    return
  }
  loading.value = true
  currentFrom.value = from || ''
  try {
    const params = { subjectCode: subjectCode.value, from, to, includeChildren: includeChildren.value }
    const [d, g] = await Promise.all([
      getLedger(params),
      getGeneralLedger(params)
    ])
    detail.value = d
    general.value = g
    futureTip.value = buildFutureTip(d, to)
  } catch (e: any) {
    ElMessage.error(e?.message || '查询失败')
    detail.value = null
    general.value = null
    futureTip.value = ''
  } finally {
    loading.value = false
  }
}

/** D17：截止日之后还有分录时提示，否则「收入科目却显示借方余额」看着像 bug */
function buildFutureTip(view: LedgerView, to?: string) {
  if (!to || !view.futureCount) return ''
  return `截止 ${to} 之后该科目还有 ${view.futureCount} 条分录（借 ${money(view.futureDebit)} / 贷 ${money(view.futureCredit)}），未计入上面的余额；`
    + '如需核对期末真实余额，请把截止日放宽到这些凭证的日期。'
}

async function loadSubjects() {
  try {
    const list = await listSubjects() as any as SubjectOption[]
    subjects.value = (list || []).filter(s => !!s.code)
  } catch {
    subjects.value = []
  }
}

onMounted(async () => {
  await ensureBizTypes()
  await loadSubjects()
  // 等 picker 挂载期间的 v-model 回写完成后，再赋默认区间
  await nextTick()
  const from = yearStart()
  const to = today()
  range.value = [from, to]
  if (subjects.value.length > 0) {
    subjectCode.value = subjects.value[0].code
    await load(from, to)
  }
})
</script>

<style scoped>
.toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-bottom: 12px; }
.toolbar .hint { color: var(--el-text-color-secondary); font-size: 12px; }
.opt-code { display: inline-block; width: 56px; color: var(--el-text-color-secondary); }
.opt-cat { float: right; color: var(--el-text-color-placeholder); font-size: 12px; }
.opt-off { margin-left: 8px; color: var(--el-color-warning); font-size: 12px; }
.future-tip { margin-bottom: 10px; }
.opening-bar {
  display: flex; align-items: center; gap: 16px;
  padding: 8px 12px; margin-bottom: 8px;
  background: var(--el-fill-color-light); border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base); font-size: 13px;
}
.bar-label { color: var(--el-text-color-secondary); }
.bar-amount { font-weight: 600; }
.bar-extra { color: var(--el-text-color-placeholder); font-size: 12px; }
.summary-bar {
  display: flex; flex-wrap: wrap; gap: 24px; align-items: center;
  margin-top: 10px; padding: 8px 12px;
  background: var(--el-fill-color-light); border-radius: var(--el-border-radius-base); font-size: 13px;
}
.summary-bar .closing { margin-left: auto; }
.dir { margin-left: 4px; font-size: 12px; font-weight: 600; }
.dir-debit { color: var(--el-color-primary); }
.dir-credit { color: var(--el-color-warning); }
.dir-flat { color: var(--el-text-color-placeholder); }
.partial { color: var(--el-color-warning); font-size: 12px; }
</style>
