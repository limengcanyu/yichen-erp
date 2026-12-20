<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.keyword"
        placeholder="搜索规则名..."
        clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="filters.bizType" placeholder="全部单据类型" clearable style="width: 180px; margin-right: 12px" @change="load(1)">
        <el-option v-for="t in options.bizTypes" :key="t.value" :label="t.label" :value="t.value" />
      </el-select>
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="启用" value="ENABLED" />
        <el-option label="停用" value="DISABLED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('sys:approval')" type="primary" style="margin-left: auto" @click="openCreate">
        新建审批规则
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="name" label="规则名" min-width="200" show-overflow-tooltip />
      <el-table-column label="单据类型" width="150">
        <template #default="{ row }">{{ typeLabel(row.bizType) }}</template>
      </el-table-column>
      <el-table-column label="来源" width="120">
        <template #default="{ row }">{{ sourceLabel(row.source) }}</template>
      </el-table-column>
      <el-table-column label="金额区间" width="200" align="right">
        <template #default="{ row }">
          <span class="muted">{{ amountRange(row) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="priority" label="优先级" width="90" align="center" />
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small" effect="light">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      <el-table-column label="操作" width="200" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>还没有审批规则：没配规则的单据提交后直接等人工点「审核」，配了规则才走逐级审批</span>
      </template>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :page-sizes="[10, 20, 50, 100]"
      :page-size="pageSize"
      :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" width="760px" top="6vh" :close-on-click-modal="false">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ form.id ? '编辑审批规则' : '新建审批规则' }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">适用范围</div>
        <el-form :model="form" label-width="96px">
          <el-form-item label="规则名" required>
            <el-input v-model="form.name" maxlength="64" placeholder="如：采购订单 ≥5 万两级审批" />
          </el-form-item>
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="单据类型" required>
                <el-select v-model="form.bizType" placeholder="选择单据类型" style="width: 100%">
                  <el-option v-for="t in options.bizTypes" :key="t.value" :label="t.label" :value="t.value" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="单据来源" required>
                <el-select v-model="form.source" placeholder="选择来源" style="width: 100%">
                  <el-option v-for="s in options.sources" :key="s.value" :label="s.label" :value="s.value" />
                </el-select>
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="18">
            <el-col :span="8">
              <el-form-item label="金额下限">
                <el-input-number v-model="form.minAmount" :min="0" :precision="2" :controls="false" style="width: 100%" placeholder="0" />
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="金额上限">
                <el-input-number
                  v-model="form.maxAmount"
                  :min="0"
                  :precision="2"
                  :controls="false"
                  style="width: 100%"
                  placeholder="留空=无上限"
                />
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="优先级">
                <el-input-number v-model="form.priority" :min="1" :precision="0" :controls="false" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <div class="hint">
            区间左闭右开；<b>数字小的优先级更高</b>，多条规则同时命中时取优先级最高的那条。
            金额为 0 的单据（如状态转移）只能命中下限 0、上限留空的规则。
          </div>
          <el-form-item label="状态">
            <el-switch v-model="form.status" active-value="ENABLED" inactive-value="DISABLED" active-text="启用" inactive-text="停用" />
          </el-form-item>
          <el-form-item label="备注">
            <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="200" placeholder="选填" />
          </el-form-item>
        </el-form>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          审批步骤 <span class="count">{{ form.steps.length }} 级</span>
        </div>
        <el-table :data="form.steps" border size="small">
          <el-table-column type="index" label="#" width="46" align="center" />
          <el-table-column label="步骤名" min-width="180">
            <template #default="{ row }">
              <el-input v-model="row.stepName" maxlength="32" placeholder="如：采购主管审批" />
            </template>
          </el-table-column>
          <el-table-column label="审批角色" min-width="220">
            <template #default="{ row }">
              <el-select v-model="row.roleId" placeholder="选择角色" filterable style="width: 100%">
                <el-option v-for="r in options.roles" :key="r.value" :label="r.label" :value="r.value" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="70" align="center">
            <template #default="{ $index }">
              <el-button link type="danger" :disabled="form.steps.length === 1" @click="form.steps.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <button type="button" class="doc-add" :disabled="form.steps.length >= 5" @click="addStep">
          <el-icon><Plus /></el-icon>
          添加一级（最多 5 级）
        </button>
        <div class="hint">
          每一步由<b>「该步骤角色内、且持有对应审核权限」的人或签</b>：任一人通过即进入下一步；提交人不能审批自己提交的单据。
        </div>
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="560px">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ detail?.name }}</span>
          <el-tag :type="detail?.status === 'ENABLED' ? 'success' : 'info'" size="small">
            {{ detail?.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </div>
      </template>
      <el-descriptions :column="1" border>
        <el-descriptions-item label="单据类型">{{ typeLabel(detail?.bizType) }}</el-descriptions-item>
        <el-descriptions-item label="来源">{{ sourceLabel(detail?.source) }}</el-descriptions-item>
        <el-descriptions-item label="金额区间">{{ detail ? amountRange(detail) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="优先级">{{ detail?.priority }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ detail?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>
      <div class="doc-section" style="margin-top: 18px">
        <div class="doc-section__title">审批步骤</div>
        <el-timeline>
          <el-timeline-item
            v-for="(s, i) in detail?.steps || []"
            :key="i"
            :type="i === 0 ? 'primary' : ''"
          >
            第 {{ s.stepNo }} 步 · {{ s.stepName }}
            <span class="muted">（{{ s.roleName || s.roleId }}）</span>
          </el-timeline-item>
        </el-timeline>
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import {
  createRule, deleteRule, getRule, listRules, ruleOptions, updateRule,
  type ApprovalRule, type ApprovalRuleStep, type RuleOptions
} from '@/api/workflow'
import { useListQuery } from '@/composables/useListQuery'

const userStore = useUserStore()
const hasPerm = (code: string) => userStore.hasPermission(code)

const records = ref<ApprovalRule[]>([])
const total = ref(0)
const loading = ref(false)
const { pageNum, pageSize, filters, changeSize, syncQuery, watchUrl } = useListQuery({
  filters: { keyword: 'string', bizType: 'string', status: 'string' }
})

const options = ref<RuleOptions>({ bizTypes: [], sources: [], roles: [] })

const typeLabel = (v?: string) => options.value.bizTypes.find(t => t.value === v)?.label || v || '-'
const sourceLabel = (v?: string) => options.value.sources.find(s => s.value === v)?.label || v || '-'

function amountRange(row: ApprovalRule) {
  const min = row.minAmount ?? 0
  const max = row.maxAmount
  return max === null || max === undefined
    ? `¥ ${fmt(min)} 以上`
    : `¥ ${fmt(min)} ~ ${fmt(max)}`
}
function fmt(v: number) {
  return Number(v).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

const formVisible = ref(false)
const saving = ref(false)
const form = ref<ApprovalRule & { steps: ApprovalRuleStep[] }>(emptyForm())

const detailVisible = ref(false)
const detail = ref<ApprovalRule | null>(null)

function emptyForm(): ApprovalRule & { steps: ApprovalRuleStep[] } {
  return {
    name: '', bizType: 'PURCHASE_ORDER', source: 'ALL',
    minAmount: 0, maxAmount: null, priority: 100, status: 'ENABLED', remark: '',
    steps: [{ stepName: '部门主管审批', roleId: undefined }]
  }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listRules({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: filters.keyword ? String(filters.keyword) : undefined,
      bizType: filters.bizType ? String(filters.bizType) : undefined,
      status: filters.status ? String(filters.status) : undefined
    })
    records.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  options.value = await ruleOptions()
}

function addStep() {
  if (form.value.steps.length >= 5) return
  form.value.steps.push({ stepName: `第 ${form.value.steps.length + 1} 级审批`, roleId: undefined })
}

function openCreate() {
  form.value = emptyForm()
  formVisible.value = true
}

async function openEdit(row: ApprovalRule) {
  const resp = await getRule(row.id!)
  form.value = {
    ...resp,
    minAmount: resp.minAmount === null || resp.minAmount === undefined ? 0 : Number(resp.minAmount),
    maxAmount: resp.maxAmount === null || resp.maxAmount === undefined ? null : Number(resp.maxAmount),
    steps: (resp.steps || []).map(s => ({ stepName: s.stepName, roleId: s.roleId, roleName: s.roleName }))
  }
  if (form.value.steps.length === 0) form.value.steps.push({ stepName: '部门主管审批', roleId: undefined })
  formVisible.value = true
}

async function openDetail(row: ApprovalRule) {
  detail.value = await getRule(row.id!)
  detailVisible.value = true
}

async function save() {
  if (saving.value) return
  const f = form.value
  if (!f.name?.trim()) { ElMessage.warning('请填写规则名'); return }
  if (!f.bizType) { ElMessage.warning('请选择单据类型'); return }
  if (!f.source) { ElMessage.warning('请选择单据来源'); return }
  if (f.steps.length === 0) { ElMessage.warning('至少需要一级审批步骤'); return }
  if (f.steps.some(s => !s.roleId)) { ElMessage.warning('每一级都要选择审批角色'); return }
  if (f.steps.some(s => !s.stepName?.trim())) { ElMessage.warning('每一级都要填写步骤名'); return }
  if (f.maxAmount !== null && f.maxAmount !== undefined && Number(f.maxAmount) <= Number(f.minAmount || 0)) {
    ElMessage.warning('金额上限必须大于下限（上限留空 = 无上限）')
    return
  }
  const body: ApprovalRule = {
    ...f,
    minAmount: f.minAmount ?? 0,
    maxAmount: f.maxAmount ?? null,
    steps: f.steps.map((s, i) => ({ stepNo: i + 1, stepName: s.stepName.trim(), roleId: s.roleId }))
  }
  saving.value = true
  try {
    if (body.id) {
      await updateRule(body.id, body)
    } else {
      await createRule(body)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function handleDelete(row: ApprovalRule) {
  await ElMessageBox.confirm(`确定删除规则「${row.name}」吗？删除后该范围内单据不再走审批。`, '提示', { type: 'warning' })
  await deleteRule(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}

onMounted(async () => {
  await Promise.all([load(pageNum.value), loadOptions()])
  watchUrl(() => load(pageNum.value))
})
</script>

<style scoped>
.toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; margin-bottom: 14px; }
.hint {
  margin: 6px 0 14px;
  padding: 8px 12px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color-lighter);
  border-radius: var(--el-border-radius-base);
}
.pager { margin-top: 16px; justify-content: flex-end; }
</style>
