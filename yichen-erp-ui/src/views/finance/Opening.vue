<template>
  <el-card>
    <el-alert type="info" :closable="false" show-icon class="tip">
      <template #title>
        期初余额是「启用期间之前」的累计余额：填启用期间，系统按「期间首日 - 1 天」落成一张期初凭证，因此查该期间的余额表时会自动进「期初余额」列，不混进本期发生额。
      </template>
      <div class="tip-sub">
        只允许资产、负债、所有者权益类科目（损益类上一年度已结转，不能有期初）；每行填借或贷一边，借贷合计必须相等。期初可随时重建，重建只删旧期初凭证，不动任何业务凭证。
      </div>
    </el-alert>

    <div class="toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <template v-if="view.exists && !editing">
        <el-button v-if="hasPerm('fin:opening:write')" type="primary" @click="startEdit">重建期初</el-button>
      </template>
      <span class="hint">
        期初只作余额起点，不改动已有业务凭证；本年利润（4103）的期初会并入它的「截至期末余额」
      </span>
    </div>

    <!-- 已录入：只读视图 -->
    <template v-if="view.exists && !editing">
      <el-descriptions :column="4" border class="summary">
        <el-descriptions-item label="启用期间">{{ view.period }}</el-descriptions-item>
        <el-descriptions-item label="期初日期">{{ view.voucherDate }}</el-descriptions-item>
        <el-descriptions-item label="期初凭证">{{ view.voucherNo }}</el-descriptions-item>
        <el-descriptions-item label="借贷合计">¥ {{ $money(view.totalAmount || 0) }}</el-descriptions-item>
      </el-descriptions>

      <el-alert
        v-if="(view.laterVoucherCount || 0) > 0" type="warning" :closable="false" show-icon class="later"
        :title="`期初日期之后已有 ${view.laterVoucherCount} 张凭证：重建期初会改变这些月份的余额起点，但不会改动任何已有凭证`"
      />

      <el-table :data="view.lines" border class="grid">
        <el-table-column prop="subjectCode" label="科目编码" width="110" />
        <el-table-column prop="subjectName" label="科目名称" min-width="160" />
        <el-table-column label="类别" width="110">
          <template #default="{ row }">{{ CATEGORY[row.category] || row.category || '-' }}</template>
        </el-table-column>
        <el-table-column label="借方" width="160" align="right">
          <template #default="{ row }">
            <span v-if="row.debitAmount">¥ {{ $money(row.debitAmount) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="贷方" width="160" align="right">
          <template #default="{ row }">
            <span v-if="row.creditAmount">¥ {{ $money(row.creditAmount) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
      </el-table>
    </template>

    <!-- 未录入 / 重建：编辑视图 -->
    <template v-else>
      <div class="form-line">
        <span class="label">启用期间</span>
        <el-date-picker
          v-model="period" type="month" value-format="YYYY-MM"
          placeholder="选择启用期间（如 2026-12）" style="width: 220px"
        />
        <span class="sub">期初日期 = {{ period ? openingDateOf(period) : '—' }}（期间首日 - 1 天）</span>
      </div>

      <el-table :data="rows" border class="grid">
        <el-table-column label="会计科目" min-width="260">
          <template #default="{ row, $index }">
            <el-select
              v-model="row.subjectCode" filterable placeholder="选择科目" style="width: 100%"
              @change="onSubjectChange($index)"
            >
              <el-option
                v-for="s in subjects" :key="s.code" :value="s.code"
                :label="`${s.code} ${s.name}`" :disabled="isUsed(s.code, $index)"
              />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="类别" width="110">
          <template #default="{ row }">{{ CATEGORY[categoryOf(row.subjectCode) || ''] || '-' }}</template>
        </el-table-column>
        <el-table-column label="借方" width="180">
          <template #default="{ row }">
            <el-input-number v-model="row.debitAmount" :min="0" :controls="false" :precision="4"
                             placeholder="0.0000" style="width: 100%" @change="clearOther(row, 'debit')" />
          </template>
        </el-table-column>
        <el-table-column label="贷方" width="180">
          <template #default="{ row }">
            <el-input-number v-model="row.creditAmount" :min="0" :controls="false" :precision="4"
                             placeholder="0.0000" style="width: 100%" @change="clearOther(row, 'credit')" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="80" align="center">
          <template #default="{ $index }">
            <el-button link type="danger" @click="removeRow($index)">删除</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span>还没有行，点下面「添加科目」开始录入</span>
        </template>
      </el-table>

      <div class="totals">
        <el-button @click="addRow">添加科目</el-button>
        <span class="sum">借方合计 <b>¥ {{ $money(debitSum) }}</b></span>
        <span class="sum">贷方合计 <b>¥ {{ $money(creditSum) }}</b></span>
        <el-alert
          v-if="rows.length" :type="balanced ? 'success' : 'error'" :closable="false" class="diff"
          :title="balanced ? '借贷平衡，可以保存' : `借贷不平衡，差额 ¥ ${$money(Math.abs(diff))}`"
        />
        <el-button
          type="primary" :loading="saving" :disabled="!period || !rows.length || !balanced"
          style="margin-left: auto" @click="submit"
        >{{ view.exists ? '重建期初' : '保存期初' }}</el-button>
        <el-button v-if="view.exists" @click="cancelEdit">取消</el-button>
      </div>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getOpening, listOpeningSubjects, saveOpening,
  type OpeningBalance, type OpeningSubject
} from '@/api/finance'
import { useUserStore } from '@/store/user'

const CATEGORY: Record<string, string> = {
  ASSET: '资产', LIABILITY: '负债', EQUITY: '所有者权益', INCOME: '收入', EXPENSE: '费用'
}

interface EditRow {
  subjectCode: string
  debitAmount: number | null
  creditAmount: number | null
}

const userStore = useUserStore()
const view = ref<OpeningBalance>({})
const subjects = ref<OpeningSubject[]>([])
const rows = ref<EditRow[]>([])
const period = ref<string>('')
const editing = ref(false)
const loading = ref(false)
const saving = ref(false)

const debitSum = computed(() => rows.value.reduce((s, r) => s + (r.debitAmount || 0), 0))
const creditSum = computed(() => rows.value.reduce((s, r) => s + (r.creditAmount || 0), 0))
const diff = computed(() => debitSum.value - creditSum.value)
const balanced = computed(() => rows.value.length > 0 && Math.abs(diff.value) < 0.00005)

function hasPerm(code?: string) { return userStore.hasPermission(code!) }

function openingDateOf(p: string) {
  const [y, m] = p.split('-').map(Number)
  if (!y || !m) return '—'
  const d = new Date(y, m - 1, 1)
  d.setDate(d.getDate() - 1)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

function categoryOf(code?: string) {
  return subjects.value.find(s => s.code === code)?.category
}

function isUsed(code: string, index: number) {
  return rows.value.some((r, i) => i !== index && r.subjectCode === code)
}

function onSubjectChange(index: number) {
  const row = rows.value[index]
  if (!row.debitAmount && !row.creditAmount) {
    const cat = categoryOf(row.subjectCode)
    // 资产默认借、负债/权益默认贷，只是省一次输入，用户随时可以改
    if (cat === 'LIABILITY' || cat === 'EQUITY') row.creditAmount = null
    else row.debitAmount = null
  }
}

/** 同一行只填一边：填了借方就清空贷方（后端也会拦，这里少一次报错） */
function clearOther(row: EditRow, side: 'debit' | 'credit') {
  if (side === 'debit' && row.debitAmount) row.creditAmount = null
  if (side === 'credit' && row.creditAmount) row.debitAmount = null
}

function addRow() {
  rows.value.push({ subjectCode: '', debitAmount: null, creditAmount: null })
}

function removeRow(index: number) {
  rows.value.splice(index, 1)
}

async function load() {
  loading.value = true
  try {
    view.value = await getOpening() as any as OpeningBalance
    if (!view.value.exists) {
      editing.value = true
      if (!period.value) period.value = defaultPeriod()
      if (!rows.value.length) rows.value = [{ subjectCode: '', debitAmount: null, creditAmount: null }]
    }
  } finally {
    loading.value = false
  }
}

function defaultPeriod() {
  const now = new Date()
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
}

function startEdit() {
  editing.value = true
  period.value = view.value.period || defaultPeriod()
  rows.value = (view.value.lines || []).map(l => ({
    subjectCode: l.subjectCode || '',
    debitAmount: l.debitAmount || null,
    creditAmount: l.creditAmount || null
  }))
  if (!rows.value.length) addRow()
}

function cancelEdit() {
  editing.value = false
  if (!view.value.exists) {
    rows.value = [{ subjectCode: '', debitAmount: null, creditAmount: null }]
  }
}

async function submit() {
  const lines = rows.value
    .filter(r => r.subjectCode)
    .map(r => ({
      subjectCode: r.subjectCode,
      debitAmount: r.debitAmount || undefined,
      creditAmount: r.creditAmount || undefined
    }))
  if (!lines.length) {
    ElMessage.warning('请至少录入一个科目')
    return
  }
  saving.value = true
  try {
    view.value = await saveOpening({ period: period.value, lines }) as any as OpeningBalance
    editing.value = false
    ElMessage.success('期初余额已保存')
  } finally {
    saving.value = false
  }
}

onMounted(async () => {
  subjects.value = await listOpeningSubjects()
  await load()
})
</script>

<style scoped>
.tip { margin-bottom: 12px; }
.tip-sub { margin-top: 4px; color: #606266; font-size: 12px; line-height: 1.6; }
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.summary { margin-bottom: 12px; }
.later { margin-bottom: 12px; }
.grid { margin-bottom: 12px; }
.form-line { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; }
.form-line .label { color: #606266; font-size: 13px; }
.form-line .sub { color: #909399; font-size: 12px; }
.totals { display: flex; align-items: center; gap: 16px; }
.totals .sum { color: #606266; font-size: 13px; }
.totals .sum b { color: #303133; font-weight: 600; }
.totals .diff { width: auto; }
.muted { color: #c0c4cc; }
</style>
