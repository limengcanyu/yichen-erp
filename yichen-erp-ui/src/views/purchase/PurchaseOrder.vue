<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.keyword"
        placeholder="搜索单据号..."
        clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, key) in STATUS_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-select v-model="filters.deliveryStatus" placeholder="全部到货状态" clearable style="width: 150px; margin-right: 12px" @change="load(1)">
        <el-option label="逾期未到" value="OVERDUE" />
        <el-option label="7 日内到期" value="DUE_SOON" />
      </el-select>
      <el-select v-model="filters.invoiceStatus" placeholder="全部开票状态" clearable style="width: 150px; margin-right: 12px" @change="load(1)">
        <el-option label="未开票" value="NOT_INVOICED" />
        <el-option label="部分开票" value="PARTIAL" />
        <el-option label="已开票" value="INVOICED" />
      </el-select>
      <el-input
        v-model="filters.sourcePrNo"
        placeholder="来源请购单..."
        clearable
        style="width: 180px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-button @click="load(1)">搜索</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="hasPerm('purchase:order:edit')" type="primary" @click="openCreate">
        新建采购订单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单据号" min-width="150" />
      <el-table-column prop="orderDate" label="订单日期" width="112" />
      <el-table-column label="供应商" min-width="120">
        <template #default="{ row }">{{ supplierNameMap[row.supplierId] || row.supplierId }}</template>
      </el-table-column>
      <!-- 来源合并一列：一张订单只有一个来源（手工 / 请购转单 / 报价转单），两列并存只会挤掉后面的列 -->
      <el-table-column label="来源单号" width="150">
        <template #default="{ row }">
          <el-button v-if="row.sourcePrNo" link type="primary" @click="gotoSourcePr(row)">{{ row.sourcePrNo }}</el-button>
          <span v-else-if="row.sourceQuotationNo" class="muted">{{ row.sourceQuotationNo }}</span>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="总金额" width="124" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="已开票" width="136" align="right">
        <template #default="{ row }">
          <template v-if="row.invoiceStatus && row.invoiceStatus !== 'NOT_INVOICED'">
            <el-tag :type="row.invoiceStatus === 'INVOICED' ? 'success' : 'warning'" size="small" effect="light">
              {{ row.invoiceStatus === 'INVOICED' ? '已开票' : '部分开票' }}
            </el-tag>
            <span class="muted" style="margin-left: 6px">¥ {{ $money(row.invoicedAmount || 0) }}</span>
          </template>
          <span v-else class="muted">未开票</span>
        </template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="92">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAGS[row.status] || 'info'">{{ STATUS_LABELS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="交期" width="112">
        <template #default="{ row }">
          <template v-if="row.deliveryDate">
            <el-tag v-if="row.overdueDays > 0" type="danger" size="small" effect="light">逾期 {{ row.overdueDays }} 天</el-tag>
            <span v-else>{{ row.deliveryDate }}</span>
          </template>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="96" show-overflow-tooltip />
      <el-table-column label="操作" width="300" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('purchase:order:edit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('purchase:order:submit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="warning" :loading="isBusy('order-action:' + row.id)" @click="doAction(submitOrder, row, '已提交')"
          >提交</el-button>
          <el-button
            v-if="hasPerm('purchase:order:submit') && row.status === 'REJECTED'"
            link type="info" :loading="isBusy('order-action:' + row.id)" @click="doAction(reopenOrder, row, '已回退草稿')"
          >回草稿</el-button>
          <el-button
            v-if="hasPerm('purchase:order:audit') && row.status === 'SUBMITTED'"
            link type="success" :loading="isBusy('order-action:' + row.id)" @click="doAction(approveOrder, row, '已审核')"
          >审核</el-button>
          <el-button
            v-if="hasPerm('purchase:order:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('order-action:' + row.id)" @click="handleReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('purchase:order:close') && row.status === 'APPROVED'"
            link type="info" :loading="isBusy('order-action:' + row.id)" @click="doAction(closeOrder, row, '已关闭')"
          >关闭</el-button>
          <el-button
            v-if="hasPerm('purchase:order:delete') && row.status === 'DRAFT'"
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
    <el-dialog
      v-model="formVisible"
      width="1020px"
      top="6vh"
      :close-on-click-modal="false"
      :show-close="true"
    >
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ form.id ? '编辑采购订单' : '新建采购订单' }}</span>
          <span v-if="form.docNo" class="no">{{ form.docNo }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">基本信息</div>
        <el-form :model="form" label-width="82px">
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="供应商" required>
                <el-select v-model="form.supplierId" placeholder="选择供应商" filterable style="width: 100%"
                           @change="onSupplierChanged">
                  <!-- M138：停用/暂停采购的供应商仍可被选中（历史单据要能编辑），但要当场提示 -->
                  <el-option v-for="s in suppliers" :key="s.id" :label="supplierLabel(s)" :value="s.id!" />
                </el-select>
                <div v-if="admissionWarning" class="admission-warn">{{ admissionWarning }}</div>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="订单日期" required>
                <el-date-picker v-model="form.orderDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="账期(天)">
                <el-input-number v-model="form.paymentDays" :min="0" :max="365" :precision="0" :controls="false"
                                 placeholder="留空用供应商账期，0=现结" style="width: 100%" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="到期日">
                <span class="hint">入库日 + {{ form.paymentDays ?? '供应商账期' }} 天，入库审核时写入应付</span>
              </el-form-item>
            </el-col>
          </el-row>
        </el-form>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          采购明细 <span class="count">{{ form.items?.length || 0 }} 条</span>
          <!-- M146 录入口径（D9）：切只换算单价，金额恒定；默认含税 -->
          <el-radio-group v-model="form.taxMode" size="small" class="mode-switch" @change="onModeChange">
            <el-radio-button value="INCLUSIVE">含税</el-radio-button>
            <el-radio-button value="EXCLUSIVE">不含税</el-radio-button>
          </el-radio-group>
          <span class="mode-hint">{{ isExclusive ? '单价为不含税价，金额 = 单价×数量 + 税额' : '单价为含税价' }}</span>
        </div>
        <div class="doc-items">
          <el-table :data="form.items" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="160">
              <template #default="{ row }">
                <el-select v-model="row.materialId" placeholder="选择物料" filterable @change="refillPrice(row)">
                  <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="数量" width="118">
              <template #default="{ row }">
                <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column :label="isExclusive ? '单价(不含税)' : '单价(含税)'" width="132">
              <template #default="{ row }">
                <el-input-number v-model="row.price" :min="0" :precision="4" :controls="false" style="width: 100%"
                                 placeholder="留空自动取价" @change="markManual(row)" />
                <el-tooltip v-if="row.priceSource" :content="row.priceHint || '手工录入'" placement="top">
                  <div class="src-tag">{{ sourceText(row.priceSource) }}</div>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="交期" width="128">
              <template #default="{ row }">
                <el-date-picker v-model="row.deliveryDate" type="date" value-format="YYYY-MM-DD"
                  placeholder="留空按提前期" size="small" style="width: 100%" />
              </template>
            </el-table-column>
            <!-- M144 税率：留空 = 下单时取物料默认税率再快照；填了就以填的为准（价内税） -->
            <el-table-column label="税率" width="112">
              <template #default="{ row }">
                <el-input-number v-model="row.taxRate" :min="0" :max="1" :precision="4" :controls="false"
                                 style="width: 100%" placeholder="按物料" />
                <div class="cell-sub">{{ rateText(row.taxRate) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="金额" width="104" align="right" class-name="amount">
              <template #default="{ row }">
                ¥ {{ $money(rowAmount(row)) }}
                <div v-if="taxOf(row)" class="cell-sub">税 {{ $money(taxOf(row)) }}</div>
              </template>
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
          <span class="doc-total__sub">{{ totalHint }}</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(formTotal) }}</span>
        </div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">备注</div>
        <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="交货要求、付款条件、验收标准等（选填）" />
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="820px">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">采购订单</span>
          <span class="no">{{ detail?.docNo }}</span>
          <el-tag :type="STATUS_TAGS[detail?.status || ''] || 'info'" size="small">
            {{ STATUS_LABELS[detail?.status || ''] || detail?.status }}
          </el-tag>
        </div>
      </template>

      <el-descriptions :column="2" border>
        <el-descriptions-item label="供应商">{{ supplierNameMap[detail?.supplierId!] || detail?.supplierId }}</el-descriptions-item>
        <el-descriptions-item label="订单日期">{{ detail?.orderDate }}</el-descriptions-item>
        <el-descriptions-item label="审核时间">{{ detail?.auditTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="总金额">¥ {{ $money(detail?.totalAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="开票进度">
          <template v-if="detail?.receivedAmount">
            已入库 ¥ {{ $money(detail.receivedAmount) }} / 已开票 ¥ {{ $money(detail.invoicedAmount || 0) }}
            <el-tag :type="detail.invoiceStatus === 'INVOICED' ? 'success' : 'warning'" size="small" effect="light" style="margin-left: 6px">
              {{ INVOICE_LABELS[detail.invoiceStatus || 'NOT_INVOICED'] }}
            </el-tag>
          </template>
          <span v-else class="muted">尚未入库</span>
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section" style="margin-top: 20px">
        <div class="doc-section__title">
          采购明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="detail?.items" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="120">
              <template #default="{ row }">{{ materialNameMap[row.materialId] || row.materialId }}</template>
            </el-table-column>
            <el-table-column prop="quantity" label="数量" width="86" align="right" />
            <el-table-column label="已收" width="76" align="right">
              <template #default="{ row }">{{ row.receivedQty ?? 0 }}</template>
            </el-table-column>
            <el-table-column label="已开票" width="84" align="right">
              <template #default="{ row }">
                <span :class="{ muted: !row.invoicedQty }">{{ row.invoicedQty ? $qty(row.invoicedQty) : '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="交期" width="96">
              <template #default="{ row }">{{ row.deliveryDate || '-' }}</template>
            </el-table-column>
            <!-- M144：单价下方给税率，金额下方给不含税——两列装四个数，不额外占宽（坑 59） -->
            <el-table-column :label="detailIsExclusive ? '单价(不含税)' : '单价(含税)'" width="88" align="right">
              <template #default="{ row }">
                {{ $money(row.price) }}
                <div class="cell-sub">{{ row.taxRate ? (Number(row.taxRate) * 100).toFixed(0) + '%' : '不征税' }}</div>
              </template>
            </el-table-column>
            <el-table-column label="金额" width="92" align="right" class-name="amount">
              <template #default="{ row }">
                ¥ {{ $money(row.amount) }}
                <div v-if="row.netAmount != null" class="cell-sub">净 {{ $money(row.netAmount) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="税额" width="92" align="right">
              <template #default="{ row }">
                <span v-if="row.taxAmount != null">{{ $money(row.taxAmount) }}</span>
                <!-- 历史行（V108 之前下单未拆分）没有税额，不显示 0 以免被当成免税 -->
                <span v-else class="muted">-</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
        <div class="doc-total">
          <span class="doc-total__label">合计金额</span>
          <span class="doc-total__sub">{{ detailTotalHint }}</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(detail?.totalAmount || 0) }}</span>
        </div>
      </div>

      <ApprovalTrace biz-type="PURCHASE_ORDER" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { materialApi, supplierApi, type BaseData } from '@/api/base'
import {
  listOrders, getOrder, createOrder, updateOrder, deleteOrder,
  submitOrder, approveOrder, rejectOrder, closeOrder, reopenOrder,
  type PurchaseOrder, type OrderItem, quotePurchasePrice
} from '@/api/purchase'
import { money } from '@/utils/format'
import { isBusy, runLocked, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '已提交', APPROVED: '已审核', REJECTED: '已驳回', CLOSED: '已关闭'
}
/** 开票状态（分母是已入库金额） */
const INVOICE_LABELS: Record<string, string> = {
  NOT_INVOICED: '未开票', PARTIAL: '部分开票', INVOICED: '已开票'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger', CLOSED: 'info'
}

const router = useRouter()
const userStore = useUserStore()

/** 来源列点击：跳请购单列表并带上关键字（请购单页用 keyword 筛选单据号） */
function gotoSourcePr(row: PurchaseOrder) {
  if (!row.sourcePrNo) return
  router.push({ path: '/purchase/requisitions', query: { keyword: row.sourcePrNo } })
}
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<PurchaseOrder[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { keyword: 'string', status: 'string', deliveryStatus: 'string', sourcePrNo: 'string', invoiceStatus: 'string' }
})

const suppliers = ref<BaseData[]>([])

/** 供应商下拉文案：停用 / 暂停采购都在选项上标出来（M138） */
function supplierLabel(s: BaseData) {
  const mark = s.status !== 'ENABLED' ? '（已停用）' : (s.blocked ? '（已暂停采购）' : '')
  return `${s.code} - ${s.name}${mark}`
}

/** 选中不可采购的供应商时提前告知：后端保存会拒（30007 / 30008），别让用户填完整张单才撞 */
const admissionWarning = computed(() => {
  const s = suppliers.value.find(x => x.id === form.value.supplierId)
  if (!s) return ''
  if (s.status !== 'ENABLED') return `供应商「${s.name}」已停用，保存会被拒绝：请先在供应商档案启用。`
  if (s.blocked) return `供应商「${s.name}」已暂停采购${s.blockReason ? `（原因：${s.blockReason}）` : ''}，保存会被拒绝：请先在该档案恢复采购。`
  return ''
})
const materials = ref<BaseData[]>([])
const supplierNameMap = computed(() =>
  Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))
const materialNameMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<PurchaseOrder & { items: OrderItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<PurchaseOrder | null>(null)

/** M146 金额口径：INCLUSIVE = 单价含税（价内拆），EXCLUSIVE = 单价不含税（价外加税） */
const isExclusive = computed(() => form.value.taxMode === 'EXCLUSIVE')
const detailIsExclusive = computed(() => (detail.value as any)?.taxMode === 'EXCLUSIVE')

/** 与后端 DECIMAL(18,4) 同精度，避免界面与落库差一分（坑 42） */
const round4 = (v: number) => Math.round(v * 10000) / 10000

/** 行金额恒为价税合计（D1）：价内 = 数量×单价；价外 = 数量×单价 + 税额 */
function rowAmount(row: OrderItem) {
  const entry = round4((Number(row.quantity) || 0) * (Number(row.price) || 0))
  if (!isExclusive.value) return entry
  return round4(entry + round4(entry * (Number(row.taxRate) || 0)))
}

/** 税额（与后端 TaxSplit 同口径）：价内 = 金额 − 金额/(1+税率)；价外 = 净额 × 税率 */
function taxOf(row: OrderItem) {
  const rate = Number(row.taxRate) || 0
  const entry = round4((Number(row.quantity) || 0) * (Number(row.price) || 0))
  if (!rate || !entry) return 0
  if (isExclusive.value) return round4(entry * rate)
  const net = round4(entry / (1 + rate))
  return round4(entry - net)
}

const formTotal = computed(() =>
  (form.value.items || []).reduce((sum, it) => sum + rowAmount(it), 0))

const formTax = computed(() =>
  (form.value.items || []).reduce((sum, it) => sum + taxOf(it), 0))

const formNet = computed(() => round4(formTotal.value - formTax.value))

const totalHint = computed(() => isExclusive.value
  ? `单价不含税 · 不含税 ¥ ${money(formNet.value)} + 税额 ¥ ${money(formTax.value)}`
  : `含税 · 其中税额 ¥ ${money(formTax.value)}`)

/** 详情抽屉从 detailTax 起算净额：历史行没有 net_amount 时也不会出现负数 */
const detailTotalHint = computed(() => detailIsExclusive.value
  ? `单价不含税 · 不含税 ¥ ${money(round4(Number((detail.value as any)?.totalAmount || 0) - detailTax.value))}`
      + ` + 税额 ¥ ${money(detailTax.value)}`
  : `含税 · 其中税额 ¥ ${money(detailTax.value)}`)

/**
 * 切口径（D9）：逐行换算单价，金额不变——含税 11.30 ↔ 不含税 10.00，都是 1130.00。
 * 税率空/0 的行不换算；「留空自动取价」的行仍留空，由后端按新口径折算（D8）。
 */
function onModeChange(next: any) {
  const exclusive = next === 'EXCLUSIVE'
  ;(form.value.items || []).forEach((row: any) => {
    const rate = Number(row.taxRate) || 0
    if (!rate || row.price == null) return
    row.price = exclusive ? round4(Number(row.price) / (1 + rate)) : round4(Number(row.price) * (1 + rate))
  })
}

/** 详情抽屉的税额合计：只累加有 tax_amount 的行，历史行（未拆分）不计入 */
const detailTax = computed(() =>
  ((detail.value as any)?.items || []).reduce((sum: number, it: any) => sum + (Number(it.taxAmount) || 0), 0))

/** 税率展示：空 = 下单时按物料默认；0 = 明确不征税 */
function rateText(rate?: number | null) {
  if (rate === undefined || rate === null) return '按物料'
  return Number(rate) ? `${(Number(rate) * 100).toFixed(0)}%` : '不征税'
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listOrders({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: filters.keyword ? String(filters.keyword) : undefined,
      status: filters.status ? String(filters.status) : undefined,
      deliveryStatus: filters.deliveryStatus ? String(filters.deliveryStatus) : undefined,
      sourcePrNo: filters.sourcePrNo ? String(filters.sourcePrNo) : undefined,
      invoiceStatus: filters.invoiceStatus ? String(filters.invoiceStatus) : undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

/** 导出当前筛选条件下的全量采购订单（状态转中文，金额两位小数） */
async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated } = await collectAll<PurchaseOrder>((pageNum, pageSize) =>
      listOrders({
        pageNum, pageSize,
        keyword: filters.keyword ? String(filters.keyword) : undefined,
        status: filters.status ? String(filters.status) : undefined,
        sourcePrNo: filters.sourcePrNo ? String(filters.sourcePrNo) : undefined,
        invoiceStatus: filters.invoiceStatus ? String(filters.invoiceStatus) : undefined
      }) as any
    )
    const columns: CsvColumn<PurchaseOrder>[] = [
      { title: '单据号', value: row => row.docNo },
      { title: '订单日期', value: row => row.orderDate },
      { title: '供应商', value: row => supplierNameMap.value[row.supplierId!] || row.supplierId },
      { title: '来源请购单', value: row => row.sourcePrNo },
      { title: '总金额', value: row => row.totalAmount ?? 0, digits: 2 },
      { title: '已入库金额', value: row => row.receivedAmount ?? 0, digits: 2 },
      { title: '已开票金额', value: row => row.invoicedAmount ?? 0, digits: 2 },
      { title: '开票状态', value: row => INVOICE_LABELS[row.invoiceStatus || 'NOT_INVOICED'] || row.invoiceStatus },
      { title: '状态', value: row => STATUS_LABELS[row.status as string] || row.status },
      { title: '审核时间', value: row => row.auditTime },
      { title: '备注', value: row => row.remark }
    ]
    downloadCsv(stampedName('采购订单'), toCsv(columns, rows))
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

const SOURCE_LABELS: Record<string, string> = {
  AGREEMENT: '协议价', MATERIAL: '参考进价', MANUAL: '手工', NONE: '无价'
}

function sourceText(source?: string) {
  return source ? SOURCE_LABELS[source] || source : ''
}

/**
 * 取价（M136）：与后端 saveItems 同一套口径，前端只负责「填进输入框」。
 * 基准日取订单日期，不取今天——补录上月单不该取到本月价。
 */
async function refillPrice(row: OrderItem) {
  row.priceSource = undefined
  row.priceHint = undefined
  if (!row.materialId) return
  // 换物料时把物料默认税率带过来做预览；提交时后端仍以请求值为准（请求空才回落物料，D2）
  const picked = materials.value.find(m => m.id === row.materialId)
  row.taxRate = picked?.taxRate == null ? undefined : Number(picked.taxRate)
  try {
    const q: any = await quotePurchasePrice({
      supplierId: form.value.supplierId || undefined,
      materialId: row.materialId,
      date: form.value.orderDate || undefined
    })
    row.price = q.price == null ? undefined : Number(q.price)
    row.priceSource = q.source
    row.agreementPrice = q.agreementPrice == null ? undefined : Number(q.agreementPrice)
    if (q.source === 'AGREEMENT') {
      row.priceHint = `协议价 ${q.agreementPrice}（${q.validFrom || '不限'} ~ ${q.validTo || '不限'}）`
    } else if (q.source === 'MATERIAL') {
      row.priceHint = `无协议，落物料参考进价 ${q.materialPrice}`
    } else {
      row.priceHint = '既无协议也无参考进价，请手工填价'
    }
    const deals = q.lastDeals || []
    if (deals.length) {
      const txt = deals.map((d: any) => `${d.date} ${d.price}`).join(' / ')
      row.priceHint += `；最近成交：${txt}`
    }
  } catch { /* 取价失败不阻断开单，提示由 request 拦截器给出 */ }
}

/** 手改价：标 MANUAL，但不重取——用户就是要覆盖 */
function markManual(row: OrderItem) {
  if (row.price == null) {
    row.priceSource = undefined
    return
  }
  row.priceSource = 'MANUAL'
  row.priceHint = row.agreementPrice != null ? `手工议价，协议价本应为 ${row.agreementPrice}` : '手工录入'
}

/** 换供应商：只有「还没被手工改过」的行重取价，手工价保留 */
async function onSupplierChanged() {
  const rows = (form.value.items || []).filter(it => it.materialId && it.priceSource !== 'MANUAL')
  for (const row of rows) {
    await refillPrice(row)
  }
}

function addItem() {
  // price 留空（M136）：空 = 后端按「协议 > 物料参考进价」取价；填 0 会被当成手工议价 0 元
  form.value.items.push({ materialId: undefined, quantity: 1 })
}

function openCreate() {
  // M146：默认含税（与 V110 迁移默认值一致）
  form.value = { supplierId: undefined, orderDate: today(), paymentDays: undefined, remark: '',
    taxMode: 'INCLUSIVE', items: [{ materialId: undefined, quantity: 1 }] }
  formVisible.value = true
}

async function openEdit(row: PurchaseOrder) {
  const resp = await getOrder(row.id!) as any
  form.value = {
    ...resp.order,
    items: (resp.items || []).map((it: any) => ({
      materialId: it.materialId, quantity: Number(it.quantity),
      // 编辑不改价：历史行的价是当时物化的，重取价等于偷改已审核单据
      price: it.price == null ? undefined : Number(it.price),
      priceSource: it.priceSource, agreementPrice: it.agreementPrice, remark: it.remark
    }))
  }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.supplierId) {
    ElMessage.warning('请选择供应商')
    return
  }
  // price 为空 → 交 null，由后端取价（M136 D3）；不能交 0，0 会被当手工议价
  const items = (form.value.items || []).filter(it => it.materialId)
    .map(it => ({ ...it, price: it.price == null || (it.price as any) === '' ? null : Number(it.price) }))
  if (items.length === 0) {
    ElMessage.warning('请至少添加一条明细并选择物料')
    return
  }
  saving.value = true
  try {
    if (form.value.id) {
      await updateOrder(form.value.id, { ...form.value, items })
    } else {
      await createOrder({ ...form.value, items })
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function openDetail(row: PurchaseOrder) {
  const resp = await getOrder(row.id!) as any
  detail.value = { ...resp.order, items: resp.items }
  detailVisible.value = true
}

async function doActionRaw(fn: (id: string | number) => Promise<any>, row: PurchaseOrder, successMsg: string) {
  await fn(row.id!)
  ElMessage.success(successMsg)
  await load(pageNum.value)
}

const doAction = (fn: (id: string | number) => Promise<any>, row: any, successMsg: string) =>
  runLocked('order-action:' + row.id, () => doActionRaw(fn, row, successMsg))

/** 驳回要带意见：走审批链时后端强制必填，取消弹窗不发请求 */
const handleReject = (row: PurchaseOrder) => runLocked('order-action:' + row.id, async () => {
  const r = await ElMessageBox.prompt('驳回原因（会记入单据审批记录，提交人可修改后重新提交）', '驳回采购订单', {
    inputType: 'textarea',
    inputPlaceholder: '如：单价偏高，重新谈',
    confirmButtonText: '确认驳回',
    cancelButtonText: '取消'
  }).catch(() => null) as any
  if (!r) return
  await rejectOrder(row.id!, (r.value || '').trim() || undefined)
  ElMessage.success('已驳回')
  await load(pageNum.value)
})

async function handleDeleteRaw(row: PurchaseOrder) {
  await ElMessageBox.confirm(`确定删除订单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteOrder(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

function today() {
  return new Date().toISOString().slice(0, 10)
}

onMounted(async () => {
  await Promise.all([load(pageNum.value), loadOptions()])
  // 浏览器前进/后退时按 URL 还原
  watchUrl(() => load(pageNum.value))
})

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}
</script>

<style scoped>
/* M146 口径切换：贴标题右，不占明细区宽度 */
.mode-switch { margin-left: auto; }
.mode-hint { font-weight: 400; font-size: 11.5px; color: var(--text-placeholder); }

/* 选中不可采购供应商时的一行提示（M138）：用行内小字而不是 alert，避免把表单项撑高 */
.admission-warn {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.3;
  color: var(--el-color-danger);
}
/* 单价下方的价源小字（M136）：证明这个价是「取来的」还是「人填的」，比单独一列更省宽度 */
.src-tag {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.2;
  color: var(--el-text-color-secondary);
  cursor: help;
}
/* 账期说明的辅助文字：弱化但可读，色值取主题令牌以免换肤后失配 */
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
</style>
