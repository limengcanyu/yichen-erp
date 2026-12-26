<template>
  <el-card>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <!-- ============================ 科目余额（M34，原页面逻辑未改） ============================ -->
      <el-tab-pane label="科目余额" name="balance">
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
      </el-tab-pane>

      <!-- ============================ 往来明细（M55） ============================ -->
      <el-tab-pane label="往来明细" name="arap">
        <el-alert type="info" :closable="false" show-icon class="tip">
          <template #title>
            期初客户欠款 / 供应商欠款逐笔录成「未清项」：账龄表、核销、客户信用敞口立刻认得它们，之后正常收款付款。这里不生成凭证——对方科目（实收资本 / 以前年度损益调整等）请在上面「科目余额」里定。
          </template>
          <div class="tip-sub">
            一个账套一张往来期初，保存即整单重建。单据日期默认期初日；老账套迁入的欠款建议填<b>原发票日期</b>，否则账龄会从期初日开始算。已发生核销的明细不能重建。
          </div>
        </el-alert>

        <div class="toolbar">
          <el-button :loading="arapLoading" @click="loadArap">刷新</el-button>
          <template v-if="arapView.exists && !arapEditing">
            <el-button v-if="hasPerm('fin:opening:write')" type="primary"
                       :disabled="(arapView.settledCount || 0) > 0" @click="startArapEdit">重建往来期初</el-button>
          </template>
          <span class="hint">期初往来与「科目余额」是明细侧与总额侧：差额只提示，不拦截保存</span>
        </div>

        <!-- 已录入：只读视图 -->
        <template v-if="arapView.exists && !arapEditing">
          <el-descriptions :column="4" border class="summary">
            <el-descriptions-item label="启用期间">{{ arapView.period || '—' }}</el-descriptions-item>
            <el-descriptions-item label="期初日期">{{ arapView.openingDate || '—' }}</el-descriptions-item>
            <el-descriptions-item label="期初应收">¥ {{ $money(arapView.receivableTotal || 0) }}</el-descriptions-item>
            <el-descriptions-item label="期初应付">¥ {{ $money(arapView.payableTotal || 0) }}</el-descriptions-item>
          </el-descriptions>

          <el-alert
            v-if="hasArapDifference" type="warning" :closable="false" show-icon class="later"
            :title="differenceText"
          />

          <el-alert
            v-if="(arapView.settledCount || 0) > 0" type="warning" :closable="false" show-icon class="later"
            :title="`已有 ${arapView.settledCount} 行发生核销，不能重建：重建会删掉这些行，核销单的落点就丢了。如需调整请先作废对应核销单`"
          />

          <el-table :data="arapView.lines" border class="grid" max-height="440">
            <el-table-column prop="docNo" label="期初单号" width="110" />
            <el-table-column label="方向" width="70">
              <template #default="{ row }">{{ row.direction === 'AR' ? '应收' : '应付' }}</template>
            </el-table-column>
            <el-table-column label="客户 / 供应商" min-width="200">
              <template #default="{ row }">
                <span v-if="row.partnerName">{{ row.partnerName }}</span>
                <span v-else class="muted">{{ row.partnerId }}</span>
              </template>
            </el-table-column>
            <el-table-column label="金额" width="140" align="right">
              <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
            </el-table-column>
            <el-table-column label="已核销" width="120" align="right">
              <template #default="{ row }">
                <span v-if="row.settledAmount">¥ {{ $money(row.settledAmount) }}</span>
                <span v-else class="muted">-</span>
              </template>
            </el-table-column>
            <el-table-column prop="bizDate" label="单据日期" width="115" />
            <el-table-column prop="dueDate" label="到期日" width="115" />
            <el-table-column label="状态" width="95">
              <template #default="{ row }">
                <el-tag :type="ARAP_STATUS[row.status || ''] || 'info'" size="small">
                  {{ ARAP_STATUS_TEXT[row.status || ''] || row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
          </el-table>
        </template>

        <!-- 未录入 / 重建：编辑视图 -->
        <template v-else>
          <div class="form-line">
            <span class="label">启用期间</span>
            <el-date-picker v-model="arapPeriod" type="month" value-format="YYYY-MM"
                            placeholder="选择启用期间" style="width: 200px" />
            <span class="sub">必须与「科目余额」的启用期间一致（期初日 = {{ arapPeriod ? openingDateOf(arapPeriod) : '—' }}）</span>
          </div>

          <div class="form-line">
            <span class="label">录入方向</span>
            <el-radio-group v-model="arapDirection" @change="onDirectionChange">
              <el-radio-button value="AR">应收（客户欠我）</el-radio-button>
              <el-radio-button value="AP">应付（我欠供应商）</el-radio-button>
            </el-radio-group>
            <span class="sub">金额必须大于 0：已收 / 已付的部分不要录期初，之后用核销处理</span>
          </div>

          <el-table :data="currentArapLines" border class="grid">
            <el-table-column :label="arapDirection === 'AR' ? '客户' : '供应商'" min-width="240">
              <template #default="{ row }">
                <el-select
                  v-model="row.partnerId" filterable remote clearable
                  :remote-method="searchPartners" :loading="partnerLoading"
                  placeholder="输入编码或名称搜索" style="width: 100%"
                >
                  <el-option
                    v-for="p in mergedPartnerOptions" :key="p.id" :value="p.id"
                    :label="`${p.code || ''} ${p.name || ''}`"
                  />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="金额" width="150">
              <template #default="{ row }">
                <el-input-number v-model="row.amount" :min="0" :controls="false" :precision="4"
                                 placeholder="0.0000" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="单据日期" width="160">
              <template #default="{ row }">
                <el-date-picker v-model="row.bizDate" type="date" value-format="YYYY-MM-DD"
                                placeholder="默认期初日" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="到期日" width="160">
              <template #default="{ row }">
                <el-date-picker v-model="row.dueDate" type="date" value-format="YYYY-MM-DD"
                                placeholder="默认按账期" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="备注" min-width="150">
              <template #default="{ row }">
                <el-input v-model="row.remark" placeholder="如 原发票号" />
              </template>
            </el-table-column>
            <el-table-column label="操作" width="80" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" @click="removeArapLine($index)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty>
              <span>还没有行，点下面「添加一行」开始录入</span>
            </template>
          </el-table>

          <div class="totals">
            <el-button @click="addArapLine">添加一行</el-button>
            <span class="sum">{{ arapDirection === 'AR' ? '应收' : '应付' }}合计 <b>¥ {{ $money(currentArapSum) }}</b></span>
            <span class="sum">应收 <b>¥ {{ $money(arSum) }}</b> / 应付 <b>¥ {{ $money(apSum) }}</b></span>
            <el-button type="primary" :loading="arapSaving" style="margin-left: auto" @click="submitArap">
              {{ arapView.exists ? '重建往来期初' : '保存往来期初' }}
            </el-button>
            <el-button v-if="arapView.exists" @click="cancelArapEdit">取消</el-button>
          </div>

          <el-alert
            v-if="editArapDifference" type="warning" :closable="false" show-icon class="later"
            :title="`与期初凭证（科目余额）不一致：${editDifferenceText}。保存不会被拦，请核对「科目余额」里的 1122 / 2202`"
          />
        </template>
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getOpening, listOpeningSubjects, saveOpening,
  getOpeningArap, saveOpeningArap,
  type OpeningBalance, type OpeningSubject, type OpeningArapView
} from '@/api/finance'
import { customerApi, supplierApi } from '@/api/base'
import { useUserStore } from '@/store/user'

const CATEGORY: Record<string, string> = {
  ASSET: '资产', LIABILITY: '负债', EQUITY: '所有者权益', INCOME: '收入', EXPENSE: '费用'
}

/** 未清项状态 → 标签样式/中文（与应收应付页保持同一套词） */
const ARAP_STATUS: Record<string, string> = { OPEN: 'warning', PARTIAL: '', SETTLED: 'success' }
const ARAP_STATUS_TEXT: Record<string, string> = { OPEN: '未结', PARTIAL: '部分核销', SETTLED: '已结清' }

interface EditRow {
  subjectCode: string
  debitAmount: number | null
  creditAmount: number | null
}

interface PartnerOption {
  id: string
  code?: string
  name?: string
}

interface ArapEditRow {
  direction: 'AR' | 'AP'
  partnerId: string | null
  amount: number | null
  bizDate: string | null
  dueDate: string | null
  remark: string
}

const userStore = useUserStore()
const activeTab = ref('balance')

// ---------------- 科目余额 ----------------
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

// ---------------- 往来明细 ----------------
const arapView = ref<OpeningArapView>({})
const arapEditing = ref(false)
const arapLoading = ref(false)
const arapSaving = ref(false)
const arapLoaded = ref(false)
const arapPeriod = ref('')
const arapDirection = ref<'AR' | 'AP'>('AR')
const arLines = ref<ArapEditRow[]>([])
const apLines = ref<ArapEditRow[]>([])
const partnerOptions = ref<PartnerOption[]>([])
/** 已出现在行里的单位：远端搜索结果换掉后仍要能显示名称，而不是回退成 id */
const pickedPartners = ref<Map<string, PartnerOption>>(new Map())
const partnerLoading = ref(false)

const currentArapLines = computed(() => (arapDirection.value === 'AR' ? arLines.value : apLines.value))
const arSum = computed(() => arLines.value.reduce((s, r) => s + (r.amount || 0), 0))
const apSum = computed(() => apLines.value.reduce((s, r) => s + (r.amount || 0), 0))
const currentArapSum = computed(() => (arapDirection.value === 'AR' ? arSum.value : apSum.value))
const mergedPartnerOptions = computed(() => {
  const seen = new Set<string>()
  const merged: PartnerOption[] = []
  for (const p of pickedPartners.value.values()) { seen.add(p.id); merged.push(p) }
  for (const p of partnerOptions.value) { if (!seen.has(p.id)) { seen.add(p.id); merged.push(p) } }
  return merged
})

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

// ---------------- 往来明细逻辑 ----------------

/** 差额只看 1 分钱以上，避免厘级尾差弹提示（AGENTS 坑 42） */
const hasArapDifference = computed(() =>
  Math.abs(arapView.value.arDifference || 0) >= 0.01 || Math.abs(arapView.value.apDifference || 0) >= 0.01)

const differenceText = computed(() => {
  const v = arapView.value
  return `与期初凭证（科目余额）不一致：应收明细 ¥${money(v.receivableTotal)} / 1122 ¥${money(v.glReceivable)}（${diffText(v.receivableTotal, v.glReceivable)}）；`
    + `应付明细 ¥${money(v.payableTotal)} / 2202 ¥${money(v.glPayable)}（${diffText(v.payableTotal, v.glPayable)}）。差额只作提示，请核对「科目余额」`
})

const editArapDifference = computed(() =>
  Math.abs(arSum.value - (arapView.value.glReceivable || 0)) >= 0.01
  || Math.abs(apSum.value - (arapView.value.glPayable || 0)) >= 0.01)

const editDifferenceText = computed(() =>
  `应收 ¥${money(arSum.value)} / 1122 ¥${money(arapView.value.glReceivable)}（${diffText(arSum.value, arapView.value.glReceivable)}）；`
  + `应付 ¥${money(apSum.value)} / 2202 ¥${money(arapView.value.glPayable)}（${diffText(apSum.value, arapView.value.glPayable)}）`)

function money(v?: number) {
  return Number(v || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

/** 明细侧与总额侧的差：只报「明细多了 / 少了多少」，不把负号直接糊在金额上 */
function diffText(detail?: number, gl?: number) {
  const d = Math.round(((detail || 0) - (gl || 0)) * 100) / 100
  if (Math.abs(d) < 0.01) return '一致'
  return d < 0 ? `明细少 ¥${money(Math.abs(d))}` : `明细多 ¥${money(d)}`
}

function onTabChange(name: string | number) {
  if (name === 'arap' && !arapLoaded.value) loadArap()
}

async function loadArap() {
  arapLoading.value = true
  try {
    arapView.value = await getOpeningArap() as any as OpeningArapView
    arapLoaded.value = true
    if (!arapView.value.exists) {
      arapEditing.value = true
      if (!arapPeriod.value) arapPeriod.value = view.value.period || period.value || defaultPeriod()
      if (!arLines.value.length && !apLines.value.length) addArapLine()
    }
    seedPickedPartners()
  } finally {
    arapLoading.value = false
  }
}

/** 已有行的单位塞进已选缓存，避免下拉显示成 id */
function seedPickedPartners() {
  const map = new Map<string, PartnerOption>()
  for (const l of arapView.value.lines || []) {
    if (l.partnerId) map.set(l.partnerId, { id: l.partnerId, code: l.partnerCode || '', name: l.partnerName || '' })
  }
  pickedPartners.value = map
}

function startArapEdit() {
  arapEditing.value = true
  arapPeriod.value = arapView.value.period || view.value.period || defaultPeriod()
  const toRow = (l: any, direction: 'AR' | 'AP'): ArapEditRow => ({
    direction,
    partnerId: l.partnerId || null,
    amount: l.amount || null,
    bizDate: l.bizDate || null,
    dueDate: l.dueDate || null,
    remark: l.remark || ''
  })
  arLines.value = (arapView.value.lines || []).filter(l => l.direction === 'AR').map(l => toRow(l, 'AR'))
  apLines.value = (arapView.value.lines || []).filter(l => l.direction === 'AP').map(l => toRow(l, 'AP'))
  seedPickedPartners()
  if (!arLines.value.length && !apLines.value.length) addArapLine()
  searchPartners('')
}

function cancelArapEdit() {
  arapEditing.value = false
  arLines.value = []
  apLines.value = []
  partnerOptions.value = []
}

function addArapLine() {
  currentArapLines.value.push({
    direction: arapDirection.value,
    partnerId: null,
    amount: null,
    bizDate: null,
    dueDate: null,
    remark: ''
  })
}

function removeArapLine(index: number) {
  currentArapLines.value.splice(index, 1)
}

function onDirectionChange() {
  partnerOptions.value = []
  searchPartners('')
}

/** 远端搜索客户/供应商：空关键字取前 50 条，有字按编码或名称匹配 */
async function searchPartners(keyword: string) {
  partnerLoading.value = true
  try {
    const api = arapDirection.value === 'AR' ? customerApi : supplierApi
    const page: any = await api.list({ pageNum: 1, pageSize: 50, keyword: keyword || undefined })
    partnerOptions.value = (page.records || []).map((p: any) => ({ id: p.id, code: p.code, name: p.name }))
  } finally {
    partnerLoading.value = false
  }
}

function rememberPartner(id: string | null) {
  if (!id) return
  const found = partnerOptions.value.find(p => p.id === id) || mergedPartnerOptions.value.find(p => p.id === id)
  if (found) pickedPartners.value.set(id, found)
}

async function submitArap() {
  for (const row of currentArapLines.value) rememberPartner(row.partnerId)
  const lines = [...arLines.value, ...apLines.value]
    // 用类型守卫而不是 `as string`：`partnerId` 在草稿里可为空，过滤后必须真的非空才拼进请求
    .filter((l): l is ArapEditRow & { partnerId: string; amount: number } =>
      !!l.partnerId && !!l.amount && l.amount > 0)
    .map(l => ({
      direction: l.direction,
      partnerId: l.partnerId,
      amount: l.amount as number,
      bizDate: l.bizDate || undefined,
      dueDate: l.dueDate || undefined,
      remark: l.remark || undefined
    }))
  if (!lines.length) {
    if (arapView.value.exists) {
      try {
        await ElMessageBox.confirm('当前没有任何明细，保存会清空全部期初往来（已核销的行会被拒绝）。确定继续？', '提示', { type: 'warning' })
      } catch {
        return
      }
    } else {
      ElMessage.warning('请至少录入一行（客户/供应商 + 金额）')
      return
    }
  }
  arapSaving.value = true
  try {
    arapView.value = await saveOpeningArap({ period: arapPeriod.value, lines }) as any as OpeningArapView
    arapEditing.value = false
    seedPickedPartners()
    ElMessage.success('期初往来已保存')
  } finally {
    arapSaving.value = false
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
