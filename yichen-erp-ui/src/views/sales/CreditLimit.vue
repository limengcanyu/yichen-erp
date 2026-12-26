<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword"
        placeholder="搜索客户编码 / 名称..."
        clearable
        style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-switch v-model="onlyOver" active-text="只看超限" style="margin-right: 12px" @change="load(1)" />
      <el-switch v-model="onlyOverdue" active-text="只看逾期" style="margin-right: 12px" @change="load(1)" />
      <el-button @click="load(1)">搜索</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
    </div>

    <el-alert
      v-if="truncated"
      type="warning"
      :closable="false"
      show-icon
      style="margin-bottom: 12px"
      title="客户数超过单次扫描上限（2000 家），合计与分页只覆盖已扫描的客户，请用关键词收窄"
    />

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="code" label="客户编码" width="110" show-overflow-tooltip />
      <el-table-column prop="name" label="客户名称" min-width="150" show-overflow-tooltip />
      <el-table-column label="信用额度" width="115" align="right">
        <template #default="{ row }">
          <span v-if="Number(row.creditLimit) > 0">¥ {{ $money(row.creditLimit) }}</span>
          <el-tag v-else size="small" type="info" effect="plain">不控</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="占用率" width="145">
        <template #default="{ row }">
          <template v-if="row.usageRate != null">
            <el-progress
              :percentage="Math.min(Number(row.usageRate), 100)"
              :status="Number(row.usageRate) > 100 ? 'exception' : Number(row.usageRate) >= 90 ? 'warning' : undefined"
              :stroke-width="10"
              :show-text="false"
            />
            <span class="rate" :class="{ over: Number(row.usageRate) > 100 }">{{ pct(row.usageRate) }}%</span>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="敞口" width="125" align="right">
        <template #default="{ row }">
          <el-tooltip
            :content="`未结应收 ¥${$money(row.unsettledAmount)} + 已审核未交订单 ¥${$money(row.openOrderAmount)}`"
            placement="top"
          >
            <span class="link-like">¥ {{ $money(row.exposure) }}</span>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="可用" width="115" align="right">
        <template #default="{ row }">
          <span v-if="row.available == null" class="muted">—</span>
          <span v-else :class="{ negative: Number(row.available) < 0 }">¥ {{ $money(row.available) }}</span>
        </template>
      </el-table-column>
      <!-- 逾期天数与金额合成一列：宽表定宽列总和必须留在可视区内（坑 43），拆两列会把「超限处理」挤到操作列下面 -->
      <el-table-column label="逾期" width="120" align="center">
        <template #default="{ row }">
          <template v-if="row.maxOverdueDays > 0">
            <el-tag type="danger" size="small">{{ row.maxOverdueDays }} 天</el-tag>
            <div class="sub">¥ {{ $money(row.overdueAmount) }}</div>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="超限处理" width="95" align="center">
        <template #default="{ row }">
          <el-tag :type="row.creditCheck === 'WARN' ? 'warning' : 'danger'" size="small" effect="plain">
            {{ row.creditCheck === 'WARN' ? '仅提醒' : '直接拒绝' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">明细</el-button>
          <el-button v-if="hasPerm('sales:credit:edit')" link type="primary" @click="openEdit(row)">改额度</el-button>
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
      :page-sizes="[20, 50, 100]"
      :page-size="pageSize"
      :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <!-- 客户信用明细 -->
    <el-drawer v-model="detailVisible" size="640px" title="客户信用明细">
      <template v-if="detail">
        <div class="doc-section__title">
          {{ detail.snapshot.code }} - {{ detail.snapshot.name }}
        </div>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="信用额度">
            {{ Number(detail.snapshot.creditLimit) > 0 ? '¥ ' + $money(detail.snapshot.creditLimit) : '不控（额度 0）' }}
          </el-descriptions-item>
          <el-descriptions-item label="可用">
            {{ detail.snapshot.available == null ? '—' : '¥ ' + $money(detail.snapshot.available) }}
          </el-descriptions-item>
          <el-descriptions-item label="未结应收">¥ {{ $money(detail.snapshot.unsettledAmount) }}</el-descriptions-item>
          <el-descriptions-item label="已审核未交订单">¥ {{ $money(detail.snapshot.openOrderAmount) }}</el-descriptions-item>
          <el-descriptions-item label="敞口合计">¥ {{ $money(detail.snapshot.exposure) }}</el-descriptions-item>
          <el-descriptions-item label="占用率">
            {{ detail.snapshot.usageRate == null ? '—' : pct(detail.snapshot.usageRate) + '%' }}
          </el-descriptions-item>
          <el-descriptions-item label="最长逾期">{{ detail.snapshot.maxOverdueDays }} 天</el-descriptions-item>
          <el-descriptions-item label="逾期金额">¥ {{ $money(detail.snapshot.overdueAmount) }}</el-descriptions-item>
          <el-descriptions-item label="超限处理">
            {{ detail.snapshot.creditCheck === 'WARN' ? '仅提醒（WARN）' : '直接拒绝（BLOCK）' }}
          </el-descriptions-item>
          <el-descriptions-item label="逾期拦截阈值">
            {{ detail.snapshot.creditOverdueDays > 0 ? detail.snapshot.creditOverdueDays + ' 天' : '不启用' }}
          </el-descriptions-item>
        </el-descriptions>

        <div class="doc-section__title" style="margin-top: 18px">
          未结应收 <span class="count">{{ detail.receivables.length }} 笔</span>
        </div>
        <el-table :data="detail.receivables" border size="small" max-height="230">
          <el-table-column prop="docNo" label="应收单号" min-width="140" />
          <el-table-column prop="dueDate" label="到期日" width="106" align="center" />
          <el-table-column label="未结" width="104" align="right">
            <template #default="{ row }">¥ {{ $money(row.unsettled) }}</template>
          </el-table-column>
          <el-table-column label="逾期" width="80" align="center">
            <template #default="{ row }">
              <span :class="{ negative: row.overdueDays > 0 }">{{ row.overdueDays > 0 ? row.overdueDays + ' 天' : '—' }}</span>
            </template>
          </el-table-column>
          <template #empty><span class="muted">无未结应收</span></template>
        </el-table>

        <div class="doc-section__title" style="margin-top: 18px">
          已审核未交订单 <span class="count">{{ detail.openOrders.length }} 张</span>
        </div>
        <el-table :data="detail.openOrders" border size="small" max-height="230">
          <el-table-column prop="docNo" label="订单号" min-width="140" />
          <el-table-column prop="orderDate" label="订单日期" width="106" align="center" />
          <el-table-column label="剩余金额" width="110" align="right">
            <template #default="{ row }">¥ {{ $money(row.remainingAmount) }}</template>
          </el-table-column>
          <el-table-column label="剩余行数" width="90" align="center">
            <template #default="{ row }">{{ row.remainingLines }}</template>
          </el-table-column>
          <template #empty><span class="muted">无未交订单</span></template>
        </el-table>
      </template>
    </el-drawer>

    <!-- 改额度 -->
    <el-dialog v-model="editVisible" width="460px" title="调整信用额度" :close-on-click-modal="false">
      <el-form :model="editForm" label-width="112px">
        <el-form-item label="客户">
          <span>{{ editForm.code }} - {{ editForm.name }}</span>
        </el-form-item>
        <el-form-item label="信用额度">
          <el-input-number v-model="editForm.creditLimit" :min="0" :precision="2" :controls="false" style="width: 100%" />
          <div class="hint">0 = 不做额度管控（与 SAP「未维护额度即不检查」一致）</div>
        </el-form-item>
        <el-form-item label="超限处理">
          <el-radio-group v-model="editForm.creditCheck">
            <el-radio value="BLOCK">直接拒绝</el-radio>
            <el-radio value="WARN">仅提醒</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="逾期拦截阈值">
          <el-input-number v-model="editForm.creditOverdueDays" :min="0" :max="365" :precision="0" :controls="false" style="width: 100%" />
          <div class="hint">0 = 不启用；设为 N 时，最长逾期 ≥ N 天即拒绝下单与出库（与超限处理无关）</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/store/user'
import {
  listCreditView, getCreditDetail, updateCustomerCredit,
  type CreditViewRow, type CreditDetail
} from '@/api/sales'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import TableSkeleton from '@/components/TableSkeleton.vue'

const userStore = useUserStore()

/** 占用率保留一位小数（150.00% 读起来太啰嗦，且超限时重点是要「一眼看到 >100」） */
const pct = (v?: number | null) => (v == null ? '—' : Number(v).toFixed(1))
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<CreditViewRow[]>([])
const total = ref(0)
const truncated = ref(false)
const loading = ref(false)
const exporting = ref(false)
const pageNum = ref(1)
const pageSize = ref(20)
const keyword = ref('')
const onlyOver = ref(false)
const onlyOverdue = ref(false)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listCreditView({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: keyword.value || undefined,
      onlyOver: onlyOver.value,
      onlyOverdue: onlyOverdue.value
    })
    records.value = data.records || []
    total.value = Number(data.total || 0)
    truncated.value = !!data.truncated
  } finally {
    loading.value = false
  }
}

