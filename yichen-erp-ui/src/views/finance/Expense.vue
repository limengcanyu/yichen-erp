<template>
  <el-card>
    <el-alert
      type="info" :closable="false" show-icon style="margin-bottom: 12px"
      title="费用报销只记 66 开头的期间费用科目（销售/管理/研发/财务费用，不含 6401 主营业务成本与 6403 税金及附加），不拆税额（不能抵进项税）；审核通过即记账。已审核/已付款的单可以红冲：另出反向凭证、原凭证与历史期间都不动，跨月纠错请「本月红冲 + 本月重报」"
    />

    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="单号 / 报销人 / 凭证号" clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="s in STATUS_OPTIONS" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-select v-model="expenseType" placeholder="全部类别" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="t in options.expenseTypes" :key="t.value" :label="t.label" :value="t.value" />
      </el-select>
      <el-date-picker
        v-model="range" type="daterange" unlink-panels
        range-separator="至" start-placeholder="报销日期起" end-placeholder="报销日期止"
        value-format="YYYY-MM-DD" style="width: 260px; margin-right: 12px"
        @change="load(1)"
      />
      <el-checkbox v-model="onlySubmitted" style="margin-right: 12px" @change="load(1)">只看待审批</el-checkbox>
      <el-button @click="load(1)">搜索</el-button>
      <el-button
        v-if="hasPerm('fin:expense')" type="primary" style="margin-left: auto"
        @click="openCreate"
      >新建报销单</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单号" min-width="145" />
      <el-table-column prop="claimDate" label="报销日期" width="105" />
      <el-table-column prop="claimantName" label="报销人" width="90" />
      <el-table-column label="部门" width="90">
        <template #default="{ row }">{{ row.deptName || '-' }}</template>
      </el-table-column>
      <el-table-column label="类别" width="100">
        <template #default="{ row }">{{ typeLabel(row.expenseType) }}</template>
      </el-table-column>
      <el-table-column label="支付方式" width="112">
        <template #default="{ row }">
          <el-tag size="small" :type="row.payMethod === 'UNPAID' ? 'warning' : 'success'">{{ payLabel(row.payMethod) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="金额" width="105" align="right">
        <template #default="{ row }">{{ money(row.totalAmount) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="88">
        <template #default="{ row }">
          <el-tag size="small" :type="STATUS_TAGS[row.status]?.type || 'info'">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="凭证号" min-width="175" show-overflow-tooltip>
        <template #default="{ row }">
          <span>{{ row.voucherNo || '-' }}</span>
          <span v-if="row.payVoucherNo" style="color: #909399"> / {{ row.payVoucherNo }}</span>
          <span v-if="row.reverseVoucherNo" style="color: #f56c6c">
            / 红冲 {{ row.reverseVoucherNo }}<template v-if="row.reversePayVoucherNo">、{{ row.reversePayVoucherNo }}</template>
          </span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="320" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="(row.status === 'DRAFT' || row.status === 'REJECTED') && hasPerm('fin:expense')"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="(row.status === 'DRAFT' || row.status === 'REJECTED') && hasPerm('fin:expense')"
            link type="warning" :loading="isBusy('submit:' + row.id)" @click="doSubmit(row)"
          >提交</el-button>
          <el-button
            v-if="row.status === 'SUBMITTED' && hasPerm('fin:expense:audit')"
            link type="success" :loading="isBusy('approve:' + row.id)" @click="doApprove(row)"
          >审核</el-button>
          <el-button
            v-if="row.status === 'SUBMITTED' && hasPerm('fin:expense:audit')"
            link type="danger" :loading="isBusy('reject:' + row.id)" @click="doReject(row)"
          >驳回</el-button>
          <el-button
            v-if="row.status === 'APPROVED' && row.payMethod === 'UNPAID' && hasPerm('fin:expense:pay')"
            link type="success" @click="openPay(row)"
          >付款</el-button>
          <el-button
            v-if="(row.status === 'APPROVED' || row.status === 'PAID') && hasPerm('fin:expense:reverse')"
            link type="danger" @click="openReverse(row)"
          >红冲</el-button>
          <el-button
            v-if="(row.status === 'DRAFT' || row.status === 'REJECTED') && hasPerm('fin:expense')"
            link type="danger" :loading="isBusy('delete:' + row.id)" @click="handleDelete(row)"
          >删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination
      class="pager" layout="total, prev, pager, next"
      :total="total" :page-size="pageSize" :current-page="pageNum"
      @current-change="load"
    />

    <!-- 新建 / 编辑 -->
    <el-drawer v-model="formVisible" :title="editingId ? '编辑报销单' : '新建报销单'" size="760px">
      <el-form label-width="92px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="报销日期" required>
              <el-date-picker v-model="form.claimDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="报销人" required>
              <el-input v-model="form.claimantName" maxlength="64" placeholder="填写姓名（本期不接员工档案）" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="部门">
              <el-input v-model="form.deptName" maxlength="64" placeholder="选填，仅用于统计" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="费用类别" required>
              <el-select v-model="form.expenseType" style="width: 100%" @change="onTypeChange">
                <el-option v-for="t in options.expenseTypes" :key="t.value" :label="t.label" :value="t.value" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="支付方式" required>
              <el-select v-model="form.payMethod" style="width: 100%" @change="onPayMethodChange">
                <el-option v-for="p in options.payMethods" :key="p.value" :label="p.label" :value="p.value" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item v-if="form.payMethod !== 'UNPAID'" label="现金科目" required>
              <el-select v-model="form.cashSubjectCode" style="width: 100%">
                <el-option label="1001 库存现金" value="1001" />
                <el-option label="1002 银行存款" value="1002" />
              </el-select>
            </el-form-item>
            <el-form-item v-else label="贷方科目">
              <el-input model-value="2241 其他应付款（审核后待付款）" disabled />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="200" show-word-limit />
        </el-form-item>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">
        费用明细 <span class="count">{{ form.items.length }} 行</span>
        <span class="count" style="margin-left: 12px">合计 {{ money(formTotal) }}</span>
        <el-button link type="primary" style="margin-left: 12px" @click="addItem">添加一行</el-button>
      </div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="费用科目" min-width="220">
          <template #default="{ row }">
            <el-select v-model="row.subjectCode" filterable style="width: 100%" placeholder="选 66 开头期间费用科目">
              <el-option
                v-for="s in options.subjects" :key="s.code"
                :label="`${s.code} ${s.name}`" :value="s.code"
              />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="金额" width="140">
          <template #default="{ row }">
            <el-input-number v-model="row.amount" :min="0.01" :precision="2" :step="100" controls-position="right" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="摘要" min-width="200">
          <template #default="{ row }">
            <el-input v-model="row.summary" maxlength="200" placeholder="写进凭证行摘要，可空" />
          </template>
        </el-table-column>
        <el-table-column label="" width="60" align="center">
          <template #default="{ $index }">
            <el-button link type="danger" @click="removeItem($index)">删除</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span>还没有明细，点「添加一行」</span>
        </template>
      </el-table>

      <div style="margin-top: 16px; text-align: right">
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </div>
    </el-drawer>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" title="报销单详情" size="720px">
      <template v-if="detail">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="单号">{{ detail.claim.docNo }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag size="small" :type="STATUS_TAGS[detail.claim.status || '']?.type || 'info'">
              {{ statusLabel(detail.claim.status) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="金额">{{ money(detail.claim.totalAmount) }}</el-descriptions-item>
          <el-descriptions-item label="报销日期">{{ detail.claim.claimDate }}</el-descriptions-item>
          <el-descriptions-item label="报销人">{{ detail.claim.claimantName }}</el-descriptions-item>
          <el-descriptions-item label="部门">{{ detail.claim.deptName || '-' }}</el-descriptions-item>
          <el-descriptions-item label="类别">{{ typeLabel(detail.claim.expenseType) }}</el-descriptions-item>
          <el-descriptions-item label="支付方式">{{ payLabel(detail.claim.payMethod) }}</el-descriptions-item>
          <el-descriptions-item label="付款日">{{ detail.claim.paidDate || '-' }}</el-descriptions-item>
          <el-descriptions-item label="记账凭证">{{ detail.claim.voucherNo || '-' }}</el-descriptions-item>
          <el-descriptions-item label="付款凭证">{{ detail.claim.payVoucherNo || '-' }}</el-descriptions-item>
          <el-descriptions-item label="制单时间">{{ fmt(detail.claim.createdTime) }}</el-descriptions-item>
          <el-descriptions-item label="备注" :span="3">{{ detail.claim.remark || '-' }}</el-descriptions-item>
        </el-descriptions>

        <div class="doc-section__title" style="margin-top: 14px">费用明细</div>
        <el-table :data="detail.items" border size="small">
          <el-table-column prop="lineNo" label="#" width="50" />
          <el-table-column label="科目" min-width="200">
            <template #default="{ row }">{{ row.subjectCode }} {{ row.subjectName || '' }}</template>
          </el-table-column>
          <el-table-column label="金额" width="105" align="right">
            <template #default="{ row }">{{ money(row.amount) }}</template>
          </el-table-column>
          <el-table-column prop="summary" label="摘要" min-width="180" show-overflow-tooltip />
        </el-table>

        <template v-if="detail.claim.status === 'REVERSED'">
          <div class="doc-section__title" style="margin-top: 14px; color: #f56c6c">红冲记录</div>
          <el-descriptions :column="3" border size="small">
            <el-descriptions-item label="红冲日期">{{ detail.claim.reversedDate || '-' }}</el-descriptions-item>
            <el-descriptions-item label="费用红冲凭证">{{ detail.claim.reverseVoucherNo || '-' }}</el-descriptions-item>
            <el-descriptions-item label="付款红冲凭证">{{ detail.claim.reversePayVoucherNo || '无' }}</el-descriptions-item>
            <el-descriptions-item label="红冲原因" :span="3">{{ detail.claim.reverseReason || '-' }}</el-descriptions-item>
          </el-descriptions>
          <el-alert
            type="warning" :closable="false" show-icon style="margin-top: 8px"
            title="红冲不是作废：原记账凭证仍有效、历史期间数字不变，红冲凭证记在红冲当天"
          />
        </template>

        <ApprovalTrace biz-type="EXPENSE_CLAIM" :biz-id="detail.claim.id!" />
      </template>
    </el-drawer>

    <!-- 付款 -->
    <el-dialog v-model="payVisible" title="报销付款" width="460px">
      <el-alert
        type="info" :closable="false" show-icon style="margin-bottom: 12px"
        title="挂账报销付款：借 2241 其他应付款 / 贷 1001 或 1002。付款后单据到「已付款」，不可重复付款"
      />
      <el-form label-width="88px">
        <el-form-item label="单号">{{ paying?.docNo }}</el-form-item>
        <el-form-item label="金额">{{ money(paying?.totalAmount) }}</el-form-item>
        <el-form-item label="付款日期" required>
          <el-date-picker v-model="payForm.paidDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="付款科目" required>
          <el-select v-model="payForm.cashSubjectCode" style="width: 100%">
            <el-option label="1002 银行存款" value="1002" />
            <el-option label="1001 库存现金" value="1001" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="payForm.remark" maxlength="200" />
        </el-form-item>
      </el-form>
      <div style="text-align: right">
        <el-button @click="payVisible = false">取消</el-button>
        <el-button type="primary" :loading="payingBusy" @click="confirmPay">确认付款</el-button>
      </div>
    </el-dialog>

    <!-- 红冲 -->
    <el-dialog v-model="reverseVisible" title="红冲报销单" width="480px">
      <el-alert
        type="error" :closable="false" show-icon style="margin-bottom: 12px"
        title="红冲会另出反向凭证（原凭证仍有效、历史期间数字不变），单据到「已红冲」终态，不能撤回。跨月纠错请本月红冲后本月重新报销"
      />
      <el-form label-width="88px">
        <el-form-item label="单号">{{ reversing?.docNo }}</el-form-item>
        <el-form-item label="金额">{{ money(reversing?.totalAmount) }}</el-form-item>
        <el-form-item label="红冲原因" required>
          <el-input
            v-model="reverseReason" type="textarea" :rows="3" maxlength="200" show-word-limit
            placeholder="必填：谁批准、凭什么（会记进单据与两张红冲凭证的备注）"
          />
        </el-form-item>
      </el-form>
      <div style="text-align: right">
        <el-button @click="reverseVisible = false">取消</el-button>
        <el-button type="danger" :loading="reversingBusy" @click="confirmReverse">确认红冲</el-button>
      </div>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import {
  listExpenseClaims, getExpenseClaimOptions, getExpenseClaim, createExpenseClaim, updateExpenseClaim,
  deleteExpenseClaim, submitExpenseClaim, approveExpenseClaim, rejectExpenseClaim, payExpenseClaim,
  reverseExpenseClaim,
  type ExpenseClaim, type ExpenseClaimDetail, type ExpenseClaimOptions, type ExpenseClaimSaveRequest
} from '@/api/finance'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'
import TableSkeleton from '@/components/TableSkeleton.vue'

const STATUS_OPTIONS = [
  { value: 'DRAFT', label: '草稿' },
  { value: 'SUBMITTED', label: '待审批' },
  { value: 'APPROVED', label: '已审核待付款' },
  { value: 'PAID', label: '已付款' },
  { value: 'REJECTED', label: '已驳回' },
  { value: 'REVERSED', label: '已红冲' }
]
const STATUS_TAGS: Record<string, { type: 'success' | 'warning' | 'danger' | 'info' }> = {
  DRAFT: { type: 'info' },
  SUBMITTED: { type: 'warning' },
  APPROVED: { type: 'warning' },
  PAID: { type: 'success' },
  REJECTED: { type: 'danger' },
  REVERSED: { type: 'danger' }
}

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<ExpenseClaim[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const expenseType = ref('')
const range = ref<[string, string] | null>(null)
const onlySubmitted = ref(false)
const loading = ref(false)

const options = ref<ExpenseClaimOptions>({ subjects: [], expenseTypes: [], payMethods: [] })

function typeLabel(code?: string) {
  return options.value.expenseTypes.find(t => t.value === code)?.label || code || '-'
}

function payLabel(code?: string) {
  return options.value.payMethods.find(p => p.value === code)?.label || code || '-'
}

function statusLabel(code?: string) {
  return STATUS_OPTIONS.find(s => s.value === code)?.label || code || '-'
}

function fmt(value?: string) {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}

function money(value?: number) {
  if (value == null) return '¥0.00'
  return '¥' + Number(value).toFixed(2)
}

function today() {
  const d = new Date()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listExpenseClaims({
      pageNum: pageNum.value,
      pageSize,
      keyword: keyword.value || undefined,
      // 只看待审批优先：它是「今天该我处理的单」，与状态下拉互斥
      status: onlySubmitted.value ? undefined : (status.value || undefined),
      expenseType: expenseType.value || undefined,
      from: range.value?.[0],
      to: range.value?.[1],
      onlySubmitted: onlySubmitted.value || undefined
    })
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  options.value = await getExpenseClaimOptions()
}

// ---------------------------------------------------------------- 建单 / 改

interface DraftItem { subjectCode?: string; amount?: number; summary?: string }

const formVisible = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const form = ref<{
  claimDate: string; claimantName: string; deptName?: string; expenseType: string
  payMethod: string; cashSubjectCode?: string; remark?: string; items: DraftItem[]
}>({ claimDate: today(), claimantName: '', expenseType: 'TRAVEL', payMethod: 'UNPAID', items: [] })

const formTotal = computed(() =>
  form.value.items.reduce((sum, it) => sum + (Number(it.amount) || 0), 0))

function openCreate() {
  editingId.value = null
  const type = options.value.expenseTypes[0]
  form.value = {
    claimDate: today(), claimantName: '', deptName: '', expenseType: type?.value || 'TRAVEL',
    payMethod: 'UNPAID', cashSubjectCode: undefined, remark: '',
    items: [{ subjectCode: type?.defaultSubjectCode, amount: undefined, summary: '' }]
  }
  formVisible.value = true
}

async function openEdit(row: ExpenseClaim) {
  const data = await getExpenseClaim(row.id!)
  editingId.value = row.id!
  form.value = {
    claimDate: data.claim.claimDate || today(),
    claimantName: data.claim.claimantName || '',
    deptName: data.claim.deptName || '',
    expenseType: data.claim.expenseType || 'TRAVEL',
    payMethod: data.claim.payMethod || 'UNPAID',
    cashSubjectCode: data.claim.cashSubjectCode || undefined,
    remark: data.claim.remark || '',
    items: data.items.map(it => ({
      subjectCode: it.subjectCode, amount: it.amount, summary: it.summary || ''
    }))
  }
  formVisible.value = true
}

function addItem() {
  form.value.items.push({ subjectCode: undefined, amount: undefined, summary: '' })
}

function removeItem(index: number) {
  form.value.items.splice(index, 1)
}

/** 换类别时带出默认科目：只改还空着的行/或是默认科目的行，避免覆盖用户手选 */
function onTypeChange() {
  const def = options.value.expenseTypes.find(t => t.value === form.value.expenseType)?.defaultSubjectCode
  if (!def) return
  for (const item of form.value.items) {
    if (!item.subjectCode) item.subjectCode = def
  }
}

function onPayMethodChange() {
  if (form.value.payMethod === 'CASH') form.value.cashSubjectCode = '1001'
  else if (form.value.payMethod === 'BANK') form.value.cashSubjectCode = '1002'
  else form.value.cashSubjectCode = undefined
}

async function save() {
  if (saving.value) return
  const f = form.value
  if (!f.claimDate) { ElMessage.warning('请选择报销日期'); return }
  if (!f.claimantName || !f.claimantName.trim()) { ElMessage.warning('报销人不能为空'); return }
  if (f.items.length === 0) { ElMessage.warning('请至少添加一行费用明细'); return }
  const items = f.items.map(it => ({
    subjectCode: it.subjectCode || '',
    amount: Number(it.amount) || 0,
    summary: (it.summary || '').trim() || undefined
  }))
  if (items.some(it => !it.subjectCode)) { ElMessage.warning('每行都要选费用科目'); return }
  if (items.some(it => it.amount <= 0)) { ElMessage.warning('每行金额都要大于 0'); return }

  const payload: ExpenseClaimSaveRequest = {
    claimDate: f.claimDate,
    claimantName: f.claimantName.trim(),
    deptName: (f.deptName || '').trim() || undefined,
    expenseType: f.expenseType,
    payMethod: f.payMethod,
    cashSubjectCode: f.payMethod === 'UNPAID' ? undefined : f.cashSubjectCode,
    remark: (f.remark || '').trim() || undefined,
    items
  }
  saving.value = true
  try {
    if (editingId.value) {
      await updateExpenseClaim(editingId.value, payload)
      ElMessage.success('报销单已更新')
    } else {
      await createExpenseClaim(payload)
      ElMessage.success('报销单已保存为草稿')
    }
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

// ---------------------------------------------------------------- 状态流转

const doSubmit = rowLocked<ExpenseClaim>('submit', async (row) => {
  await submitExpenseClaim(row.id!)
  ElMessage.success('已提交审批')
  await load(pageNum.value)
})

const doApprove = rowLocked<ExpenseClaim>('approve', async (row) => {
  await ElMessageBox.confirm(
    row.payMethod === 'UNPAID'
      ? `确认审核报销单「${row.docNo}」吗？会立刻记账：借费用科目 / 贷 2241 其他应付款，之后还需付款；审核后如需撤销请用「红冲」`
      : `确认审核报销单「${row.docNo}」吗？会立刻记账并视为已付款：借费用科目 / 贷 ${row.cashSubjectCode || '现金科目'}；审核后如需撤销请用「红冲」`,
    '审核报销单', { type: 'warning' })
  await approveExpenseClaim(row.id!)
  ElMessage.success('已审核并记账')
  await load(pageNum.value)
})

const doReject = rowLocked<ExpenseClaim>('reject', async (row) => {
  const { value } = await ElMessageBox.prompt('请填写驳回原因（会记进单据备注与审批记录）', '驳回报销单', {
    inputType: 'textarea',
    inputValidator: (v: string) => (v && v.trim() ? true : '驳回原因必填')
  })
  await rejectExpenseClaim(row.id!, value)
  ElMessage.success('已驳回')
  await load(pageNum.value)
})

const handleDelete = rowLocked<ExpenseClaim>('delete', async (row) => {
  await ElMessageBox.confirm(`确认删除报销单「${row.docNo}」吗？只有草稿/被驳回的单能删`, '提示', { type: 'warning' })
  await deleteExpenseClaim(row.id!)
  ElMessage.success('已删除')
  await load(pageNum.value)
})

// ---------------------------------------------------------------- 详情

const detailVisible = ref(false)
const detail = ref<ExpenseClaimDetail | null>(null)

async function openDetail(row: ExpenseClaim) {
  detail.value = await getExpenseClaim(row.id!)
  detailVisible.value = true
}

// ---------------------------------------------------------------- 付款

const payVisible = ref(false)
const paying = ref<ExpenseClaim | null>(null)
const payingBusy = ref(false)
const payForm = ref<{ paidDate: string; cashSubjectCode: string; remark?: string }>({
  paidDate: today(), cashSubjectCode: '1002'
})

function openPay(row: ExpenseClaim) {
  paying.value = row
  payForm.value = { paidDate: today(), cashSubjectCode: '1002', remark: '' }
  payVisible.value = true
}

async function confirmPay() {
  if (!paying.value) return
  if (!payForm.value.paidDate) { ElMessage.warning('请选择付款日期'); return }
  payingBusy.value = true
  try {
    await payExpenseClaim(paying.value.id!, {
      paidDate: payForm.value.paidDate,
      cashSubjectCode: payForm.value.cashSubjectCode,
      remark: (payForm.value.remark || '').trim() || undefined
    })
    ElMessage.success('已付款并记账')
    payVisible.value = false
    await load(pageNum.value)
  } finally {
    payingBusy.value = false
  }
}

// ---------------------------------------------------------------- 红冲（M78）

const reverseVisible = ref(false)
const reversing = ref<ExpenseClaim | null>(null)
const reversingBusy = ref(false)
const reverseReason = ref('')

function openReverse(row: ExpenseClaim) {
  reversing.value = row
  reverseReason.value = ''
  reverseVisible.value = true
}

async function confirmReverse() {
  if (!reversing.value) return
  const reason = reverseReason.value.trim()
  // 前端必填：后端也校验（10001），这里先拦是为了少一次往返、也避免误点
  if (!reason) { ElMessage.warning('红冲原因必填：谁批准、凭什么'); return }
  reversingBusy.value = true
  try {
    await reverseExpenseClaim(reversing.value.id!, reason)
    ElMessage.success('已红冲，反向凭证已生成')
    reverseVisible.value = false
    await load(pageNum.value)
  } finally {
    reversingBusy.value = false
  }
}

onMounted(async () => {
  await loadOptions()
  await load(1)
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0;
  margin-bottom: 12px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}

.doc-section__title {
  font-weight: 600;
  margin-bottom: 8px;
}

.count {
  color: #909399;
  font-weight: 400;
  font-size: 12px;
}
</style>
