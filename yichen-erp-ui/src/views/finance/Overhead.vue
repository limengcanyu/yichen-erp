<template>
  <el-card>
    <div class="toolbar">
      <span class="field-label">期间</span>
      <el-date-picker v-model="period" type="month" value-format="YYYY-MM" :clearable="false"
        style="width: 130px; margin-right: 12px" @change="load" />
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="hint">月末两步：先把 5101 的车间费用归集成一张单并过账，再按标准分摊到本期完工入库的批次上</span>
    </div>

    <el-alert v-if="diffWarn" type="warning" show-icon :closable="false" class="diff-tip"
      :title="diffWarnTitle" :description="diffWarnDesc" />

    <el-row :gutter="16" class="metrics">
      <el-col :span="5">
        <el-card shadow="never"><div class="label">归集合计</div>
          <div class="value">¥ {{ money(view.totalAmount) }}</div>
          <div class="sub">{{ view.status === 'POSTED' ? '已过账 ' + (view.voucherNo || '') : '草稿未过账' }}</div></el-card>
      </el-col>
      <el-col :span="5">
        <el-card shadow="never"><div class="label">5101 账面余额</div>
          <div class="value" :class="{ danger: diffNotZero }">¥ {{ money(view.glBalance) }}</div>
          <div class="sub">借方累计 − 贷方累计</div></el-card>
      </el-col>
      <el-col :span="5">
        <el-card shadow="never"><div class="label">差额</div>
          <div class="value" :class="diffNotZero ? 'danger' : 'ok'">¥ {{ money(view.glDiff) }}</div>
          <div class="sub">账面 − 还挂在 5101 上的金额，正常 0</div></el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never"><div class="label">可分配入库单</div>
          <div class="value">{{ view.eligibleCount || 0 }}</div>
          <div class="sub">本期完工入库批次</div></el-card>
      </el-col>
      <el-col :span="5">
        <el-card shadow="never"><div class="label">已排除</div>
          <div class="value">{{ view.excludedCount || 0 }}</div>
          <div class="sub">含 MES 附加费 ¥ {{ money(view.excludedAmount) }}</div></el-card>
      </el-col>
    </el-row>
  </el-card>

  <el-card class="block">
    <template #header>
      <div class="card-head">
        <span class="card-title">① 制造费用归集</span>
        <el-tag v-if="view.status === 'POSTED'" type="success" size="small" effect="plain">已过账</el-tag>
        <el-tag v-else-if="view.status === 'REVERSED'" type="info" size="small" effect="plain">已红冲</el-tag>
        <el-tag v-else type="warning" size="small" effect="plain">草稿</el-tag>
        <span class="doc-no">{{ view.docNo || '本期还没有归集单' }}</span>
        <span v-if="view.voucherNo" class="doc-no">凭证 {{ view.voucherNo }}</span>
      </div>
    </template>

    <el-table :data="items" border class="item-table" :row-class-name="() => ''">
      <el-table-column label="行号" width="64" align="center">
        <template #default="{ $index }">{{ $index + 1 }}</template>
      </el-table-column>
      <el-table-column label="费用科目" width="240">
        <template #default="{ row }">
          <el-input v-model="row.subjectCode" placeholder="如 6602" :disabled="!editable"
            style="width: 84px; margin-right: 6px" />
          <el-input v-model="row.subjectName" placeholder="科目名称" :disabled="!editable"
            style="width: 132px" />
        </template>
      </el-table-column>
      <el-table-column label="金额" width="188" align="right">
        <template #default="{ row }">
          <el-input-number v-model="row.amount" :min="0" :precision="2" :controls="false"
            :disabled="!editable" style="width: 100%" />
        </template>
      </el-table-column>
      <el-table-column label="摘要" min-width="220">
        <template #default="{ row }">
          <el-input v-model="row.summary" placeholder="如 车间水电 / 车间管理人员工资" :disabled="!editable" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="86" align="center">
        <template #default="{ $index }">
          <el-button v-if="editable" link type="danger" @click="removeItem($index)">删除</el-button>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
    </el-table>

    <div class="foot">
      <el-button v-if="editable" size="small" @click="addItem">+ 加一行</el-button>
      <span class="total">合计 ¥ {{ money(itemTotal) }}</span>
      <div class="spacer" />
      <el-button v-if="view.canSave" type="primary" :loading="saving" :disabled="!hasPerm('fin:period')"
        @click="onSave">保存草稿</el-button>
      <el-button v-if="view.canPost" type="primary" :loading="posting" :disabled="!hasPerm('fin:period')"
        @click="onPost">过账（借 5101 / 贷 明细）</el-button>
      <el-button v-if="view.canReverse" type="danger" plain :loading="reversing"
        :disabled="!hasPerm('fin:period')" @click="onReverse">红冲归集单</el-button>
    </div>
    <div class="tip">
      明细科目必须是 6 开头的损益类费用科目（如 6601 工资 / 6602 水电 / 6603 折旧），
      拿 5101 或 1405 归集会被拒绝：归集单是「把费用搬进制造费用池」，不是再造一个费用科目。
    </div>
  </el-card>

  <el-card class="block">
    <template #header>
      <div class="card-head">
        <span class="card-title">② 期末分配</span>
        <el-tag v-if="alloc && alloc.status === 'APPLIED'" type="success" size="small" effect="plain">已分配</el-tag>
        <el-tag v-else-if="alloc && alloc.status === 'REVERSED'" type="info" size="small" effect="plain">已反分配</el-tag>
        <span class="doc-no">{{ alloc && alloc.docNo ? alloc.docNo : '还未分配' }}</span>
        <span v-if="alloc && alloc.voucherNo" class="doc-no">凭证 {{ alloc.voucherNo }}</span>
      </div>
    </template>

    <div class="toolbar inner">
      <span class="field-label">分摊标准</span>
      <el-select v-model="baseType" style="width: 210px; margin-right: 12px" :disabled="allocApplied">
        <el-option v-for="b in baseTypes" :key="b.value" :value="b.value" :label="b.label" />
      </el-select>
      <el-button :loading="previewing" :disabled="!view.canAllocate || allocApplied" @click="onPreview">试算</el-button>
      <el-button type="primary" :loading="applying"
        :disabled="!view.canAllocate || allocApplied || !hasPerm('fin:period')" @click="onApply">应用分配</el-button>
      <el-button v-if="allocApplied" type="danger" plain :loading="reversingAlloc"
        :disabled="!hasPerm('fin:period')" @click="onReverseAllocation">反分配</el-button>
      <span class="hint">应用后逐条入库流水重估成本，账记得「借 5002 生产成本差异 / 贷 5101 制造费用」</span>
    </div>

    <el-table :data="allocLines" border v-loading="previewing || applying">
      <el-table-column prop="lineNo" label="行号" width="60" align="center" />
      <el-table-column prop="workOrderNo" label="工单号" width="140" show-overflow-tooltip />
      <el-table-column prop="materialName" label="物料" min-width="150" show-overflow-tooltip />
      <el-table-column prop="quantity" label="入库数量" width="96" align="right">
        <template #default="{ row }">{{ qty(row.quantity) }}</template>
      </el-table-column>
      <el-table-column label="基数" width="120" align="right">
        <template #default="{ row }">{{ qty(row.baseValue) }}</template>
      </el-table-column>
      <el-table-column label="分摊额" width="122" align="right">
        <template #default="{ row }">¥ {{ money(row.shareAmount) }}</template>
      </el-table-column>
      <el-table-column label="原目标" width="112" align="right">
        <template #default="{ row }">¥ {{ money(row.oldTargetAmount) }}</template>
      </el-table-column>
      <el-table-column label="新目标" width="112" align="right">
        <template #default="{ row }">¥ {{ money(row.newTargetAmount) }}</template>
      </el-table-column>
      <el-table-column prop="adjustDocNo" label="调整单" width="140" show-overflow-tooltip />
      <el-table-column label="状态" width="92" align="center">
        <template #default="{ row }">
          <el-tag v-if="row.zeroBase" size="small" type="info" effect="plain">基数为 0</el-tag>
          <el-tag v-else-if="row.status === 'REVERSED'" size="small" type="info" effect="plain">已回退</el-tag>
          <el-tag v-else-if="row.status === 'APPLIED'" size="small" type="success" effect="plain">已分摊</el-tag>
          <span v-else class="muted">试算</span>
        </template>
      </el-table-column>
    </el-table>

    <div class="foot">
      <span class="total">分摊合计 ¥ {{ money(allocShareTotal) }}</span>
      <span class="muted">分配金额取归集单合计 ¥ {{ money(alloc ? alloc.totalAmount : view.totalAmount) }}</span>
      <span v-if="allocExcluded" class="muted">· 已排除 {{ allocExcluded }} 张含 MES 附加费的入库单</span>
    </div>
    <div class="tip">
      已含 MES 附加费的入库单会被排除：那笔费用在 MES 报工时就进了工单成本，再分摊一次就是重复计费。
      基数按所选标准计算，尾差由最后一条明细吸收，保证分摊合计恒等于归集单合计。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import {
  applyOverheadAllocation, getLatestOverheadAllocation, getOverheadPeriod, postOverheadPeriod,
  previewOverheadAllocation, reverseOverheadAllocation, reverseOverheadPeriod, saveOverheadPeriod,
  type OverheadAllocationLineView, type OverheadAllocationView, type OverheadItemView,
  type OverheadPeriodView,
} from '@/api/finance'

