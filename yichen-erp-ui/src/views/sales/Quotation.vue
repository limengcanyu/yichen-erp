<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.keyword"
        placeholder="搜索单据号..."
        clearable
        style="width: 200px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, key) in STATUS_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-checkbox v-model="filters.onlyOpen" style="margin-right: 12px" @change="load(1)">只看未结</el-checkbox>
      <el-checkbox v-model="filters.onlyExpired" style="margin-right: 12px" @change="load(1)">只看已过期</el-checkbox>
      <el-button @click="load(1)">搜索</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="hasPerm('sales:quotation:edit')" type="primary" @click="openCreate">
        新建报价单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单据号" min-width="150" />
      <el-table-column prop="quotationDate" label="报价日期" width="112" />
      <el-table-column label="有效期至" width="150">
        <template #default="{ row }">
          <template v-if="row.validUntil">
            <span :class="{ 'is-expired': row.expired }">{{ row.validUntil }}</span>
            <el-tag v-if="row.expired" type="danger" size="small" effect="plain" style="margin-left: 4px">
              过期{{ row.expiredDays }}天
            </el-tag>
          </template>
          <span v-else class="muted">长期有效</span>
        </template>
      </el-table-column>
      <el-table-column label="客户" min-width="140">
        <template #default="{ row }">{{ customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="总金额" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="104">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAGS[row.status] || 'info'">{{ STATUS_LABELS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="转成订单" width="150">
        <template #default="{ row }">
          <span v-if="row.convertedOrderNo">{{ row.convertedOrderNo }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="110" show-overflow-tooltip />
      <el-table-column label="操作" width="330" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:edit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:submit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="warning" :loading="isBusy('quo-action:' + row.id)" @click="doAction(submitQuotation, row, '已提交')"
          >提交</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:submit') && row.status === 'REJECTED'"
            link type="info" :loading="isBusy('quo-action:' + row.id)" @click="doAction(reopenQuotation, row, '已回退草稿')"
          >回草稿</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:audit') && row.status === 'SUBMITTED'"
            link type="success" :loading="isBusy('quo-action:' + row.id)" @click="doAction(approveQuotation, row, '已批准')"
          >批准</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('quo-action:' + row.id)" @click="handleReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:convert') && row.status === 'APPROVED'"
            link type="primary" :disabled="row.expired" :loading="isBusy('quo-convert:' + row.id)" @click="handleConvert(row)"
          >转订单</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:close') && canClose(row)"
            link type="info" :loading="isBusy('quo-action:' + row.id)" @click="doAction(closeQuotation, row, '已关闭')"
          >关闭</el-button>
          <el-button
            v-if="hasPerm('sales:quotation:delete') && row.status === 'DRAFT'"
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
    <el-dialog v-model="formVisible" width="1040px" top="6vh" :close-on-click-modal="false">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ form.id ? '编辑报价单' : '新建报价单' }}</span>
          <span v-if="form.docNo" class="no">{{ form.docNo }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">基本信息</div>
        <el-form :model="form" label-width="86px">
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="客户" required>
                <el-select v-model="form.customerId" placeholder="选择客户" filterable style="width: 100%">
                  <el-option v-for="c in customers" :key="c.id" :label="customerLabel(c)" :value="c.id!" />
                </el-select>
                <!-- M139：选中不可发货的客户先告知，别让用户填完整张报价单才撞 30009 / 30010 -->
                <div v-if="deliveryBlockWarning" class="admission-warn">{{ deliveryBlockWarning }}</div>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="报价日期" required>
                <el-date-picker v-model="form.quotationDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="有效期至">
                <el-date-picker v-model="form.validUntil" type="date" value-format="YYYY-MM-DD"
                                placeholder="留空 = 长期有效" clearable style="width: 100%" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="账期(天)">
                <el-input-number v-model="form.paymentDays" :min="0" :max="365" :precision="0" :controls="false"
                                 placeholder="留空用客户账期，0=现结" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <div class="hint" style="margin: -4px 0 4px 86px">
            有效期过后<b>不允许提交、不允许转单</b>；过期判定按日期动态比较，不需要手工关闭。
          </div>
        </el-form>
      </div>

      <!-- 信用提示（M47）：报价不占额度，这里只做「这个客户当前还剩多少」的提示，不拦保存 -->
      <div v-if="creditTip && creditTip.level !== 'NONE'" class="credit-bar" :class="'credit-bar--' + (creditTip.level || 'OK').toLowerCase()">
        <div class="credit-bar__head">
          <el-tag :type="creditTagType" size="small" effect="plain">{{ creditLabel }}</el-tag>
          <span class="credit-bar__nums">{{ creditText }}</span>
        </div>
        <div class="credit-bar__msg credit-bar__msg--soft">报价不占用信用额度，此条仅提示；转单生成订单后才会在提交时校验额度。</div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          报价明细 <span class="count">{{ form.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="form.items" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="192">
              <template #default="{ row }">
                <el-select v-model="row.materialId" placeholder="选择物料" filterable @change="onMaterialPicked(row)">
                  <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="数量" width="100">
              <template #default="{ row }">
                <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false"
                                 style="width: 100%" @change="onQuantityChanged(row)" />
              </template>
            </el-table-column>
            <el-table-column label="原价" width="120">
              <template #default="{ row }">
                <el-input-number v-model="row.price" :min="0" :precision="4" :controls="false"
                                 style="width: 100%" @change="markManual(row)" />
              </template>
            </el-table-column>
            <el-table-column label="折扣%" width="102">
              <template #default="{ row }">
                <el-input-number v-model="row.discountRate" :min="0" :max="100" :precision="2" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="折后单价" width="104" align="right">
              <template #default="{ row }">
                <span class="muted">{{ rowUnitPrice(row).toFixed(4) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="来源" width="86" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.priceSource === 'AGREEMENT'" size="small" type="success" effect="plain">协议价</el-tag>
                <el-tag v-else-if="row.priceSource === 'MATERIAL'" size="small" type="info" effect="plain">参考价</el-tag>
                <el-tag v-else-if="row.priceSource === 'MANUAL'" size="small" type="warning" effect="plain">手工</el-tag>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column label="交期" width="148">
              <template #default="{ row }">
                <el-date-picker v-model="row.deliveryDate" type="date" value-format="YYYY-MM-DD"
                                placeholder="默认报价日" :clearable="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="金额" width="112" align="right" class-name="amount">
              <template #default="{ row }">¥ {{ $money(rowAmount(row)) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="58" align="center">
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
        <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="报价条件、运输方式、付款方式等（选填）" />
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="780px">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">销售报价单</span>
          <span class="no">{{ detail?.quotation?.docNo }}</span>
          <el-tag :type="STATUS_TAGS[detail?.quotation?.status || ''] || 'info'" size="small">
            {{ STATUS_LABELS[detail?.quotation?.status || ''] || detail?.quotation?.status }}
          </el-tag>
          <el-tag v-if="detail?.quotation?.expired" type="danger" size="small" effect="plain">
            已过期 {{ detail?.quotation?.expiredDays }} 天
          </el-tag>
        </div>
      </template>

      <el-descriptions :column="2" border>
        <el-descriptions-item label="客户">{{ customerMap[detail?.quotation?.customerId!] || detail?.quotation?.customerId }}</el-descriptions-item>
        <el-descriptions-item label="报价日期">{{ detail?.quotation?.quotationDate }}</el-descriptions-item>
        <el-descriptions-item label="有效期至">{{ detail?.quotation?.validUntil || '长期有效' }}</el-descriptions-item>
        <el-descriptions-item label="账期">{{ detail?.quotation?.paymentDays ?? '客户账期' }} 天</el-descriptions-item>
        <el-descriptions-item label="总金额">¥ {{ $money(detail?.quotation?.totalAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="审核时间">{{ detail?.quotation?.auditTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="转成订单" :span="2">
          <span v-if="detail?.quotation?.convertedOrderNo">
            {{ detail?.quotation?.convertedOrderNo }}
            <span class="muted">（{{ detail?.quotation?.convertedTime }}）</span>
          </span>
          <span v-else class="muted">尚未转单</span>
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.quotation?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section" style="margin-top: 20px">
        <div class="doc-section__title">
          报价明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="detail?.items" border size="small">
            <el-table-column type="index" label="#" width="44" align="center" />
            <el-table-column label="物料" min-width="150" show-overflow-tooltip>
              <template #default="{ row }">{{ materialNameMap[row.materialId] || row.materialId }}</template>
            </el-table-column>
            <el-table-column label="数量" width="60" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column label="原价" width="88" align="right">
              <template #default="{ row }">{{ Number(row.price || 0).toFixed(4) }}</template>
            </el-table-column>
            <el-table-column label="折扣" width="76" align="right">
              <template #default="{ row }">{{ Number(row.discountRate || 0).toFixed(2) }}%</template>
            </el-table-column>
            <el-table-column label="折后价" width="96" align="right">
              <template #default="{ row }">{{ Number(row.unitPrice || 0).toFixed(4) }}</template>
            </el-table-column>
            <el-table-column label="交期" width="112" align="center">
              <template #default="{ row }">{{ row.deliveryDate || '—' }}</template>
            </el-table-column>
            <el-table-column label="金额" width="96" align="right" class-name="amount">
              <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
            </el-table-column>
          </el-table>
        </div>
        <div class="doc-total">
          <span class="doc-total__label">合计金额</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(detail?.quotation?.totalAmount || 0) }}</span>
        </div>
      </div>

      <div v-if="detail?.quotation?.status === 'APPROVED'" class="drawer-actions">
        <el-button
          v-if="hasPerm('sales:quotation:convert')"
          type="primary"
          :disabled="detail?.quotation?.expired"
          @click="handleConvert(detail!.quotation)"
        >转销售订单</el-button>
        <span v-if="detail?.quotation?.expired" class="hint">报价已过期，不能转单：请回到草稿改有效期或重新报价。</span>
      </div>

      <ApprovalTrace biz-type="SALES_QUOTATION" :biz-id="detail?.quotation?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { materialApi, customerApi, type BaseData } from '@/api/base'
import {
  listQuotations, getQuotation, createQuotation, updateQuotation, deleteQuotation,
  submitQuotation, approveQuotation, rejectQuotation, reopenQuotation, closeQuotation, convertQuotation,
  type SalesQuotation, type QuotationItem, type QuotationDetail
} from '@/api/quotation'
import { checkCredit, quotePrice, type CreditCheckResult, type PriceQuote } from '@/api/sales'
import { isBusy, runLocked, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { money } from '@/utils/format'
import { useListQuery } from '@/composables/useListQuery'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '已提交', APPROVED: '已批准', REJECTED: '已驳回',
  CONVERTED: '已转订单', CLOSED: '已关闭'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger',
  CONVERTED: 'primary', CLOSED: 'info'
}

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<SalesQuotation[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { keyword: 'string', status: 'string', onlyOpen: 'boolean', onlyExpired: 'boolean' }
})

const customers = ref<BaseData[]>([])

/** 客户下拉文案：停用 / 暂停发货都在选项上标出来（M139） */
function customerLabel(c: BaseData) {
  const mark = c.status !== 'ENABLED' ? '（已停用）' : (c.blocked ? '（已暂停发货）' : '')
  return `${c.code} - ${c.name}${mark}`
}

/** 选中不可发货的客户时提前告知：后端保存会拒（30009 停用 / 30010 暂停发货） */
const deliveryBlockWarning = computed(() => {
  const c = customers.value.find(x => x.id === form.value.customerId)
  if (!c) return ''
  if (c.status !== 'ENABLED') return `客户「${c.name}」已停用，保存会被拒绝：请先在客户档案启用。`
  if (c.blocked) return `客户「${c.name}」已暂停发货${c.blockReason ? `（原因：${c.blockReason}）` : ''}，保存会被拒绝：请先在该档案恢复发货。`
  return ''
})

const materials = ref<BaseData[]>([])
const customerMap = computed(() =>
  Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const materialNameMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<SalesQuotation & { items: QuotationItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<QuotationDetail | null>(null)

/**
 * 折后单价与金额在前端**只做展示**，口径必须与后端一致：
 * unitPrice = price × (100-折扣)/100（4 位），amount = unitPrice × 数量（4 位）。
 * 保存后一律以重新拉取的明细为准（前端不落库）。
 */
function rowUnitPrice(row: QuotationItem) {
  const price = Number(row.price || 0)
  const rate = Number(row.discountRate || 0)
  return Math.round(price * (100 - rate)) / 100
}
function rowAmount(row: QuotationItem) {
  return Math.round(rowUnitPrice(row) * Number(row.quantity || 0) * 10000) / 10000
}
const formTotal = computed(() =>
  (form.value.items || []).reduce((sum, it) => sum + rowAmount(it), 0))

// ---------------- 信用提示（M47，只提示不拦） ----------------
const creditTip = ref<CreditCheckResult | null>(null)
let creditSeq = 0
const CREDIT_LABELS: Record<string, string> = {
  NONE: '不控额度', OK: '额度充足', WARN: '已超额度', BLOCK: '额度不足', OVERDUE: '客户逾期'
}
const creditLabel = computed(() => CREDIT_LABELS[creditTip.value?.level || 'OK'] || '信用')
const creditTagType = computed(() => {
  const lv = creditTip.value?.level
  if (lv === 'WARN' || lv === 'BLOCK' || lv === 'OVERDUE') return 'warning'
  return 'success'
})
const creditText = computed(() => {
  const t = creditTip.value
  if (!t) return ''
  const parts = [`额度 ¥${money(t.limitAmount)}`, `已占 ¥${money(t.exposure)}`, `可用 ¥${money(t.available)}`]
  if (t.overdueDays && t.overdueDays > 0) parts.push(`最长逾期 ${t.overdueDays} 天`)
  return parts.join(' · ')
})

async function refreshCredit() {
  const customerId = form.value.customerId
  if (!formVisible.value || !customerId) {
    creditTip.value = null
    return
  }
  const seq = ++creditSeq
  try {
    const r = await checkCredit({ customerId, amount: formTotal.value })
    if (seq === creditSeq) creditTip.value = r
  } catch {
    if (seq === creditSeq) creditTip.value = null
  }
}

watch([() => form.value.customerId, formTotal, formVisible], refreshCredit)

/**
 * 取价（M135）：一律走后端 quotePrice；报价单取到的是**折扣前基价**，折扣仍由销售单独录入。
 * <p>已手工改过价的行不再回填（商务决定不能被数量变动抹掉）。</p>
 */
async function refillPrice(row: QuotationItem) {
  if (!row.materialId || (row as any).priceTouched) return
  // 竞态按行维护：多行同时取价时，全局计数会让先发的响应被判过期
  const seq = ((row as any).__priceSeq = ((row as any).__priceSeq || 0) + 1)
  try {
    const q = (await quotePrice({
      customerId: form.value.customerId ? String(form.value.customerId) : undefined,
      materialId: String(row.materialId),
      quantity: row.quantity,
      date: form.value.quotationDate
    })) as unknown as PriceQuote
    if (seq !== (row as any).__priceSeq) return
    row.price = Number(q.price || 0)
    ;(row as any).priceSource = q.source
    ;(row as any).agreementPrice = q.agreementPrice
  } catch {
    /* 请求拦截器已统一提示；取不到价时保留原价 */
  }
}

function onMaterialPicked(row: QuotationItem) {
  ;(row as any).priceTouched = false
  refillPrice(row)
}

function onQuantityChanged(row: QuotationItem) {
  refillPrice(row)
}

function markManual(row: QuotationItem) {
  ;(row as any).priceTouched = true
  ;(row as any).priceSource = 'MANUAL'
}

/** 已转单/已关闭是终态：不显示关闭按钮（否则点了必然被后端拒一次） */
function canClose(row: SalesQuotation) {
  return row.status !== 'CONVERTED' && row.status !== 'CLOSED'
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listQuotations({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: filters.keyword ? String(filters.keyword) : undefined,
      status: filters.status ? String(filters.status) : undefined,
      onlyOpen: filters.onlyOpen === true ? true : undefined,
      onlyExpired: filters.onlyExpired === true ? true : undefined
    }) as any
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
    const { rows, truncated } = await collectAll<SalesQuotation>((pageNum, pageSize) =>
      listQuotations({
        pageNum, pageSize,
        keyword: filters.keyword ? String(filters.keyword) : undefined,
        status: filters.status ? String(filters.status) : undefined,
        onlyOpen: filters.onlyOpen === true ? true : undefined,
        onlyExpired: filters.onlyExpired === true ? true : undefined
      }) as any
    )
    const columns: CsvColumn<SalesQuotation>[] = [
      { title: '单据号', value: row => row.docNo },
      { title: '报价日期', value: row => row.quotationDate },
      { title: '有效期至', value: row => row.validUntil || '长期有效' },
      { title: '已过期', value: row => (row.expired ? '是' : '否') },
      { title: '客户', value: row => customerMap.value[row.customerId!] || row.customerId },
      { title: '总金额', value: row => row.totalAmount ?? 0, digits: 2 },
      { title: '状态', value: row => STATUS_LABELS[row.status as string] || row.status },
      { title: '转成订单', value: row => row.convertedOrderNo || '' },
      { title: '审核时间', value: row => row.auditTime },
      { title: '备注', value: row => row.remark }
    ]
    downloadCsv(stampedName('销售报价单'), toCsv(columns, rows))
    ElMessage.success(truncated ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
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
  form.value.items.push({ materialId: undefined, quantity: 1, price: 0, discountRate: 0, deliveryDate: form.value.quotationDate })
}

function openCreate() {
  form.value = {
    customerId: undefined, quotationDate: today(), validUntil: undefined, paymentDays: undefined, remark: '',
    items: [{ materialId: undefined, quantity: 1, price: 0, discountRate: 0, deliveryDate: today(),
      priceTouched: false, priceSource: undefined } as any]
  }
  formVisible.value = true
}

async function openEdit(row: SalesQuotation) {
  const resp = await getQuotation(row.id!) as any
  form.value = {
    ...resp.quotation,
    items: (resp.items || []).map((it: any) => ({
      materialId: it.materialId, quantity: Number(it.quantity), price: Number(it.price),
      discountRate: Number(it.discountRate || 0),
      deliveryDate: it.deliveryDate || resp.quotation.quotationDate, remark: it.remark,
      // 已有行的基价是商务事实：按手工价处理，改数量时不被自动覆盖
      priceTouched: true, priceSource: it.priceSource, agreementPrice: it.agreementPrice
    }))
  }
  formVisible.value = true
}

/** 提交载荷：自动取价的行不带 price（后端取价并记来源），手工改过的带实际基价 */
function toPayloadItem(it: any) {
  return {
    ...it,
    price: it.priceTouched ? Number(it.price) : undefined
  }
}

async function save() {
  if (saving.value) return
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
    const payloadItems = items.map(toPayloadItem)
    if (form.value.id) {
      await updateQuotation(form.value.id, { ...form.value, items: payloadItems })
    } else {
      await createQuotation({ ...form.value, items: payloadItems })
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function openDetail(row: SalesQuotation) {
  const resp = await getQuotation(row.id!) as any
  detail.value = { quotation: resp.quotation, items: resp.items }
  detailVisible.value = true
}

async function doActionRaw(fn: (id: string | number) => Promise<any>, row: SalesQuotation, successMsg: string) {
  await fn(row.id!)
  ElMessage.success(successMsg)
  await load(pageNum.value)
}

const doAction = (fn: (id: string | number) => Promise<any>, row: any, successMsg: string) =>
  runLocked('quo-action:' + row.id, () => doActionRaw(fn, row, successMsg))

const handleReject = (row: any) => runLocked('quo-action:' + row.id, async () => {
  const r = await ElMessageBox.prompt('驳回原因（会记入单据审批记录，提交人可修改后重新提交）', '驳回销售报价单', {
    inputType: 'textarea',
    inputPlaceholder: '如：折扣超出授权，请走特价审批',
    confirmButtonText: '确认驳回',
    cancelButtonText: '取消'
  }).catch(() => null) as any
  if (!r) return
  await rejectQuotation(row.id, (r.value || '').trim() || undefined)
  ElMessage.success('已驳回')
  await load(pageNum.value)
})

/** 转单：生成草稿订单，任何调整都在订单草稿上做（报价单是快照） */
const handleConvert = (row: any) => runLocked('quo-convert:' + row.id, async () => {
  const ok = await ElMessageBox.confirm(
    `确定把报价「${row.docNo}」转成销售订单吗？\n将生成一张**草稿**订单（明细与账期全继承），还需在订单页提交并经审批才成立合同。`,
    '转销售订单',
    { confirmButtonText: '确认转单', cancelButtonText: '取消', type: 'info' }
  ).catch(() => null)
  if (ok === null) return
  const resp = await convertQuotation(row.id) as any
  ElMessage.success(`已生成销售订单 ${resp.orderNo}（草稿）`)
  detailVisible.value = false
  await load(pageNum.value)
})

async function handleDeleteRaw(row: SalesQuotation) {
  await ElMessageBox.confirm(`确定删除报价「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteQuotation(row.id!)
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
/* 选中不可发货客户时的一行提示（M139）：行内小字，不把表单项撑高 */
.admission-warn {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.3;
  color: var(--el-color-danger);
}

/* 过期日期用警示色，色值取主题令牌，换肤时自动跟随 */
.is-expired {
  color: var(--el-color-danger);
  font-weight: 600;
}
.muted {
  color: var(--el-text-color-secondary);
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
/* 信用提示条：与订单页同款，但这里的语义是「提示」不是「拦截」，所以文案用软色 */
.credit-bar {
  margin: 0 0 4px;
  padding: 8px 12px;
  border-radius: var(--el-border-radius-base);
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-light);
  font-size: 12px;
  line-height: 1.7;
}
.credit-bar__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.credit-bar__nums {
  color: var(--el-text-color-regular);
}
.credit-bar__msg {
  margin-top: 2px;
  color: var(--el-color-danger);
  font-weight: 600;
}
.credit-bar__msg--soft {
  color: var(--el-text-color-secondary);
  font-weight: 400;
}
.credit-bar--warn,
.credit-bar--block,
.credit-bar--overdue {
  border-color: var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
}
.drawer-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 16px 0 0;
}
</style>
