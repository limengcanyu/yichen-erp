<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword"
        placeholder="搜索单据号..."
        clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, key) in STATUS_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('sales:order:edit')" type="primary" style="margin-left: auto" @click="openCreate">
        新建销售订单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单据号" min-width="150" />
      <el-table-column prop="orderDate" label="订单日期" width="120" />
      <el-table-column label="客户" min-width="140">
        <template #default="{ row }">{{ customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="总金额" width="130" align="right">
        <template #default="{ row }">¥ {{ Number(row.totalAmount || 0).toFixed(2) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAGS[row.status] || 'info'">{{ STATUS_LABELS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="120" show-overflow-tooltip />
      <el-table-column label="操作" width="300" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('sales:order:edit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('sales:order:submit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="warning" @click="doAction(submitSalesOrder, row, '已提交')"
          >提交</el-button>
          <el-button
            v-if="hasPerm('sales:order:audit') && row.status === 'SUBMITTED'"
            link type="success" @click="doAction(approveSalesOrder, row, '已审核')"
          >审核</el-button>
          <el-button
            v-if="hasPerm('sales:order:audit') && row.status === 'SUBMITTED'"
            link type="warning" @click="doAction(rejectSalesOrder, row, '已驳回')"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('sales:order:close') && row.status === 'APPROVED'"
            link type="info" @click="doAction(closeSalesOrder, row, '已关闭')"
          >关闭</el-button>
          <el-button
            v-if="hasPerm('sales:order:delete') && row.status === 'DRAFT'"
            link type="danger" @click="handleDelete(row)"
          >删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, prev, pager, next"
      :total="total"
      :page-size="pageSize"
      :current-page="pageNum"
      @current-change="load"
    />

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" :title="form.id ? `编辑订单 - ${form.docNo}` : '新建销售订单'" width="860px" top="6vh">
      <el-form :model="form" label-width="90px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="客户" required>
              <el-select v-model="form.customerId" placeholder="选择客户" filterable style="width: 100%">
                <el-option v-for="c in customers" :key="c.id" :label="`${c.code} - ${c.name}`" :value="c.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="订单日期" required>
              <el-date-picker v-model="form.orderDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="220">
          <template #default="{ row }">
            <el-select v-model="row.materialId" placeholder="选择物料" filterable @change="row.price = defaultPrice(row.materialId)">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="数量" width="160">
          <template #default="{ row }">
            <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="单价" width="160">
          <template #default="{ row }">
            <el-input-number v-model="row.price" :min="0" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="金额" width="120" align="right">
          <template #default="{ row }">¥ {{ ((row.quantity || 0) * (row.price || 0)).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="70">
          <template #default="{ $index }">
            <el-button link type="danger" @click="form.items!.splice($index, 1)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="item-toolbar">
        <el-button size="small" @click="addItem">添加明细</el-button>
        <span class="total">合计：¥ {{ formTotal.toFixed(2) }}</span>
      </div>

      <el-form :model="form" label-width="90px" style="margin-top: 8px">
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" :title="`订单详情 - ${detail?.docNo || ''}`" size="560px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="STATUS_TAGS[detail?.status || ''] || 'info'">{{ STATUS_LABELS[detail?.status || ''] || detail?.status }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="客户">{{ customerMap[detail?.customerId!] || detail?.customerId }}</el-descriptions-item>
        <el-descriptions-item label="订单日期">{{ detail?.orderDate }}</el-descriptions-item>
        <el-descriptions-item label="总金额">¥ {{ Number(detail?.totalAmount || 0).toFixed(2) }}</el-descriptions-item>
        <el-descriptions-item label="审核时间">{{ detail?.auditTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <h4 style="margin: 16px 0 8px">明细（{{ detail?.items?.length || 0 }} 条）</h4>
      <el-table :data="detail?.items" border size="small">
        <el-table-column label="物料" min-width="160">
          <template #default="{ row }">{{ materialNameMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">{{ Number(row.quantity).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="已发" width="90" align="right">
          <template #default="{ row }">{{ Number(row.deliveredQty || 0).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="金额" width="110" align="right">
          <template #default="{ row }">¥ {{ Number(row.amount).toFixed(2) }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { materialApi, customerApi, type BaseData } from '@/api/base'
import {
  listSalesOrders, getSalesOrder, createSalesOrder, updateSalesOrder, deleteSalesOrder,
  submitSalesOrder, approveSalesOrder, rejectSalesOrder, closeSalesOrder,
  type SalesOrder, type SalesItem
} from '@/api/sales'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '已提交', APPROVED: '已审核', REJECTED: '已驳回', CLOSED: '已关闭'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger', CLOSED: 'info'
}

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<SalesOrder[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const loading = ref(false)

const customers = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const customerMap = computed(() =>
  Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const materialNameMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))
const priceMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, Number(m.salePrice || 0)])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<SalesOrder & { items: SalesItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<SalesOrder | null>(null)

const formTotal = computed(() =>
  (form.value.items || []).reduce((sum, it) => sum + (it.quantity || 0) * (it.price || 0), 0))

function defaultPrice(materialId?: number) {
  return materialId ? (priceMap.value[materialId] || 0) : 0
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listSalesOrders({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      status: status.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [cRes, mRes] = await Promise.all([
    customerApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ]) as any[]
  customers.value = cRes.records
  materials.value = mRes.records
}

function addItem() {
  form.value.items.push({ materialId: undefined, quantity: 1, price: 0 })
}

function openCreate() {
  form.value = { customerId: undefined, orderDate: today(), remark: '', items: [{ materialId: undefined, quantity: 1, price: 0 }] }
  formVisible.value = true
}

async function openEdit(row: SalesOrder) {
  const resp = await getSalesOrder(row.id!) as any
  form.value = {
    ...resp.order,
    items: (resp.items || []).map((it: any) => ({
      materialId: it.materialId, quantity: Number(it.quantity), price: Number(it.price), remark: it.remark
    }))
  }
  formVisible.value = true
}

async function save() {
  if (!form.value.customerId) {
    ElMessage.warning('请选择客户')
    return
  }
  const items = (form.value.items || []).filter(it => it.materialId)
  if (items.length === 0) {
    ElMessage.warning('请至少添加一条明细并选择物料')
    return
  }
  saving.value = true
  try {
    if (form.value.id) {
      await updateSalesOrder(form.value.id, { ...form.value, items })
    } else {
      await createSalesOrder({ ...form.value, items })
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function openDetail(row: SalesOrder) {
  const resp = await getSalesOrder(row.id!) as any
  detail.value = { ...resp.order, items: resp.items }
  detailVisible.value = true
}

async function doAction(fn: (id: number) => Promise<any>, row: SalesOrder, successMsg: string) {
  await fn(row.id!)
  ElMessage.success(successMsg)
  await load(pageNum.value)
}

async function handleDelete(row: SalesOrder) {
  await ElMessageBox.confirm(`确定删除订单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteSalesOrder(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

function today() {
  return new Date().toISOString().slice(0, 10)
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
.toolbar { margin-bottom: 12px; display: flex; align-items: center; }
.pager { margin-top: 12px; justify-content: flex-end; }
.item-toolbar { margin-top: 8px; display: flex; align-items: center; gap: 16px; }
.item-toolbar .total { font-weight: 600; color: #e6a23c; }
</style>