function onSizeChange(size: number) {
  pageSize.value = size
  load(1)
}

async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated: cut } = await collectAll<CreditViewRow>((pageNum, pageSize) =>
      listCreditView({
        pageNum, pageSize,
        keyword: keyword.value || undefined,
        onlyOver: onlyOver.value,
        onlyOverdue: onlyOverdue.value
      }) as any
    )
    const columns: CsvColumn<CreditViewRow>[] = [
      { title: '客户编码', value: r => r.code },
      { title: '客户名称', value: r => r.name },
      { title: '信用额度', value: r => r.creditLimit ?? 0, digits: 2 },
      { title: '未结应收', value: r => r.unsettledAmount ?? 0, digits: 2 },
      { title: '未交订单', value: r => r.openOrderAmount ?? 0, digits: 2 },
      { title: '敞口', value: r => r.exposure ?? 0, digits: 2 },
      { title: '可用', value: r => r.available ?? '', digits: 2 },
      { title: '占用率%', value: r => r.usageRate ?? '', digits: 1 },
      { title: '最长逾期天数', value: r => r.maxOverdueDays ?? 0 },
      { title: '逾期金额', value: r => r.overdueAmount ?? 0, digits: 2 },
      { title: '超限处理', value: r => (r.creditCheck === 'WARN' ? '仅提醒' : '直接拒绝') },
      { title: '逾期阈值天数', value: r => r.creditOverdueDays ?? 0 }
    ]
    downloadCsv(stampedName('客户信用'), toCsv(columns, rows))
    ElMessage.success(cut ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

// ---------------- 明细 ----------------
const detailVisible = ref(false)
const detail = ref<CreditDetail | null>(null)

async function openDetail(row: CreditViewRow) {
  detail.value = await getCreditDetail(row.customerId)
  detailVisible.value = true
}

// ---------------- 改额度 ----------------
const editVisible = ref(false)
const saving = ref(false)
const editForm = ref<{ customerId?: string; code?: string; name?: string; creditLimit?: number; creditCheck?: string; creditOverdueDays?: number }>({})

function openEdit(row: CreditViewRow) {
  editForm.value = {
    customerId: row.customerId,
    code: row.code,
    name: row.name,
    creditLimit: Number(row.creditLimit || 0),
    creditCheck: row.creditCheck || 'BLOCK',
    creditOverdueDays: Number(row.creditOverdueDays || 0)
  }
  editVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!editForm.value.customerId) return
  saving.value = true
  try {
    await updateCustomerCredit(editForm.value.customerId, {
      creditLimit: Number(editForm.value.creditLimit || 0),
      creditCheck: editForm.value.creditCheck || 'BLOCK',
      creditOverdueDays: Number(editForm.value.creditOverdueDays || 0)
    })
    ElMessage.success('已保存')
    editVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

onMounted(() => load(1))
</script>

<style scoped>
.rate {
  margin-left: 8px;
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.rate.over {
  color: var(--el-color-danger);
  font-weight: 600;
}
.negative {
  color: var(--el-color-danger);
  font-weight: 600;
}
.muted {
  color: var(--el-text-color-placeholder);
}
.sub {
  font-size: 11px;
  color: var(--el-color-danger);
  line-height: 1.3;
}
.link-like {
  cursor: help;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
  margin-top: 4px;
}
.doc-section__title {
  font-weight: 600;
  margin-bottom: 8px;
}
.doc-section__title .count {
  font-weight: 400;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
