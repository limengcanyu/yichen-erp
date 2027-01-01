<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword"
        placeholder="搜索供应商 / 物料 / 备注..."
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
      <el-button v-if="hasPerm('purchase:price')" type="primary" :icon="Plus" style="margin-left: auto" @click="openCreate">
        新增协议
      </el-button>
    </div>

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px">
      <template #title>
        同供应商同物料<b>同一时间只能有一条生效的价</b>：生效区间相交会被拒（首尾相接放行，写「明年涨价」就录两条）。
        采购下单按<b>单据日期</b>取价：协议价 ＞ 物料参考进价 ＞ 无；<b>停用的行仍占着这个位置</b>，要替换请改这一行。
      </template>
    </el-alert>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column label="供应商" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.supplierName || row.supplierId }}</template>
      </el-table-column>
      <el-table-column label="物料" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="row.materialCode">{{ row.materialCode }} - {{ row.materialName }}</span>
          <span v-else class="muted">{{ row.materialId }}</span>
        </template>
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
          <template v-if="hasPerm('purchase:price')">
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

    <el-dialog v-model="formVisible" :title="form.id ? '编辑供应商价格协议' : '新增供应商价格协议'" width="640px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="供应商" required>
          <el-select v-model="form.supplierId" placeholder="选择供应商" filterable style="width: 100%">
            <el-option v-for="s in suppliers" :key="s.id" :label="`${s.code} - ${s.name}`" :value="s.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="物料" required>
          <el-select v-model="form.materialId" placeholder="选择物料" filterable style="width: 100%">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="协议单价" required>
          <el-input-number v-model="form.price" :min="0" :precision="4" :controls="false" style="width: 180px" />
          <span class="hint">采购下单不填价时就用它</span>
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
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { materialApi, supplierApi, type BaseData } from '@/api/base'
import {
  listSupplierPriceAgreements, saveSupplierPriceAgreement,
  setSupplierPriceAgreementStatus, deleteSupplierPriceAgreement,
  type SupplierPriceAgreement
} from '@/api/purchase'

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<SupplierPriceAgreement[]>([])
const suppliers = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const loading = ref(false)
const saving = ref(false)
const keyword = ref('')
const status = ref<string | undefined>()
const pageNum = ref(1)
const pageSize = ref(20)
const total = ref(0)

const formVisible = ref(false)
const form = ref<Partial<SupplierPriceAgreement>>({})

async function load(page = pageNum.value) {
  pageNum.value = page
  loading.value = true
  try {
    const data = (await listSupplierPriceAgreements({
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
  const [sRes, mRes] = (await Promise.all([
    supplierApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ])) as any[]
  suppliers.value = sRes.records || []
  materials.value = mRes.records || []
}

function openCreate() {
  form.value = { price: undefined, validFrom: undefined, validTo: undefined, remark: '' }
  formVisible.value = true
}

function openEdit(row: SupplierPriceAgreement) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.supplierId || !form.value.materialId) {
    ElMessage.warning('请选择供应商与物料')
    return
  }
  if (form.value.price == null) {
    ElMessage.warning('请填写协议单价')
    return
  }
  saving.value = true
  try {
    await saveSupplierPriceAgreement(form.value, form.value.id)
    ElMessage.success('保存成功')
    formVisible.value = false
    await load()
  } catch {
    /* 区间相交等失败提示已由 request 拦截器统一给出；吞掉异常，弹窗保留供用户改 */
  } finally {
    saving.value = false
  }
}

async function toggle(row: SupplierPriceAgreement) {
  const next = row.status === 'ENABLED' ? 'DISABLED' : 'ENABLED'
  try {
    await setSupplierPriceAgreementStatus(row.id!, next)
    ElMessage.success(next === 'ENABLED' ? '已启用' : '已停用（这个位置仍被占用）')
    await load()
  } catch { /* 提示已由 request 拦截器给出 */ }
}

async function remove(row: SupplierPriceAgreement) {
  try {
    await ElMessageBox.confirm(
      `删除后该供应商该物料的协议价不再生效，历史单据金额不受影响。确定删除？`,
      '删除供应商价格协议', { type: 'warning' })
    await deleteSupplierPriceAgreement(row.id!)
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
.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}
.hint {
  margin-left: 10px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.muted {
  color: var(--el-text-color-secondary);
}
</style>
