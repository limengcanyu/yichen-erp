<template>
  <el-card>
    <div class="toolbar">
      <el-input v-model="keyword" placeholder="搜索票据单号/票号/客户..." clearable style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, value) in STATUS" :key="value" :label="label" :value="value" />
      </el-select>
      <el-checkbox v-model="onlyOverdue" style="margin-right: 12px" @change="load(1)">只看逾期</el-checkbox>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('fin:bill:create')" type="primary" @click="openCreate">收票登记</el-button>
    </div>

    <div class="hint">
      收票即记账并核销应收（借 1121 应收票据 / 贷 1122 应收账款）；之后托收、贴现、背书、拒付四种动作都是终态，没有反做。
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="票据单号" width="140" />
      <el-table-column prop="billNo" label="票号" min-width="140" show-overflow-tooltip />
      <el-table-column label="客户" width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ row.customerName || customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="类型" width="92">
        <template #default="{ row }">{{ TYPE[row.billType] || row.billType }}</template>
      </el-table-column>
      <el-table-column label="到期日" width="150">
        <template #default="{ row }">
          <span :class="{ overdue: isOverdue(row) }">{{ row.dueDate }}</span>
          <el-tag v-if="isOverdue(row)" type="danger" size="small" style="margin-left: 6px">
            逾期 {{ overdueDays(row) }} 天
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="票面金额" width="110" align="right">
        <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag :type="STATUS_TYPE[row.status] || 'info'">{{ STATUS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="凭证" width="150">
        <template #default="{ row }">
          <span :title="voucherTitle(row)">{{ row.actionVoucherNo || row.settleVoucherNo || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-dropdown v-if="row.status === 'RECEIVED' && hasPerm('fin:bill:action')"
            trigger="click" @command="(cmd: string) => openAction(row, cmd)">
            <el-button link type="primary">处理<el-icon><ArrowDown /></el-icon></el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="collect">托收</el-dropdown-item>
                <el-dropdown-item command="discount">贴现</el-dropdown-item>
                <el-dropdown-item command="endorse">背书抵付</el-dropdown-item>
                <el-dropdown-item command="dishonor" divided>拒付 / 退票</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <!-- 收票登记 -->
    <el-dialog v-model="createVisible" title="收票登记" width="620px">
      <el-form :model="form" label-width="96px">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="客户" required>
              <el-select v-model="form.customerId" filterable style="width: 100%" @change="onCustomerChange">
                <el-option v-for="c in customers" :key="c.id" :label="c.name" :value="c.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="票据类型" required>
              <el-select v-model="form.billType" style="width: 100%">
                <el-option label="银行承兑" value="BANK_ACCEPT" />
                <el-option label="商业承兑" value="COMMERCIAL_ACCEPT" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="票号" required>
              <el-input v-model="form.billNo" placeholder="票据上的号码" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="票面金额" required>
              <el-input-number v-model="form.amount" :min="0.01" :precision="2" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="出票人" required>
              <el-input v-model="form.drawer" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="承兑人">
              <el-input v-model="form.acceptor" placeholder="银承填银行名" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="出票日" required>
              <el-date-picker v-model="form.issueDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="到期日" required>
              <el-date-picker v-model="form.dueDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="收票日" required>
              <el-date-picker v-model="form.receivedDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="核销应收" required>
              <el-select v-model="form.receivableId" filterable style="width: 100%"
                :placeholder="form.customerId ? '选择这张票核销的应收单' : '请先选客户'">
                <el-option v-for="ar in receivables" :key="ar.id" :value="ar.id!"
                  :label="`${ar.docNo}（未结 ¥ ${money(remainingOf(ar))}）`" />
              </el-select>
              <div v-if="form.customerId && !receivables.length" class="hint">
                该客户没有未结清的应收单。票据不能无来源收票，请先开销售出库产生应收。
              </div>
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="备注">
              <el-input v-model="form.remark" type="textarea" :rows="2" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <div class="hint">保存后立即生成「借 1121 应收票据 / 贷 1122 应收账款」凭证并核销所选应收；票面不得超过应收未结金额。</div>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveCreate">保存并记账</el-button>
      </template>
    </el-dialog>

    <!-- 四个动作共用一个弹窗，按 action 切换内容 -->
    <el-dialog v-model="actionVisible" :title="ACTION_TITLE[action]" width="520px">
      <el-form label-width="96px">
        <el-form-item label="票据单号">{{ current?.docNo }}</el-form-item>
        <el-form-item label="票面金额">¥ {{ money(current?.amount || 0) }}</el-form-item>
        <el-form-item :label="action === 'dishonor' ? '退票日' : '动作日'" required>
          <el-date-picker v-model="actionForm.actionDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>

        <template v-if="action === 'discount'">
          <el-form-item label="年贴现率 %" required>
            <el-input-number v-model="actionForm.rate" :min="0" :precision="4" :step="0.1" style="width: 100%" />
          </el-form-item>
          <el-form-item label="剩余天数">{{ previewDays }} 天</el-form-item>
          <el-form-item label="贴现息">¥ {{ money(previewInterest) }}</el-form-item>
          <el-form-item label="实收金额">
            <strong>¥ {{ money(previewNet) }}</strong>
          </el-form-item>
        </template>

        <template v-if="action === 'endorse'">
          <el-form-item label="供应商" required>
            <el-select v-model="actionForm.supplierId" filterable style="width: 100%" @change="loadPayables">
              <el-option v-for="s in suppliers" :key="s.id" :label="s.name" :value="s.id!" />
            </el-select>
          </el-form-item>
          <el-form-item label="抵付应付" required>
            <el-select v-model="actionForm.payableId" filterable style="width: 100%"
              :placeholder="actionForm.supplierId ? '选择这张票抵付的应付单' : '请先选供应商'">
              <el-option v-for="ap in payables" :key="ap.id" :value="ap.id!"
                :label="`${ap.docNo}（未结 ¥ ${money(remainingOf(ap))}）`" />
            </el-select>
          </el-form-item>
        </template>

        <template v-if="action === 'dishonor'">
          <el-form-item label="拒付原因" required>
            <el-input v-model="actionForm.reason" type="textarea" :rows="2"
              placeholder="谁告知、凭什么（如「承兑行退回：出票人账户余额不足」）" />
          </el-form-item>
        </template>
      </el-form>

      <div class="hint">{{ ACTION_HINT[action] }}</div>
      <template #footer>
        <el-button @click="actionVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveAction">确定</el-button>
      </template>
    </el-dialog>

    <!-- 详情抽屉：字段 + 处理记录 -->
    <el-drawer v-model="detailVisible" title="票据详情" size="620px">
      <el-descriptions v-if="current" :column="2" border>
        <el-descriptions-item label="票据单号">{{ current.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="STATUS_TYPE[current.status!] || 'info'">{{ STATUS[current.status!] || current.status }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="客户">
          {{ current.customerName || customerMap[current.customerId!] || current.customerId }}
        </el-descriptions-item>
        <el-descriptions-item label="票据类型">{{ TYPE[current.billType!] || current.billType }}</el-descriptions-item>
        <el-descriptions-item label="票号">{{ current.billNo }}</el-descriptions-item>
        <el-descriptions-item label="票面金额">¥ {{ money(current.amount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="出票人">{{ current.drawer || '—' }}</el-descriptions-item>
        <el-descriptions-item label="承兑人">{{ current.acceptor || '—' }}</el-descriptions-item>
        <el-descriptions-item label="出票日">{{ current.issueDate }}</el-descriptions-item>
        <el-descriptions-item label="到期日">{{ current.dueDate }}</el-descriptions-item>
        <el-descriptions-item label="收票日">{{ current.receivedDate }}</el-descriptions-item>
        <el-descriptions-item label="核销应收">{{ current.sourceReceivableNo || '—' }}</el-descriptions-item>
        <el-descriptions-item label="收票凭证">{{ current.settleVoucherNo || '—' }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ current.remark || '—' }}</el-descriptions-item>
      </el-descriptions>

      <div v-if="current && current.status !== 'RECEIVED'" class="section">
        <div class="section-title">处理记录</div>
        <el-descriptions :column="2" border>
          <el-descriptions-item label="处理方式">{{ STATUS[current.status!] }}</el-descriptions-item>
          <el-descriptions-item label="处理日期">{{ current.actionDate }}</el-descriptions-item>
          <el-descriptions-item label="凭证号">{{ current.actionVoucherNo || '—' }}</el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISCOUNTED'" label="贴现率">
            {{ current.discountRate }}%
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISCOUNTED'" label="剩余天数">
            {{ current.discountDays }} 天
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISCOUNTED'" label="贴现息">
            ¥ {{ money(current.discountInterest || 0) }}
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISCOUNTED'" label="实收金额">
            ¥ {{ money(current.netAmount || 0) }}
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'ENDORSED'" label="抵付应付">
            {{ current.endorsePayableNo || '—' }}
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISHONORED'" label="拒付原因" :span="2">
            {{ current.dishonorReason || '—' }}
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISHONORED'" label="新开应收">
            {{ current.dishonorReceivableNo || '—' }}
          </el-descriptions-item>
        </el-descriptions>
        <div class="hint">
          四个动作都是终态：票据台账只有一条轨迹，纠错请走对应单据（拒付会新开一张应收，不回滚原核销）。
        </div>
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowDown } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { customerApi, supplierApi, type BaseData } from '@/api/base'
import { money } from '@/utils/format'
import {
  listBillReceivables, getBillReceivable, listBillReceivableOptions, listBillPayableOptions,
  createBillReceivable, collectBill, discountBill, endorseBill, dishonorBill,
  type ArapRecord, type BillReceivable, type BillReceivableSaveRequest, type BillActionRequest
} from '@/api/finance'

const STATUS: Record<string, string> = {
  RECEIVED: '在库', COLLECTED: '已托收', DISCOUNTED: '已贴现', ENDORSED: '已背书', DISHONORED: '已拒付'
}
const STATUS_TYPE: Record<string, string> = {
  RECEIVED: 'info', COLLECTED: 'success', DISCOUNTED: 'warning', ENDORSED: 'success', DISHONORED: 'danger'
}
const TYPE: Record<string, string> = { BANK_ACCEPT: '银行承兑', COMMERCIAL_ACCEPT: '商业承兑' }
const ACTION_TITLE: Record<string, string> = {
  collect: '票据托收', discount: '票据贴现', endorse: '背书抵付应付', dishonor: '拒付 / 退票'
}
const ACTION_HINT: Record<string, string> = {
  collect: '托收：借 1002 银行存款 / 贷 1121 应收票据。到账后票款进银行，票据出库。',
  discount: '贴现：借 1002 实收金额 + 借 6604 贴现息 / 贷 1121 票面。贴现息 = 票面 × 贴现率 × 剩余天数 ÷ 360。',
  endorse: '背书：借 2202 应付账款 / 贷 1121 应收票据，同时把所选应付核销掉。票面不得超过应付未结（票据不拆）。',
  dishonor: '拒付：借 1122 应收账款 / 贷 1121 应收票据，并新开一张应收（BILL_DISHONOR）。原应收保持已核销，不回滚。'
}

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<BillReceivable[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const onlyOverdue = ref(false)
const loading = ref(false)
const saving = ref(false)

const customers = ref<BaseData[]>([])
const suppliers = ref<BaseData[]>([])
const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))

const current = ref<BillReceivable | null>(null)
const detailVisible = ref(false)
const createVisible = ref(false)
const actionVisible = ref(false)
const action = ref('collect')
const receivables = ref<ArapRecord[]>([])
const payables = ref<ArapRecord[]>([])

const form = ref<BillReceivableSaveRequest>({ billType: 'BANK_ACCEPT' })
const actionForm = ref<BillActionRequest>({})

function today(): string {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

function remainingOf(row: ArapRecord) {
  return Number(row.amount || 0) - Number(row.settledAmount || 0)
}

function isOverdue(row: BillReceivable) {
  return row.status === 'RECEIVED' && !!row.dueDate && row.dueDate < today()
}

function overdueDays(row: BillReceivable) {
  if (!row.dueDate) return 0
  return Math.round((new Date(today()).getTime() - new Date(row.dueDate).getTime()) / 86400000)
}

function voucherTitle(row: BillReceivable) {
  return `收票凭证：${row.settleVoucherNo || '—'}；动作凭证：${row.actionVoucherNo || '—'}`
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listBillReceivables({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      status: status.value || undefined,
      onlyOverdue: onlyOverdue.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally { loading.value = false }
}

async function openCreate() {
  form.value = { billType: 'BANK_ACCEPT', receivedDate: today(), billNo: '', drawer: '', acceptor: '', remark: '' }
  receivables.value = []
  createVisible.value = true
}

async function onCustomerChange(customerId?: string) {
  form.value.receivableId = undefined
  receivables.value = customerId ? await listBillReceivableOptions(customerId) as any : []
  const picked = customers.value.find(c => c.id === customerId)
  form.value.customerName = picked?.name
}

async function saveCreate() {
  if (saving.value) return
  const f = form.value
  if (!f.customerId) { ElMessage.warning('请选择客户'); return }
  if (!f.billNo) { ElMessage.warning('票号必填'); return }
  if (!f.drawer) { ElMessage.warning('出票人必填'); return }
  if (!f.amount || f.amount <= 0) { ElMessage.warning('票面金额必须大于 0'); return }
  if (!f.issueDate || !f.dueDate) { ElMessage.warning('出票日与到期日必填'); return }
  if (!f.receivedDate) { ElMessage.warning('收票日必填'); return }
  if (!f.receivableId) { ElMessage.warning('必须选择核销的应收单'); return }
  saving.value = true
  try {
    await createBillReceivable(f)
    ElMessage.success('收票登记成功，已生成凭证并核销应收')
    createVisible.value = false
    await load(1)
  } finally { saving.value = false }
}

function openAction(row: BillReceivable, cmd: string) {
  current.value = row
  action.value = cmd
  actionForm.value = { actionDate: today(), rate: cmd === 'discount' ? 3.6 : undefined }
  payables.value = []
  actionVisible.value = true
}

const previewDays = computed(() => {
  if (!current.value?.dueDate || !actionForm.value.actionDate) return 0
  return Math.round((new Date(current.value.dueDate).getTime()
    - new Date(actionForm.value.actionDate).getTime()) / 86400000)
})

const previewInterest = computed(() => {
  const amount = Number(current.value?.amount || 0)
  const rate = Number(actionForm.value.rate || 0)
  const raw = amount * rate / 100 * previewDays.value / 360
  return Math.round(raw * 10000) / 10000
})

const previewNet = computed(() => Math.round((Number(current.value?.amount || 0) - previewInterest.value) * 10000) / 10000)

async function loadPayables(supplierId?: string) {
  actionForm.value.payableId = undefined
  if (!supplierId) { payables.value = []; return }
  payables.value = await listBillPayableOptions(supplierId) as any
}

async function saveAction() {
  if (saving.value) return
  const body = actionForm.value
  if (!body.actionDate) { ElMessage.warning('请选择动作日'); return }
  if (action.value === 'discount' && body.rate === undefined) { ElMessage.warning('请填写贴现率'); return }
  if (action.value === 'endorse' && (!body.supplierId || !body.payableId)) {
    ElMessage.warning('背书必须选供应商与应付单'); return
  }
  if (action.value === 'dishonor' && !body.reason?.trim()) { ElMessage.warning('拒付原因必填'); return }
  saving.value = true
  try {
    const id = current.value!.id!
    if (action.value === 'collect') await collectBill(id, body)
    else if (action.value === 'discount') await discountBill(id, body)
    else if (action.value === 'endorse') await endorseBill(id, body)
    else await dishonorBill(id, body)
    ElMessage.success(`${ACTION_TITLE[action.value]}成功`)
    actionVisible.value = false
    await load(pageNum.value)
  } finally { saving.value = false }
}

async function openDetail(row: BillReceivable) {
  current.value = await getBillReceivable(row.id!) as any
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([
    load(),
    customerApi.list({ pageNum: 1, pageSize: 200 }).then((r: any) => { customers.value = r.records }),
    supplierApi.list({ pageNum: 1, pageSize: 200 }).then((r: any) => { suppliers.value = r.records })
  ])
})
</script>

<style scoped>
.toolbar { margin-bottom: 12px; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.6; margin: 8px 0 12px; }
.overdue { color: #f56c6c; font-weight: 600; }
.pager { margin-top: 12px; justify-content: flex-end; }
.section { margin-top: 18px; }
.section-title { font-weight: 600; margin-bottom: 8px; }
</style>