const baseTypes = [
  { value: 'MATERIAL', label: '按材料成本' },
  { value: 'QTY', label: '按入库数量' },
  { value: 'LABOR_MINUTES', label: '按报工工时' },
]

const userStore = useUserStore()
const hasPerm = (code?: string) => userStore.hasPermission(code!)

const now = new Date()
const period = ref(`${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`)
const baseType = ref('MATERIAL')
const view = ref<OverheadPeriodView>({ period: period.value })
const items = ref<OverheadItemView[]>([])
const alloc = ref<OverheadAllocationView | null>(null)
const previewLines = ref<OverheadAllocationLineView[]>([])

const loading = ref(false)
const saving = ref(false)
const posting = ref(false)
const reversing = ref(false)
const previewing = ref(false)
const applying = ref(false)
const reversingAlloc = ref(false)

const editable = computed(() => view.value.canSave === true)
const allocApplied = computed(() => alloc.value?.status === 'APPLIED')
const allocLines = computed(() => {
  if (allocApplied.value || (alloc.value && alloc.value.status === 'REVERSED')) {
    return alloc.value?.lines || []
  }
  return previewLines.value
})
const itemTotal = computed(() => items.value.reduce((s, i) => s + Number(i.amount || 0), 0))
const allocShareTotal = computed(() =>
  (allocLines.value || []).reduce((s, l) => s + Number(l.shareAmount || 0), 0))
