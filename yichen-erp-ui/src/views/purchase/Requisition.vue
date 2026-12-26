<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.keyword"
        placeholder="搜索单据号 / 外部单号..."
        clearable
        style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, key) in STATUS_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-select v-model="filters.sourceType" placeholder="全部来源" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="人工申请" value="MANUAL" />
        <el-option label="MES 推送" value="MES" />
      </el-select>
      <el-date-picker
        v-model="deliveryRange"
        type="daterange"
        value-format="YYYY-MM-DD"
        range-separator="~"
        start-placeholder="到货起"
        end-placeholder="到货止"
        clearable
        style="width: 240px; margin-right: 12px"
        @change="load(1)"
      />
      <el-checkbox v-model="noDelivery" style="margin-right: 12px" @change="load(1)">只看无交期</el-checkbox>
      <el-button @click="load(1)">搜索</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="hasPerm('purchase:requisition:edit')" type="primary" @click="openCreate">
        新建请购单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="请购单号" min-width="150" />
      <el-table-column prop="requestDate" label="请购日期" width="120" />
      <el-table-column label="需求到货" width="110">
        <template #default="{ row }">
          <span :class="row.earliestDeliveryDate ? '' : 'no-due'">
            {{ row.earliestDeliveryDate || '未定' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="来源" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.sourceType === 'MES' ? 'warning' : 'info'" effect="plain">
            {{ SOURCE_LABELS[row.sourceType] || row.sourceType }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="externalNo" label="外部单号" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.externalNo || '-' }}</template>
      </el-table-column>
      <el-table-column label="建议金额" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAGS[row.status] || 'info'">{{ STATUS_LABELS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="转单" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.convertedOrderNos || row.convertedOrderNo || '-' }}</template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      <el-table-column label="操作" width="300" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:edit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:submit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="warning" :loading="isBusy('req-action:' + row.id)" @click="doAction(submitRequisition, row, '已提交')"
          >提交</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:audit') && row.status === 'SUBMITTED'"
            link type="success" :loading="isBusy('req-action:' + row.id)" @click="doAction(approveRequisition, row, '已审核')"
          >审核</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('req-action:' + row.id)" @click="handleReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:audit') && row.status === 'REJECTED'"
            link type="info" :loading="isBusy('req-action:' + row.id)" @click="doAction(reopenRequisition, row, '已回退草稿')"
          >回草稿</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:convert') && row.status === 'APPROVED'"
            link type="success" @click="openConvert(row)"
          >转采购订单</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:convert') && row.status === 'APPROVED'"
            link type="primary" :loading="autoConvertingId === row.id" @click="handleConvertAuto(row)"
          >按默认供应商转单</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:convert')
              && (row.status === 'SUBMITTED' || row.status === 'APPROVED' || row.status === 'CONVERTED')"
            link type="info" :loading="isBusy('req-action:' + row.id)" @click="handleClose(row)"
          >{{ row.status === 'SUBMITTED' ? '作废' : '关闭' }}</el-button>
          <el-button
            v-if="hasPerm('purchase:requisition:delete') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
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
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :page-sizes="sizes"
      :page-size="pageSize"
      :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" width="880px" top="6vh" :close-on-click-modal="false">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ form.id ? '编辑请购单' : '新建请购单' }}</span>
          <span v-if="form.docNo" class="no">{{ form.docNo }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">基本信息</div>
        <el-form :model="form" label-width="82px">
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="请购日期" required>
                <el-date-picker v-model="form.requestDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="外部单号">
                <el-input v-model="form.externalNo" disabled placeholder="系统推送时由调用方带入" />
              </el-form-item>
            </el-col>
          </el-row>
        </el-form>
        <div class="doc-hint">请购单只回答「买什么、买多少」，不指定供应商；审核通过后转采购订单时再定供应商与成交价。</div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          请购明细 <span class="count">{{ form.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="form.items" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="220">
              <template #default="{ row }">
                <el-select v-model="row.materialId" placeholder="选择物料" filterable>
                  <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="数量" width="140">
              <template #default="{ row }">
                <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="建议单价" width="140">
              <template #default="{ row }">
                <el-input-number v-model="row.price" :min="0" :precision="4" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="需求到货日" width="150">
              <template #default="{ row }">
                <el-date-picker
                  v-model="row.deliveryDate"
                  type="date"
                  value-format="YYYY-MM-DD"
                  placeholder="可空"
                  style="width: 100%"
                />
              </template>
            </el-table-column>
            <el-table-column label="金额" width="120" align="right" class-name="amount">
              <template #default="{ row }">¥ {{ $money((row.quantity || 0) * (row.price || 0)) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="62" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" @click="form.items!.splice($index, 1)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
          <button type="button" class="doc-add" @click="addItem">
            <el-icon><Plus /></el-icon>
            添加明细行
          </button>
        </div>
        <div class="doc-total">
          <span class="doc-total__label">合计金额</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(formTotal) }}</span>
        </div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">备注</div>
        <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="需求原因、期望到货时间等（选填）" />
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 转采购订单：这里才指定供应商；每行可只转剩余量的一部分（M12-F） -->
    <el-dialog v-model="convertVisible" width="720px" title="转采购订单">
      <el-form label-width="90px">
        <el-form-item label="请购单">
          <span>{{ convertTarget?.docNo }}（¥ {{ $money(convertTarget?.totalAmount || 0) }}）</span>
        </el-form-item>
        <el-form-item label="供应商" required>
          <el-select v-model="convertSupplierId" placeholder="选择供应商" filterable style="width: 100%">
            <el-option v-for="s in suppliers" :key="s.id" :label="`${s.code} - ${s.name}`" :value="s.id!" />
          </el-select>
        </el-form-item>
      </el-form>
      <el-table :data="convertLines" border size="small" class="convert-lines">
        <el-table-column type="index" label="#" width="44" align="center" />
        <el-table-column label="物料" min-width="170">
          <template #default="{ row }">{{ detailMaterialMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column prop="quantity" label="请购" width="86" align="right" />
        <el-table-column label="已转" width="86" align="right">
          <template #default="{ row }">{{ row.convertedQty || 0 }}</template>
        </el-table-column>
        <el-table-column label="剩余" width="86" align="right">
          <template #default="{ row }">{{ row.remaining }}</template>
        </el-table-column>
        <el-table-column label="本次转数量" width="150" align="right">
          <template #default="{ row }">
            <el-input-number
              v-model="row.convertQty" :min="0" :max="row.remaining" :precision="2"
              :step="1" size="small" controls-position="right" style="width: 120px"
              :disabled="row.remaining <= 0"
            />
          </template>
        </el-table-column>
      </el-table>
      <div class="doc-hint">
        默认按剩余量全转；只买一部分时改小「本次转数量」，剩余量留在这张请购单上，随时可以再转。
        单价取建议单价，缺失则取物料采购价。
      </div>
      <template #footer>
        <el-button @click="convertVisible = false">取消</el-button>
        <el-button type="primary" :loading="converting" @click="doConvert">生成采购订单</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="620px">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">请购单</span>
          <span class="no">{{ detail?.docNo }}</span>
          <el-tag :type="STATUS_TAGS[detail?.status || ''] || 'info'" size="small">
            {{ STATUS_LABELS[detail?.status || ''] || detail?.status }}
          </el-tag>
        </div>
      </template>

      <el-descriptions :column="2" border>
        <el-descriptions-item label="来源">{{ SOURCE_LABELS[detail?.sourceType || ''] || detail?.sourceType }}</el-descriptions-item>
        <el-descriptions-item label="请购日期">{{ detail?.requestDate }}</el-descriptions-item>
        <el-descriptions-item label="外部单号">{{ detail?.externalNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="建议金额">¥ {{ $money(detail?.totalAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="审核时间">{{ detail?.auditTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="转单">
          {{ detail?.convertedOrderNos || detail?.convertedOrderNo || '-' }}
        </el-descriptions-item>
        <el-descriptions-item label="需求到货（最早）">
          <span :class="detail?.earliestDeliveryDate ? '' : 'no-due'">
            {{ detail?.earliestDeliveryDate || '未定' }}
          </span>
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section" style="margin-top: 20px">
        <div class="doc-section__title">
          请购明细 <span class="count">{{ detailItems.length }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="detailItems" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="180">
              <template #default="{ row }">{{ detailMaterialMap[row.materialId] || row.materialId }}</template>
            </el-table-column>
            <el-table-column prop="quantity" label="请购" width="80" align="right" />
            <el-table-column label="已转" width="80" align="right">
              <template #default="{ row }">{{ row.convertedQty || 0 }}</template>
            </el-table-column>
            <el-table-column label="剩余" width="80" align="right">
              <template #default="{ row }">{{ remaining(row) }}</template>
            </el-table-column>
            <el-table-column label="需求到货日" width="110">
              <template #default="{ row }">
                <span :class="row.deliveryDate ? '' : 'no-due'">{{ row.deliveryDate || '未定' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="建议单价" width="96" align="right">
              <template #default="{ row }">{{ $money(row.price) }}</template>
            </el-table-column>
            <el-table-column label="金额" width="104" align="right" class-name="amount">
              <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
            </el-table-column>
          </el-table>
        </div>
        <div class="doc-total">
          <span class="doc-total__label">合计金额</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(detail?.totalAmount || 0) }}</span>
        </div>
      </div>

      <ApprovalTrace biz-type="PURCHASE_REQUISITION" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { materialApi, supplierApi, type BaseData } from '@/api/base'
import {
  listRequisitions, getRequisition, createRequisition, updateRequisition, deleteRequisition,
  submitRequisition, approveRequisition, rejectRequisition, reopenRequisition,
  convertRequisition, convertRequisitionAuto, closeRequisition, type ConvertLine,
  type PurchaseRequisition, type RequisitionItem
} from '@/api/purchase'
import { isBusy, runLocked, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已审批',
  REJECTED: '已驳回', CONVERTED: '已转单', CLOSED: '已关闭'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success',
  REJECTED: 'danger', CONVERTED: 'success', CLOSED: 'info'
}
const SOURCE_LABELS: Record<string, string> = { MANUAL: '人工申请', MES: 'MES 推送' }

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<PurchaseRequisition[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { keyword: 'string', status: 'string', sourceType: 'string' }
})

/** 到货日区间：选「无交期」时与区间互斥（区间按有交期的行过滤） */
const deliveryRange = ref<[string, string] | null>(null)
const noDelivery = ref(false)

const suppliers = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])

const formVisible = ref(false)
const saving = ref(false)
const form = ref<PurchaseRequisition & { items: RequisitionItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<PurchaseRequisition | null>(null)
const detailItems = ref<RequisitionItem[]>([])
const detailMaterialMap = ref<Record<string, string>>({})

const convertVisible = ref(false)
const converting = ref(false)
const convertTarget = ref<PurchaseRequisition | null>(null)
const convertSupplierId = ref<string>()
/** 转单弹窗的行：每行单独记录本次转多少（默认 = 剩余量） */
const convertLines = ref<any[]>([])
const remaining = (row: any) => Number(row.quantity || 0) - Number(row.convertedQty || 0)
const autoConvertingId = ref<string | null>(null)

const formTotal = computed(() =>
  (form.value.items || []).reduce((sum, it) => sum + (it.quantity || 0) * (it.price || 0), 0))

function params() {
  return {
    keyword: filters.keyword ? String(filters.keyword) : undefined,
    status: filters.status ? String(filters.status) : undefined,
    sourceType: filters.sourceType ? String(filters.sourceType) : undefined,
    deliveryFrom: !noDelivery.value && deliveryRange.value ? deliveryRange.value[0] : undefined,
    deliveryTo: !noDelivery.value && deliveryRange.value ? deliveryRange.value[1] : undefined,
    noDelivery: noDelivery.value || undefined
  }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listRequisitions({ pageNum: pageNum.value, pageSize: pageSize.value, ...params() }) as any
    records.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated } = await collectAll<PurchaseRequisition>((pageNum, pageSize) =>
      listRequisitions({ pageNum, pageSize, ...params() }) as any
    )
    const columns: CsvColumn<PurchaseRequisition>[] = [
      { title: '请购单号', value: row => row.docNo },
      { title: '请购日期', value: row => row.requestDate },
      { title: '需求到货日', value: row => row.earliestDeliveryDate },
      { title: '来源', value: row => SOURCE_LABELS[row.sourceType as string] || row.sourceType },
      { title: '外部单号', value: row => row.externalNo },
      { title: '建议金额', value: row => row.totalAmount ?? 0, digits: 2 },
      { title: '状态', value: row => STATUS_LABELS[row.status as string] || row.status },
      { title: '转采购订单', value: row => row.convertedOrderNo },
      { title: '备注', value: row => row.remark }
    ]
    downloadCsv(stampedName('请购单'), toCsv(columns, rows))
    ElMessage.success(truncated ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

async function loadOptions() {
  const [sRes, mRes] = await Promise.all([
    supplierApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ]) as any[]
  suppliers.value = sRes.records
  materials.value = mRes.records
}

function addItem() {
  form.value.items.push({ materialId: undefined, quantity: 1, price: 0 })
}

function openCreate() {
  form.value = { requestDate: today(), remark: '', items: [{ materialId: undefined, quantity: 1, price: 0 }] }
  formVisible.value = true
}

async function openEdit(row: PurchaseRequisition) {
  const resp = await getRequisition(row.id!) as any
  form.value = {
    ...resp.requisition,
    items: (resp.items || []).map((it: any) => ({
      materialId: it.materialId, quantity: Number(it.quantity), price: Number(it.price),
      deliveryDate: it.deliveryDate || undefined, remark: it.remark
    }))
  }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  const items = (form.value.items || []).filter(it => it.materialId)
  if (items.length === 0) {
    ElMessage.warning('请至少添加一条明细并选择物料')
    return
  }
  saving.value = true
  try {
    const payload: PurchaseRequisition = {
      requestDate: form.value.requestDate, remark: form.value.remark, items
    }
    if (form.value.id) {
      await updateRequisition(form.value.id, payload)
    } else {
      await createRequisition(payload)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function openDetail(row: PurchaseRequisition) {
  const resp = await getRequisition(row.id!) as any
  detail.value = resp.requisition
  detailItems.value = resp.items || []
  detailMaterialMap.value = Object.fromEntries(
    (resp.materials || []).map((m: any) => [String(m.id), `${m.code} - ${m.name}`])
  )
  detailVisible.value = true
}

async function doActionRaw(fn: (id: string | number) => Promise<any>, row: PurchaseRequisition, successMsg: string) {
  await fn(row.id!)
  ElMessage.success(successMsg)
  await load(pageNum.value)
}

const doAction = (fn: (id: string | number) => Promise<any>, row: any, successMsg: string) =>
  runLocked('req-action:' + row.id, () => doActionRaw(fn, row, successMsg))

/** 作废/关闭要先确认：已提交的单据作废后不能再转采购订单 */
async function handleClose(row: PurchaseRequisition) {
  const isVoid = row.status === 'SUBMITTED'
  try {
    await ElMessageBox.confirm(
      isVoid
        ? `作废后「${row.docNo}」不能再转采购订单，确认作废？`
        : `关闭「${row.docNo}」后将不再参与后续采购，确认关闭？`,
      isVoid ? '作废请购单' : '关闭请购单',
      { type: 'warning' }
    )
  } catch {
    return
  }
  await doAction(closeRequisition, row, isVoid ? '已作废' : '已关闭')
}

async function openConvert(row: PurchaseRequisition) {
  convertTarget.value = row
  convertSupplierId.value = undefined
  convertLines.value = []
  convertVisible.value = true
  // 列表接口没有行数据，弹窗要打开时再取一次明细拿已转量
  const resp = await getRequisition(row.id!) as any
  detailMaterialMap.value = Object.fromEntries(
    (resp.materials || []).map((m: any) => [m.id, `${m.code} - ${m.name}`]))
  convertLines.value = (resp.items || []).map((item: any) => {
    const qty = Number(item.quantity || 0)
    const converted = Number(item.convertedQty || 0)
    const rest = qty - converted
    return {
      itemId: item.id, materialId: item.materialId, quantity: qty, convertedQty: converted,
      remaining: rest, convertQty: rest > 0 ? rest : 0
    }
  })
}

async function doConvert() {
  if (converting.value) return
  if (!convertSupplierId.value) {
    ElMessage.warning('请选择供应商')
    return
  }
  const items: ConvertLine[] = convertLines.value
    .filter(line => Number(line.convertQty) > 0)
    .map(line => ({ itemId: line.itemId, quantity: Number(line.convertQty) }))
  if (items.length === 0) {
    ElMessage.warning('请填写本次要转的数量')
    return
  }
  converting.value = true
  try {
    const order = await convertRequisition(convertTarget.value!.id!, convertSupplierId.value, items) as any
    const left = convertLines.value.some(line => Number(line.convertQty) < line.remaining)
    ElMessage.success(left
      ? `已生成采购订单 ${order.docNo}，未转数量仍留在请购单上`
      : `已生成采购订单 ${order.docNo}`)
    convertVisible.value = false
    await load(pageNum.value)
  } finally {
    converting.value = false
  }
}

/** 按物料默认供应商拆单转单：未维护默认供应商会被后端拒绝，这里只是提前把规则讲清楚 */
async function handleConvertAuto(row: PurchaseRequisition) {
  if (autoConvertingId.value) return
  try {
    await ElMessageBox.confirm(
      `按物料默认供应商为「${row.docNo}」生成采购订单？\n只转各行剩余未转数量；不同供应商会拆成多张单；有物料未维护默认供应商时会被拒绝。`,
      '按默认供应商转单', { type: 'warning' })
  } catch {
    return
  }
  autoConvertingId.value = row.id!
  try {
    const orders = await convertRequisitionAuto(row.id!) as unknown as any[]
    ElMessage.success(orders.length > 1
      ? `已生成 ${orders.length} 张采购订单：${orders.map(o => o.docNo).join('、')}`
      : `已生成采购订单 ${orders[0]?.docNo || ''}`)
    await load(pageNum.value)
  } finally {
    autoConvertingId.value = null
  }
}

/** 驳回要带意见：走审批链时后端强制必填，取消弹窗不发请求 */
const handleReject = (row: any) => runLocked('req-action:' + row.id, async () => {
  const r = await ElMessageBox.prompt('驳回原因（会记入单据审批记录，提交人可修改后重新提交）', '驳回采购申请', {
    inputType: 'textarea',
    inputPlaceholder: '如：数量与需求不符，重新确认',
    confirmButtonText: '确认驳回',
    cancelButtonText: '取消'
  }).catch(() => null) as any
  if (!r) return
  await rejectRequisition(row.id, (r.value || '').trim() || undefined)
  ElMessage.success('已驳回')
  await load(pageNum.value)
})

async function handleDeleteRaw(row: PurchaseRequisition) {
  await ElMessageBox.confirm(`确定删除请购单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteRequisition(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

function today() {
  return new Date().toISOString().slice(0, 10)
}

onMounted(async () => {
  await Promise.all([load(pageNum.value), loadOptions()])
  watchUrl(() => load(pageNum.value))
})

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}
</script>

<style scoped>
/* 无交期的单在 MRP 里只能按「随时可用」算在途，标黄提醒补齐 */
.no-due {
  color: var(--el-color-warning);
}

.doc-hint {
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
