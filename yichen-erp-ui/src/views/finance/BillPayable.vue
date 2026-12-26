<template>
  <el-card>
    <div class="toolbar">
      <el-input v-model="keyword" placeholder="搜索票据单号/票号/供应商..." clearable style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, value) in STATUS" :key="value" :label="label" :value="value" />
      </el-select>
      <el-checkbox v-model="onlyOverdue" style="margin-right: 12px" @change="load(1)">只看逾期</el-checkbox>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('fin:bill-payable:create')" type="primary" @click="openCreate">开票登记</el-button>
    </div>

    <div class="hint">
      我方开票即记账并核销应付（借 2202 应付账款 / 贷 2201 应付票据）；到期付款（借 2201 / 贷 1002 银行）或
      退票（借 2201 / 贷 2202 并新开应付）都是终态，没有反做。
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="票据单号" width="140" />
      <el-table-column label="票号" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.billNo }}</template>
      </el-table-column>
      <el-table-column label="供应商" width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ row.supplierName || supplierMap[row.supplierId] || row.supplierId }}</template>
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
          <span :title="voucherTitle(row)">{{ actionVoucherNo(row) || row.settleVoucherNo || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <el-dropdown v-if="row.status === 'ISSUED' && hasPerm('fin:bill-payable:action')"
            trigger="click" @command="(cmd: string) => openAction(row, cmd)">
            <el-button link type="primary">处理<el-icon><ArrowDown /></el-icon></el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="pay">到期付款</el-dropdown-item>
                <el-dropdown-item command="dishonor" divided>退票</el-dropdown-item>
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

    <!-- 开票登记 -->
    <el-dialog v-model="createVisible" title="开票登记" width="620px">
      <el-form :model="form" label-width="96px">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="供应商" required>
              <el-select v-model="form.supplierId" filterable style="width: 100%" @change="onSupplierChange">
                <el-option v-for="s in suppliers" :key="s.id" :label="s.name" :value="s.id!" />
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
              <el-input v-model="form.billNo" placeholder="我方开出的票据号" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="票面金额" required>
              <el-input-number v-model="form.amount" :min="0.01" :precision="2" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="收款人">
              <el-input v-model="form.payee" placeholder="留空则取供应商名称" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="承兑人" required>
              <el-input v-model="form.acceptor" placeholder="银承填银行名，商承填我方公司名" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="开票日" required>
              <el-date-picker v-model="form.issueDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="到期日" required>
              <el-date-picker v-model="form.dueDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="核销应付" required>
              <el-select v-model="form.payableId" filterable style="width: 100%"
                :placeholder="form.supplierId ? '选择这张票核销的应付单' : '请先选供应商'">
                <el-option v-for="ap in payables" :key="ap.id" :value="ap.id!"
                  :label="`${ap.docNo}（未结 ¥ ${money(remainingOf(ap))}）`" />
              </el-select>
              <div v-if="form.supplierId && !payables.length" class="hint">
                该供应商没有未结清的应付单。票据不能无来源开票，请先做采购入库产生应付。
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
      <div class="hint">保存后立即生成「借 2202 应付账款 / 贷 2201 应付票据」凭证并核销所选应付；票面不得超过应付未结金额。</div>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveCreate">保存并记账</el-button>
      </template>
    </el-dialog>

    <!-- 两个动作共用一个弹窗 -->
    <el-dialog v-model="actionVisible" :title="ACTION_TITLE[action]" width="520px">
      <el-form label-width="96px">
        <el-form-item label="票据单号">{{ current?.docNo }}</el-form-item>
        <el-form-item label="票面金额">¥ {{ money(current?.amount || 0) }}</el-form-item>
        <el-form-item :label="action === 'dishonor' ? '退票日' : '付款日'" required>
          <el-date-picker v-model="actionForm.actionDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item v-if="action === 'dishonor'" label="退票原因" required>
          <el-input v-model="actionForm.reason" type="textarea" :rows="2"
            placeholder="谁告知、凭什么（如「承兑行退回：账户余额不足」）" />
        </el-form-item>
      </el-form>

      <div class="hint">{{ ACTION_HINT[action] }}</div>
      <template #footer>
        <el-button @click="actionVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveAction">确定</el-button>
      </template>
    </el-dialog>

    <!-- 详情抽屉 -->
    <el-drawer v-model="detailVisible" title="票据详情" size="620px">
      <el-descriptions v-if="current" :column="2" border>
        <el-descriptions-item label="票据单号">{{ current.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="STATUS_TYPE[current.status!] || 'info'">{{ STATUS[current.status!] || current.status }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="供应商">
          {{ current.supplierName || supplierMap[current.supplierId!] || current.supplierId }}
        </el-descriptions-item>
        <el-descriptions-item label="票据类型">{{ TYPE[current.billType!] || current.billType }}</el-descriptions-item>
        <el-descriptions-item label="票号">{{ current.billNo }}</el-descriptions-item>
        <el-descriptions-item label="票面金额">¥ {{ money(current.amount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="收款人">{{ current.payee || '—' }}</el-descriptions-item>
        <el-descriptions-item label="承兑人">{{ current.acceptor || '—' }}</el-descriptions-item>
        <el-descriptions-item label="开票日">{{ current.issueDate }}</el-descriptions-item>
        <el-descriptions-item label="到期日">{{ current.dueDate }}</el-descriptions-item>
        <el-descriptions-item label="核销应付">{{ current.sourcePayableNo || '—' }}</el-descriptions-item>
        <el-descriptions-item label="开票凭证">{{ current.settleVoucherNo || '—' }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ current.remark || '—' }}</el-descriptions-item>
      </el-descriptions>

      <div v-if="current && current.status !== 'ISSUED'" class="section">
        <div class="section-title">处理记录</div>
        <el-descriptions :column="2" border>
          <el-descriptions-item label="处理方式">{{ STATUS[current.status!] }}</el-descriptions-item>
          <el-descriptions-item :label="current.status === 'PAID' ? '付款日' : '退票日'">
            {{ current.payDate || current.dishonorDate || '—' }}
          </el-descriptions-item>
          <el-descriptions-item label="凭证号">{{ actionVoucherNo(current) || '—' }}</el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISHONORED'" label="新开应付">
            {{ current.dishonorPayableNo || '—' }}
          </el-descriptions-item>
          <el-descriptions-item v-if="current.status === 'DISHONORED'" label="退票原因" :span="2">
            {{ current.dishonorReason || '—' }}
          </el-descriptions-item>
        </el-descriptions>
        <div class="hint">
          两个动作都是终态：票据台账只有一条轨迹，纠错请走对应单据（退票会新开一张应付，不回滚原核销）。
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
import { supplierApi, type BaseData } from '@/api/base'
import { money } from '@/utils/format'
import {
  listBillPayables, getBillPayable, listBillPayableSourceOptions,
  createBillPayable, payBill, dishonorPayableBill,
  type ArapRecord, type BillPayable, type BillPayableSaveRequest, type BillPayableActionRequest
} from '@/api/finance'

const STATUS: Record<string, string> = { ISSUED: '已开票', PAID: '已付款', DISHONORED: '已退票' }
const STATUS_TYPE: Record<string, string> = { ISSUED: 'warning', PAID: 'success', DISHONORED: 'danger' }
const TYPE: Record<string, string> = { BANK_ACCEPT: '银行承兑', COMMERCIAL_ACCEPT: '商业承兑' }
const ACTION_TITLE: Record<string, string> = { pay: '到期付款', dishonor: '退票' }
const ACTION_HINT: Record<string, string> = {
  pay: '付款：借 2201 应付票据 / 贷 1002 银行存款。不经核销，票款一次付清。',
  dishonor: '退票：借 2201 应付票据 / 贷 2202 应付账款，并新开一张应付（BILL_PAYABLE_DISHONOR）。原应付保持已核销，不回滚。'
}

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<BillPayable[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const onlyOverdue = ref(false)
const loading = ref(false)
const saving = ref(false)

const suppliers = ref<BaseData[]>([])
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))

const current = ref<BillPayable | null>(null)
const detailVisible = ref(false)
const createVisible = ref(false)
const actionVisible = ref(false)
const action = ref('pay')
const payables = ref<ArapRecord[]>([])

const form = ref<BillPayableSaveRequest>({ billType: 'BANK_ACCEPT' })
const actionForm = ref<BillPayableActionRequest>({})

function today(): string {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

function remainingOf(row: ArapRecord) {
  return Number(row.amount || 0) - Number(row.settledAmount || 0)
}

function isOverdue(row: BillPayable) {
  return row.status === 'ISSUED' && !!row.dueDate && row.dueDate < today()
}

function overdueDays(row: BillPayable) {
  if (!row.dueDate) return 0
  return Math.round((new Date(today()).getTime() - new Date(row.dueDate).getTime()) / 86400000)
}

function actionVoucherNo(row: BillPayable) {
  return row.status === 'PAID' ? row.payVoucherNo : (row.status === 'DISHONORED' ? row.dishonorVoucherNo : undefined)
}

function voucherTitle(row: BillPayable) {
  return `开票凭证：${row.settleVoucherNo || '—'}；付款凭证：${row.payVoucherNo || '—'}；退票凭证：${row.dishonorVoucherNo || '—'}`
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listBillPayables({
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
  form.value = { billType: 'BANK_ACCEPT', issueDate: today(), billNo: '', payee: '', acceptor: '', remark: '' }
  payables.value = []
  createVisible.value = true
}

async function onSupplierChange(supplierId?: string) {
  form.value.payableId = undefined
  payables.value = supplierId ? await listBillPayableSourceOptions(supplierId) as any : []
  const picked = suppliers.value.find(s => s.id === supplierId)
  form.value.supplierName = picked?.name
}

async function saveCreate() {
  if (saving.value) return
  const f = form.value
  if (!f.supplierId) { ElMessage.warning('请选择供应商'); return }
  if (!f.billNo) { ElMessage.warning('票号必填'); return }
  if (!f.acceptor) { ElMessage.warning('承兑人必填'); return }
  if (!f.amount || f.amount <= 0) { ElMessage.warning('票面金额必须大于 0'); return }
  if (!f.issueDate || !f.dueDate) { ElMessage.warning('开票日与到期日必填'); return }
  if (!f.payableId) { ElMessage.warning('必须选择核销的应付单'); return }
  saving.value = true
  try {
    await createBillPayable(f)
    ElMessage.success('开票登记成功，已生成凭证并核销应付')
    createVisible.value = false
    await load(1)
  } finally { saving.value = false }
}

function openAction(row: BillPayable, cmd: string) {
  current.value = row
  action.value = cmd
  actionForm.value = { actionDate: today() }
  actionVisible.value = true
}

async function saveAction() {
  if (saving.value) return
  const body = actionForm.value
  if (!body.actionDate) { ElMessage.warning('请选择动作日'); return }
  if (action.value === 'dishonor' && !body.reason?.trim()) { ElMessage.warning('退票原因必填'); return }
  saving.value = true
  try {
    const id = current.value!.id!
    if (action.value === 'pay') await payBill(id, body)
    else await dishonorPayableBill(id, body)
    ElMessage.success(`${ACTION_TITLE[action.value]}成功`)
    actionVisible.value = false
    await load(pageNum.value)
  } finally { saving.value = false }
}

async function openDetail(row: BillPayable) {
  current.value = await getBillPayable(row.id!) as any
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([
    load(),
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