const allocExcluded = computed(() => (alloc.value ? alloc.value.excludedCount : view.value.excludedCount) || 0)
const diffNotZero = computed(() => Math.abs(Number(view.value.glDiff || 0)) >= 0.01)
const diffWarn = computed(() => diffNotZero.value || (view.value.excludedCount || 0) > 0)
const diffWarnTitle = computed(() => diffNotZero.value
  ? `5101 账面余额与应有余额相差 ¥ ${money(view.value.glDiff)}`
  : `本期有 ${view.value.excludedCount} 张入库单已含 MES 附加费，不参与分摊`)
const diffWarnDesc = computed(() => diffNotZero.value
  ? '差额来自绕过归集单手工记的 5101 分录。要么补给归集单，要么把那笔手工凭证冲掉——分配只按归集单合计走。'
  : `这些单的费用在 MES 报工时已计入工单成本（合计 ¥ ${money(view.value.excludedAmount)}），再分摊一次就是重复。`)

function money(v: any) {
  return Number(v || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

function qty(v: any) {
  const n = Number(v || 0)
  return n.toLocaleString('zh-CN', { maximumFractionDigits: 4 })
}

async function load() {
  loading.value = true
  try {
    const data = await getOverheadPeriod(period.value)
    view.value = data
    items.value = (data.items || []).map(i => ({ ...i }))
    if (!items.value.length && data.canSave) {
      items.value = [{ subjectCode: '6602', subjectName: '车间水电', amount: 0, summary: '' }]
    }
    const latest = await getLatestOverheadAllocation(period.value)
    alloc.value = latest || null
    if (alloc.value) {
      // 已分配/已反分配的批次要把它当时用的标准回填到下拉，否则页面永远显示默认的「按材料成本」，
      // 与实际分摊口径不一致（真实操作里最容易看串的地方）
      if (alloc.value.baseType) baseType.value = alloc.value.baseType
    } else {
      previewLines.value = []
    }
  } finally {
    loading.value = false
  }
}

function addItem() {
  items.value.push({ subjectCode: '', subjectName: '', amount: 0, summary: '' })
}

function removeItem(index: number) {
  items.value.splice(index, 1)
}

async function onSave() {
  if (!items.value.length) {
    ElMessage.warning('至少要有一行明细')
    return
  }
  saving.value = true
  try {
    await saveOverheadPeriod({
      period: period.value,
      remark: view.value.remark || undefined,
      items: items.value.filter(i => i.subjectCode && Number(i.amount || 0) > 0),
    })
    ElMessage.success('归集单已保存')
    await load()
  } finally {
    saving.value = false
  }
}

async function onPost() {
  if (!view.value.id) return
  await ElMessageBox.confirm(
    `按归集单合计 ¥ ${money(view.value.totalAmount)} 过账：借 5101 制造费用，贷各行费用科目。过账后明细不能再改。`,
    '过账归集单', { type: 'warning' })
  posting.value = true
  try {
    await postOverheadPeriod(view.value.id)
    ElMessage.success('已过账')
    await load()
  } finally {
    posting.value = false
  }
}

async function onReverse() {
  if (!view.value.id) return
  await ElMessageBox.confirm('红冲归集单会同时冲销它的凭证；若本期已分配，请先反分配。', '红冲归集单', { type: 'warning' })
  reversing.value = true
  try {
    await reverseOverheadPeriod(view.value.id)
    ElMessage.success('已红冲')
    await load()
  } finally {
    reversing.value = false
  }
}

async function onPreview() {
  previewing.value = true
  try {
    const data = await previewOverheadAllocation({ period: period.value, baseType: baseType.value })
    previewLines.value = data.lines || []
    alloc.value = null
    ElMessage.success(`试算完成：${previewLines.value.length} 条入库流水`)
  } finally {
    previewing.value = false
  }
}

async function onApply() {
  await ElMessageBox.confirm(
    `按「${baseTypes.find(b => b.value === baseType.value)?.label}」把 ¥ ${money(view.value.totalAmount)} `
      + '分摊到本期完工入库批次，并逐条重估这些批次的成本。分配后一个期间只能反分配后再重分。',
    '应用分配', { type: 'warning' })
  applying.value = true
  try {
    const data = await applyOverheadAllocation({ period: period.value, baseType: baseType.value })
    alloc.value = data
    previewLines.value = []
    ElMessage.success(`已分配 ${data.docNo}，凭证 ${data.voucherNo}`)
    await load()
  } finally {
    applying.value = false
  }
}

async function onReverseAllocation() {
  if (!alloc.value?.id) return
  await ElMessageBox.confirm('反分配会把每条入库流水的成本设回分配前的目标金额，并冲销分配凭证。', '反分配', { type: 'warning' })
  reversingAlloc.value = true
  try {
    const data = await reverseOverheadAllocation(alloc.value.id)
    alloc.value = data
    ElMessage.success('已反分配')
    await load()
  } finally {
    reversingAlloc.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}
.toolbar.inner {
  margin-top: 4px;
}
.field-label {
  margin-right: 6px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.hint {
  margin-left: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.diff-tip {
  margin-bottom: 12px;
}
.metrics {
  margin-bottom: 4px;
}
.metrics .label {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.metrics .value {
  font-size: 20px;
  font-weight: 600;
  margin: 4px 0 2px;
}
.metrics .value.ok {
  color: var(--el-color-success);
}
.metrics .value.danger {
  color: var(--el-color-danger);
}
.metrics .sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.block {
  margin-top: 16px;
}
.card-head {
  display: flex;
  align-items: center;
  gap: 10px;
}
.card-title {
  font-weight: 600;
}
.doc-no {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.foot {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 12px;
}
.foot .total {
  font-weight: 600;
}
.foot .spacer {
  flex: 1;
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.tip {
  margin-top: 10px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.7;
}
</style>
