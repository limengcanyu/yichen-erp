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
      <el-select v-model="filters.promiseStatus" placeholder="承诺状态" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option label="承诺逾期" value="OVERDUE" />
        <el-option label="承诺临期" value="DUE_SOON" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="hasPerm('sales:order:edit')" type="primary" @click="openCreate">
        新建销售订单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单据号" min-width="150" />
      <el-table-column prop="orderDate" label="订单日期" width="120" />
      <el-table-column prop="deliveryDate" label="交期" width="120">
        <template #default="{ row }">
          <span :class="{ 'date-fallback': !row.deliveryDate }">{{ row.deliveryDate || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="承诺日" width="185">
        <template #default="{ row }">
          <template v-if="row.latestPromiseDate">
            <span :class="{ 'promise-late': row.promiseLateCount > 0 }">{{ row.latestPromiseDate }}</span>
            <el-tooltip v-if="row.promiseLateCount > 0" :content="`有 ${row.promiseLateCount} 行承诺晚于客户要求交期`">
              <el-tag type="danger" size="small" effect="plain" style="margin-left: 4px">晚{{ row.promiseLateCount }}</el-tag>
            </el-tooltip>
            <el-tooltip v-if="row.promiseOverdueCount > 0" :content="`有 ${row.promiseOverdueCount} 行已过承诺日仍未交完`">
              <el-tag type="danger" size="small" style="margin-left: 4px">逾期{{ row.promiseOverdueDays }}天</el-tag>
            </el-tooltip>
          </template>
          <span v-else class="date-fallback">未承诺</span>
        </template>
      </el-table-column>
      <el-table-column label="客户" min-width="140">
        <template #default="{ row }">{{ customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <!-- M84 签单人：列表展示后端回填的姓名；历史单没有快照，显示「未指定」 -->
      <el-table-column label="签单人" width="104">
        <template #default="{ row }">
          <span v-if="row.salesmanName">{{ row.salesmanName }}</span>
          <span v-else class="date-fallback">未指定</span>
        </template>
      </el-table-column>
      <el-table-column label="来源报价" width="120">
        <template #default="{ row }">
          <span v-if="row.sourceQuotationNo">{{ row.sourceQuotationNo }}</span>
          <span v-else class="date-fallback">—</span>
        </template>
      </el-table-column>
      <el-table-column label="总金额" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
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
            link type="warning" :loading="isBusy('order-action:' + row.id)" @click="doAction(submitSalesOrder, row, '已提交')"
          >提交</el-button>
          <el-button
            v-if="hasPerm('sales:order:submit') && row.status === 'REJECTED'"
            link type="info" :loading="isBusy('order-action:' + row.id)" @click="doAction(reopenSalesOrder, row, '已回退草稿')"
          >回草稿</el-button>
          <el-button
            v-if="hasPerm('sales:order:audit') && row.status === 'SUBMITTED'"
            link type="success" :loading="isBusy('order-action:' + row.id)" @click="doAction(approveSalesOrder, row, '已审核')"
          >审核</el-button>
          <el-button
            v-if="hasPerm('sales:order:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('order-action:' + row.id)" @click="handleReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('sales:order:close') && row.status === 'APPROVED'"
            link type="info" :loading="isBusy('order-action:' + row.id)" @click="doAction(closeSalesOrder, row, '已关闭')"
          >关闭</el-button>
          <el-button
            v-if="hasPerm('sales:order:delete') && row.status === 'DRAFT'"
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
          <span class="t">{{ form.id ? '编辑销售订单' : '新建销售订单' }}</span>
          <span v-if="form.docNo" class="no">{{ form.docNo }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">基本信息</div>
        <el-form :model="form" label-width="82px">
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="客户" required>
                <el-select v-model="form.customerId" placeholder="选择客户" filterable style="width: 100%"
                           @change="onCustomerChange">
                  <el-option v-for="c in customers" :key="c.id" :label="customerLabel(c)" :value="c.id!" />
                </el-select>
                <!-- M139：选中不可发货的客户先告知，别让用户填完整张单才撞 30009 / 30010 -->
                <div v-if="deliveryBlockWarning" class="admission-warn">{{ deliveryBlockWarning }}</div>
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
              <el-form-item label="签单人">
                <el-select v-model="form.salesmanId" clearable placeholder="留空 = 跟随客户归属"
                           filterable style="width: 100%">
                  <el-option v-for="u in salesmanOptions" :key="u.value" :label="u.label" :value="u.value" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="账期(天)">
                <el-input-number v-model="form.paymentDays" :min="0" :max="365" :precision="0" :controls="false"
                                 placeholder="留空用客户账期，0=现结" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="18">
            <el-col :span="24">
              <el-form-item label="到期日">
                <span class="hint">出库日 + {{ form.paymentDays ?? '客户账期' }} 天，出库审核时写入应收</span>
              </el-form-item>
            </el-col>
          </el-row>
        </el-form>
      </div>

      <!-- 客户信用（M47）：选客户 / 改金额即预检；超限直接标红，但草稿仍可保存（提交时后端才拦） -->
      <div v-if="creditTip" class="credit-bar" :class="'credit-bar--' + (creditTip.level || 'OK').toLowerCase()">
        <div class="credit-bar__head">
          <el-tag :type="creditTagType" size="small" :effect="creditTip.allowed ? 'plain' : 'dark'">
            {{ creditLabel }}
          </el-tag>
          <span class="credit-bar__nums">{{ creditText }}</span>
        </div>
        <div v-if="creditTip.message && creditTip.level !== 'NONE'" class="credit-bar__msg">{{ creditTip.message }}</div>
        <!-- M103 信用放行：额度不足时给审批入口；已有生效放行单则直接告知，免得重复申请 -->
        <div v-if="activeRelease?.active" class="credit-bar__release credit-bar__release--ok">
          已有生效放行单 {{ activeRelease.docNo }}（至 {{ activeRelease.validUntil }}，放行 ¥{{
            money(activeRelease.releaseAmount)
          }}），本单的下单与出库可越过额度
        </div>
        <div v-else-if="creditTip.level === 'BLOCK' && form.id" class="credit-bar__release">
          <span>额度不足可申请单张放行：</span>
          <el-button
            v-if="userStore.hasPermission('sales:credit-release:manage')"
            link
            type="primary"
            @click="applyRelease"
          >
            申请放行
          </el-button>
          <span v-else class="muted">联系有「信用放行」权限的同事在放行单页面申请</span>
        </div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          销售明细 <span class="count">{{ form.items?.length || 0 }} 条</span>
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
            <el-table-column label="物料" min-width="150">
              <template #default="{ row }">
                <el-select v-model="row.materialId" placeholder="选择物料" filterable @change="onMaterialPicked(row)">
                  <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="数量" width="112">
              <template #default="{ row }">
                <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false"
                                 style="width: 100%" @change="onQuantityChanged(row)" />
              </template>
            </el-table-column>
            <el-table-column :label="isExclusive ? '单价(不含税)' : '单价(含税)'" width="120">
              <template #default="{ row }">
                <el-input-number v-model="row.price" :min="0" :precision="4" :controls="false"
                                 style="width: 100%" @change="markManual(row)" />
              </template>
            </el-table-column>
            <el-table-column label="交期" width="140">
              <template #default="{ row }">
                <el-date-picker v-model="row.deliveryDate" type="date" value-format="YYYY-MM-DD"
                                placeholder="默认订单日期" :clearable="false" style="width: 100%" />
              </template>
            </el-table-column>
            <!-- M145 税率：留空 = 下单时取物料默认税率再快照；填了就以填的为准（价内税） -->
            <el-table-column label="税率" width="90">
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
            <el-table-column label="来源" width="80" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.priceSource === 'AGREEMENT'" size="small" type="success" effect="plain">协议价</el-tag>
                <el-tag v-else-if="row.priceSource === 'MATERIAL'" size="small" type="info" effect="plain">参考价</el-tag>
                <el-tag v-else-if="row.priceSource === 'MANUAL'" size="small" type="warning" effect="plain">手工</el-tag>
                <span v-else class="muted">—</span>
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
        <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="交付要求、结算方式、特殊约定等（选填）" />
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="860px">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">销售订单</span>
          <span class="no">{{ detail?.docNo }}</span>
          <el-tag :type="STATUS_TAGS[detail?.status || ''] || 'info'" size="small">
            {{ STATUS_LABELS[detail?.status || ''] || detail?.status }}
          </el-tag>
        </div>
      </template>

      <el-descriptions :column="2" border>
        <el-descriptions-item label="客户">{{ customerMap[detail?.customerId!] || detail?.customerId }}</el-descriptions-item>
        <el-descriptions-item label="签单人">{{ detail?.salesmanName || '未指定' }}</el-descriptions-item>
        <el-descriptions-item label="订单日期">{{ detail?.orderDate }}</el-descriptions-item>
        <el-descriptions-item label="审核时间">{{ detail?.auditTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="总金额">¥ {{ $money(detail?.totalAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="来源报价" :span="2">
          <span v-if="detail?.sourceQuotationNo">{{ detail?.sourceQuotationNo }}</span>
          <span v-else class="date-fallback">手工建单，非报价转入</span>
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section" style="margin-top: 20px">
        <div class="doc-section__title">
          销售明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="detail?.items" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="116">
              <template #default="{ row }">{{ materialNameMap[row.materialId] || row.materialId }}</template>
            </el-table-column>
            <el-table-column label="数量" width="78" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column label="已发" width="76" align="right">
              <template #default="{ row }">{{ $qty(row.deliveredQty || 0) }}</template>
            </el-table-column>
            <el-table-column label="交期" width="108" align="center">
              <template #default="{ row }">{{ row.deliveryDate || '—' }}</template>
            </el-table-column>
            <el-table-column label="承诺日" width="100" align="center">
              <template #default="{ row }">
                <template v-if="row.promisedDate">
                  <span :class="{ 'promise-late': isPromiseLate(row) }">{{ row.promisedDate }}</span>
                  <el-tooltip v-if="isPromiseLate(row)" content="承诺日晚于客户要求交期">
                    <el-tag type="danger" size="small" effect="plain" style="margin-left: 4px">晚</el-tag>
                  </el-tooltip>
                </template>
                <span v-else class="date-fallback">未承诺</span>
              </template>
            </el-table-column>
            <!-- M145：单价下方给税率，金额下方给不含税——两列装四个数，不额外占宽（坑 59） -->
            <el-table-column :label="detailIsExclusive ? '单价(不含税)' : '单价(含税)'" width="80" align="right">
              <template #default="{ row }">
                {{ $money(row.price) }}
                <div class="cell-sub">{{ rateText(row.taxRate) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="金额" width="118" align="right" class-name="amount">
              <template #default="{ row }">
                ¥ {{ $money(row.amount) }}
                <div v-if="row.netAmount != null" class="cell-sub">净 {{ $money(row.netAmount) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="税额" width="88" align="right">
              <template #default="{ row }">
                <span v-if="row.taxAmount != null">{{ $money(row.taxAmount) }}</span>
                <!-- 历史行（V109 之前下单未拆分）没有税额，不显示 0 以免被当成免税 -->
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

      <ApprovalTrace biz-type="SALES_ORDER" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { materialApi, customerApi, type BaseData } from '@/api/base'
import { userOptions, type UserOption } from '@/api/user'
import {
  listSalesOrders, getSalesOrder, createSalesOrder, updateSalesOrder, deleteSalesOrder,
  submitSalesOrder, approveSalesOrder, rejectSalesOrder, closeSalesOrder, reopenSalesOrder,
  type SalesOrder, type SalesItem, checkCredit, type CreditCheckResult, getActiveRelease,
  quotePrice, type PriceQuote
} from '@/api/sales'
import { isBusy, runLocked, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { money } from '@/utils/format'
import { useListQuery } from '@/composables/useListQuery'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '已提交', APPROVED: '已审核', REJECTED: '已驳回', CLOSED: '已关闭'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger', CLOSED: 'info'
}

const userStore = useUserStore()
const router = useRouter()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<SalesOrder[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { keyword: 'string', status: 'string', promiseStatus: 'string' }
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

const salesmen = ref<UserOption[]>([])
// value 保持字符串：雪花 id 超过 JS 安全整数，转 Number 会丢精度（选张三存成别人）
const salesmanOptions = computed(() =>
  salesmen.value.map(u => ({
    value: u.id,
    label: u.status === 'DISABLED' ? `${u.realName || u.username}（已停用）` : u.realName || u.username
  })))
const materials = ref<BaseData[]>([])
const customerMap = computed(() =>
  Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const materialNameMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<SalesOrder & { items: SalesItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<SalesOrder | null>(null)

/** M146 金额口径：INCLUSIVE = 单价含税（价内拆），EXCLUSIVE = 单价不含税（价外加税） */
const isExclusive = computed(() => form.value.taxMode === 'EXCLUSIVE')
const detailIsExclusive = computed(() => (detail.value as any)?.taxMode === 'EXCLUSIVE')

/** 与后端 DECIMAL(18,4) 同精度，避免界面与落库差一分（坑 42） */
const round4 = (v: number) => Math.round(v * 10000) / 10000

/**
 * 行金额恒为**价税合计**（D1）：价内 = 数量×单价；价外 = 数量×单价 + 税额。
 * 切换口径只动单价，这个数字不变（D9）。
 */
function rowAmount(row: SalesItem) {
  const entry = round4((Number(row.quantity) || 0) * (Number(row.price) || 0))
  if (!isExclusive.value) return entry
  return round4(entry + round4(entry * (Number(row.taxRate) || 0)))
}

/**
 * 税额（与后端 TaxSplit 同口径）：价内 = 金额 − 金额/(1+税率)；价外 = 净额 × 税率。
 * 只在展示时算，提交的是税率本身与单价。
 */
function taxOf(row: SalesItem) {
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

const detailTotalHint = computed(() => detailIsExclusive.value
  ? `单价不含税 · 不含税 ¥ ${money(round4(Number((detail.value as any)?.totalAmount || 0) - detailTax.value))}`
      + ` + 税额 ¥ ${money(detailTax.value)}`
  : `含税 · 其中税额 ¥ ${money(detailTax.value)}`)

/**
 * 切口径（D9）：逐行换算单价，金额不变——含税 11.30 ↔ 不含税 10.00，都是 1130.00。
 * 税率空/0 的行不换算（没有税就没有换算关系），手工价与自动取价一视同仁。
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

// ---------------- 客户信用条（M47） ----------------
const creditTip = ref<CreditCheckResult | null>(null)
/** M103：本单是否已有生效放行单（未保存的草稿还没有 id，无从查） */
const activeRelease = ref<{ active: boolean; docNo?: string; validUntil?: string; releaseAmount?: number } | null>(null)
let creditSeq = 0

const CREDIT_LABELS: Record<string, string> = {
  NONE: '不控额度', OK: '额度充足', WARN: '已超额度', BLOCK: '额度不足', OVERDUE: '客户逾期'
}
const creditLabel = computed(() => CREDIT_LABELS[creditTip.value?.level || 'OK'] || '信用')
const creditTagType = computed(() => {
  const lv = creditTip.value?.level
  if (lv === 'WARN') return 'warning'
  if (lv === 'BLOCK' || lv === 'OVERDUE') return 'danger'
  return 'success'
})
const creditText = computed(() => {
  const t = creditTip.value
  if (!t) return ''
  if (t.level === 'NONE') return '该客户未设信用额度，不做额度管控'
  const parts = [`额度 ¥${money(t.limitAmount)}`, `已占 ¥${money(t.exposure)}`, `可用 ¥${money(t.available)}`]
  if (t.overdueDays && t.overdueDays > 0) parts.push(`最长逾期 ${t.overdueDays} 天`)
  return parts.join(' · ')
})

/** 草稿不占额度：编辑已有订单时排除自身，否则「改数量」会把自己的占用算进去 */
async function refreshCredit() {
  const customerId = form.value.customerId
  if (!formVisible.value || !customerId) {
    creditTip.value = null
    activeRelease.value = null
    return
  }
  const seq = ++creditSeq
  try {
    const r = await checkCredit({ customerId, amount: formTotal.value, excludeOrderId: form.value.id })
    if (seq === creditSeq) creditTip.value = r
  } catch {
    // 预检失败不阻断开单（后端提交时还会再校验一次），静默隐藏即可
    if (seq === creditSeq) creditTip.value = null
  }
  // 已保存的订单顺带查一下生效放行单；查询失败同样静默（不影响开单）
  if (form.value.id) {
    try {
      const a = await getActiveRelease(form.value.id)
      if (seq === creditSeq) activeRelease.value = a
    } catch {
      if (seq === creditSeq) activeRelease.value = null
    }
  } else {
    activeRelease.value = null
  }
}

/** 额度不足时把订单带到放行单页面建单（订单必须先保存，放行单挂的是订单 id） */
function applyRelease() {
  router.push({
    path: '/sales/credit-release',
    query: {
      orderId: form.value.id,
      orderNo: form.value.docNo,
      amount: formTotal.value ? String(formTotal.value) : undefined
    }
  })
}

watch([() => form.value.customerId, formTotal, formVisible], refreshCredit)

/**
 * 取价（M135）：一律走后端 quotePrice，**前端不再用本地物料参考价兜底**——
 * 「界面默认价」与「保存落库价」必须是同一套口径，各算一遍是这条链最容易出错的地方。
 *
 * <p>已手工改过价的行（priceTouched）不再回填：销售的改价是商务决定，不能被数量/物料变动抹掉。</p>
 */
async function refillPrice(row: SalesItem) {
  if (!row.materialId) return
  // 换物料时把物料默认税率带过来做预览；提交时后端仍以请求值为准（请求空才回落物料，D2）
  const picked = materials.value.find(m => m.id === row.materialId)
  row.taxRate = picked?.taxRate == null ? undefined : Number(picked.taxRate)
  if ((row as any).priceTouched) return
  // 竞态按行维护：多行同时取价时，全局计数会让先发的响应被判过期
  const seq = ((row as any).__priceSeq = ((row as any).__priceSeq || 0) + 1)
  try {
    const q = (await quotePrice({
      customerId: form.value.customerId ? String(form.value.customerId) : undefined,
      materialId: String(row.materialId),
      quantity: row.quantity,
      date: form.value.orderDate
    })) as unknown as PriceQuote
    // 竞态保护：只让最后一次请求落地（连续换物料时先发的可能后到）
    if (seq !== (row as any).__priceSeq) return
    row.price = Number(q.price || 0)
    ;(row as any).priceSource = q.source
    ;(row as any).agreementPrice = q.agreementPrice
  } catch {
    /* 请求拦截器已统一提示；取不到价时保留原价，不阻断开单 */
  }
}

function onMaterialPicked(row: SalesItem) {
  ;(row as any).priceTouched = false
  refillPrice(row)
}

function onQuantityChanged(row: SalesItem) {
  refillPrice(row)
}

/** 手工改价：打标记，后续数量/物料变动不再自动回填（提交时按手工价落库） */
function markManual(row: SalesItem) {
  ;(row as any).priceTouched = true
  ;(row as any).priceSource = 'MANUAL'
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listSalesOrders({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: filters.keyword ? String(filters.keyword) : undefined,
      status: filters.status ? String(filters.status) : undefined,
      promiseStatus: filters.promiseStatus ? String(filters.promiseStatus) : undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

/** 导出当前筛选条件下的全量销售订单（状态转中文，金额两位小数） */
async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated } = await collectAll<SalesOrder>((pageNum, pageSize) =>
      listSalesOrders({
        pageNum, pageSize,
        keyword: filters.keyword ? String(filters.keyword) : undefined,
        status: filters.status ? String(filters.status) : undefined,
        promiseStatus: filters.promiseStatus ? String(filters.promiseStatus) : undefined
      }) as any
    )
    const columns: CsvColumn<SalesOrder>[] = [
      { title: '单据号', value: row => row.docNo },
      { title: '订单日期', value: row => row.orderDate },
      { title: '交期', value: row => row.deliveryDate },
      { title: '承诺日', value: row => row.latestPromiseDate },
      { title: '承诺逾期天数', value: row => row.promiseOverdueDays ?? 0 },
      { title: '客户', value: row => customerMap.value[row.customerId!] || row.customerId },
      { title: '签单人', value: row => row.salesmanName || '未指定' },
      { title: '来源报价', value: row => row.sourceQuotationNo || '' },
      { title: '总金额', value: row => row.totalAmount ?? 0, digits: 2 },
      { title: '状态', value: row => STATUS_LABELS[row.status as string] || row.status },
      { title: '审核时间', value: row => row.auditTime },
      { title: '备注', value: row => row.remark }
    ]
    downloadCsv(stampedName('销售订单'), toCsv(columns, rows))
    ElMessage.success(truncated ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

async function loadOptions() {
  const [cRes, mRes, uRes] = await Promise.all([
    customerApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 }),
    // 拿不到用户列表不能让整个页面起不来：业务员是可选字段
    userOptions().catch(() => [] as UserOption[])
  ]) as any[]
  customers.value = cRes.records
  materials.value = mRes.records
  salesmen.value = uRes || []
}

/**
 * 换客户时带出该客户的归属业务员（M84）。
 * <p>只在「签单人还空着」时填，不动用户已经手改过的值。
 */
function onCustomerChange(customerId: any) {
  if (form.value.salesmanId) return
  const c = customers.value.find(x => x.id === customerId)
  if (c?.salesmanId) form.value.salesmanId = c.salesmanId
}

/** 行交期默认跟随订单日期：MRP 每行都要有需求日，留空后端也会兜底，但界面上得看得见 */
function addItem() {
  form.value.items.push({ materialId: undefined, quantity: 1, price: 0, deliveryDate: form.value.orderDate,
    taxMode: form.value.taxMode, priceTouched: false, priceSource: undefined } as any)
}

function openCreate() {
  form.value = { customerId: undefined, salesmanId: undefined, orderDate: today(), paymentDays: undefined, remark: '',
    // M146：默认含税（与 V110 迁移默认值一致），业务员按需切到不含税
    taxMode: 'INCLUSIVE',
    items: [{ materialId: undefined, quantity: 1, price: 0, deliveryDate: today(),
      priceTouched: false, priceSource: undefined } as any] }
  formVisible.value = true
}

async function openEdit(row: SalesOrder) {
  const resp = await getSalesOrder(row.id!) as any
  form.value = {
    ...resp.order,
    items: (resp.items || []).map((it: any) => ({
      materialId: it.materialId, quantity: Number(it.quantity), price: Number(it.price),
      deliveryDate: it.deliveryDate || resp.order.orderDate, remark: it.remark,
      // 已有行的价是商务事实：默认按手工价处理，改数量时不被自动覆盖
      priceTouched: true, priceSource: it.priceSource, agreementPrice: it.agreementPrice
    }))
  }
  formVisible.value = true
}

/** 提交载荷：自动取价的行不带 price（交给后端取价并记来源），手工改过的带实际价 */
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
    if (form.value.id) {
      await updateSalesOrder(form.value.id, { ...form.value, items: items.map(toPayloadItem) })
    } else {
      await createSalesOrder({ ...form.value, items: items.map(toPayloadItem) })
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

async function doActionRaw(fn: (id: string | number) => Promise<any>, row: SalesOrder, successMsg: string) {
  await fn(row.id!)
  ElMessage.success(successMsg)
  await load(pageNum.value)
}

const doAction = (fn: (id: string | number) => Promise<any>, row: any, successMsg: string) =>
  runLocked('order-action:' + row.id, () => doActionRaw(fn, row, successMsg))

/** 驳回要带意见：走审批链时后端强制必填，取消弹窗不发请求 */
const handleReject = (row: any) => runLocked('order-action:' + row.id, async () => {
  const r = await ElMessageBox.prompt('驳回原因（会记入单据审批记录，提交人可修改后重新提交）', '驳回销售订单', {
    inputType: 'textarea',
    inputPlaceholder: '如：数量与需求不符，重新确认',
    confirmButtonText: '确认驳回',
    cancelButtonText: '取消'
  }).catch(() => null) as any
  if (!r) return
  await rejectSalesOrder(row.id, (r.value || '').trim() || undefined)
  ElMessage.success('已驳回')
  await load(pageNum.value)
})

async function handleDeleteRaw(row: SalesOrder) {
  await ElMessageBox.confirm(`确定删除订单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteSalesOrder(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

/** 承诺日晚于客户要求交期（要求日为空按订单日期比，与后端口径一致；yyyy-MM-dd 可安全比串） */
function isPromiseLate(row: SalesItem) {
  if (!row.promisedDate) return false
  const request = row.deliveryDate || detail.value?.orderDate
  return !!request && row.promisedDate > request
}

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

/* 选中不可发货客户时的一行提示（M139）：行内小字，不把表单项撑高 */
.admission-warn {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.3;
  color: var(--el-color-danger);
}

/* 承诺拖延用警示色，色值取主题令牌，换肤时自动跟随 */
.promise-late {
  color: var(--el-color-danger);
  font-weight: 600;
}

/* 账期说明的辅助文字：弱化但可读，色值取主题令牌以免换肤后失配 */
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}

/* 信用条：颜色全部走主题令牌，换肤自动跟随 */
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
.credit-bar--warn {
  border-color: var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
}
.credit-bar--warn .credit-bar__msg {
  color: var(--el-color-warning-dark-2);
}
.credit-bar--block,
.credit-bar--overdue {
  border-color: var(--el-color-danger-light-5);
  background: var(--el-color-danger-light-9);
}
.credit-bar__release {
  margin-top: 2px;
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
  color: var(--el-text-color-regular);
}
.credit-bar__release--ok {
  color: var(--el-color-success-dark-2);
}
.muted {
  color: var(--el-text-color-secondary);
}
</style>
