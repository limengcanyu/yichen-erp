<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword"
        placeholder="搜索客户 / 物料 / 备注..."
        clearable
        style="width: 260px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="启用" value="ENABLED" />
        <el-option label="停用" value="DISABLED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('sales:price')" type="primary" :icon="Plus" style="margin-left: auto" @click="openCreate">
        新增协议
      </el-button>
    </div>

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px">
      <template #title>
        数量阶梯<b>只存下界</b>：本档从「档位」起、到下一档为止；要写「1–99 是 10 元、100 以上 9 元」就录两条（档位 1 / 100）。
        同一客户同一物料的同一档位只允许一条，<b>停用的行仍占着这个档位</b>（要替换请改这一行）。
      </template>
    </el-alert>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column label="客户" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.customerName || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="物料" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="row.materialCode">{{ row.materialCode }} - {{ row.materialName }}</span>
          <span v-else class="muted">{{ row.materialId }}</span>
        </template>
      </el-table-column>
      <el-table-column label="档位（数量下界）" width="140" align="right">
        <template #default="{ row }">≥ {{ num(row.minQty) }}</template>
      </el-table-column>
      <el-table-column label="协议单价" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.price) }}</template>
      </el-table-column>
      <el-table-column label="生效区间" width="200">
        <template #default="{ row }">
          <span>{{ row.validFrom || '不限' }} ~ {{ row.validTo || '不限' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="86" align="center">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small" effect="plain">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      <el-table-column label="操作" width="180" align="center" fixed="right">
        <template #default="{ row }">
          <template v-if="hasPerm('sales:price')">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link :type="row.status === 'ENABLED' ? 'warning' : 'success'" @click="toggle(row)">
              {{ row.status === 'ENABLED' ? '停用' : '启用' }}
            </el-button>
            <el-button link type="danger" @click="remove(row)">删除</el-button>
          </template>
          <span v-else class="muted">只读</span>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      v-model:current-page="pageNum"
      :page-size="pageSize"
      :total="total"
      layout="total, prev, pager, next"
      style="margin-top: 12px; justify-content: flex-end"
      @current-change="load"
    />

    <el-dialog v-model="formVisible" :title="form.id ? '编辑客户价格协议' : '新增客户价格协议'" width="640px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="客户" required>
          <el-select v-model="form.customerId" placeholder="选择客户" filterable style="width: 100%">
            <el-option v-for="c in customers" :key="c.id" :label="customerLabel(c)" :value="c.id!" />
          </el-select>
          <!-- M139：选中不可发货的客户先告知，别让用户填完整张协议才撞 30009 / 30010 -->
          <div v-if="deliveryBlockWarning" class="admission-warn">{{ deliveryBlockWarning }}</div>
        </el-form-item>
        <el-form-item label="物料" required>
          <el-select v-model="form.materialId" placeholder="选择物料" filterable style="width: 100%">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="档位（下界）" required>
          <el-input-number v-model="form.minQty" :min="0.0001" :precision="4" :controls="false" style="width: 180px" />
          <span class="hint">本档从该数量起，到下一档为止</span>
        </el-form-item>
        <el-form-item label="协议单价" required>
          <el-input-number v-model="form.price" :min="0" :precision="4" :controls="false" style="width: 180px" />
        </el-form-item>
        <el-form-item label="生效区间">
          <el-date-picker v-model="form.validFrom" type="date" value-format="YYYY-MM-DD" placeholder="不限起点" style="width: 180px" />
          <span style="margin: 0 8px">~</span>
          <el-date-picker v-model="form.validTo" type="date" value-format="YYYY-MM-DD" placeholder="不限终点" style="width: 180px" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="500" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { customerApi, materialApi, type BaseData } from '@/api/base'
import {
  listPriceAgreements, savePriceAgreement, setPriceAgreementStatus, deletePriceAgreement,
  type PriceAgreement
} from '@/api/sales'

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<PriceAgreement[]>([])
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
const loading = ref(false)
const saving = ref(false)
const keyword = ref('')
const status = ref<string | undefined>()
const pageNum = ref(1)
const pageSize = ref(20)
const total = ref(0)

const formVisible = ref(false)
const form = ref<Partial<PriceAgreement>>({})

function num(v: any) {
  return v == null ? '0' : String(Number(v))
}

async function load(page = pageNum.value) {
  pageNum.value = page
  loading.value = true
  try {
    const data = (await listPriceAgreements({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: keyword.value || undefined,
      status: status.value
    })) as any
    records.value = data.records || []
    total.value = Number(data.total || 0)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [cRes, mRes] = (await Promise.all([
    customerApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ])) as any[]
  customers.value = cRes.records || []
  materials.value = mRes.records || []
}

function openCreate() {
  form.value = { minQty: 1, price: undefined, validFrom: undefined, validTo: undefined, remark: '' }
  formVisible.value = true
}

function openEdit(row: PriceAgreement) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.customerId || !form.value.materialId) {
    ElMessage.warning('请选择客户与物料')
    return
  }
  saving.value = true
  try {
    await savePriceAgreement(form.value, form.value.id)
    ElMessage.success('保存成功')
    formVisible.value = false
    await load()
  } catch {
    /* 档位冲突等失败提示已由 request 拦截器统一给出；吞掉异常，弹窗保留供用户改 */
  } finally {
    saving.value = false
  }
}

async function toggle(row: PriceAgreement) {
  const next = row.status === 'ENABLED' ? 'DISABLED' : 'ENABLED'
  try {
    await setPriceAgreementStatus(row.id!, next)
    ElMessage.success(next === 'ENABLED' ? '已启用' : '已停用（该档位仍被占用）')
    await load()
  } catch { /* 提示已由 request 拦截器给出 */ }
}

async function remove(row: PriceAgreement) {
  try {
    await ElMessageBox.confirm(
      `删除后该客户该物料在档位 ≥ ${num(row.minQty)} 的协议价不再生效，历史单据金额不受影响。确定删除？`,
      '删除客户价格协议', { type: 'warning' })
    await deletePriceAgreement(row.id!)
    ElMessage.success('已删除')
    await load()
  } catch { /* 取消或失败，提示已由拦截器给出 */ }
}

onMounted(async () => {
  await loadOptions()
  await load(1)
})
</script>

<style scoped>
/* 选中不可发货客户时的一行提示（M139）：行内小字，不把表单项撑高 */
.admission-warn {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.3;
  color: var(--el-color-danger);
}

.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}
.hint {
  margin-left: 10px;
  font-size: 12px;
  color: #909399;
}
.muted {
  color: #909399;
}
</style>
