<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate(null)">新建根组织</el-button>
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="hint">组织为树形结构：停用只影响展示，不会级联停用下级或用户</span>
    </div>

    <el-table
      :data="tree"
      v-loading="loading"
      border
      row-key="id"
      :tree-props="{ children: 'children' }"
      default-expand-all
    >
      <el-table-column prop="name" label="组织名称" min-width="220" />
      <el-table-column prop="code" label="编码" min-width="140">
        <template #default="{ row }">{{ row.code || '-' }}</template>
      </el-table-column>
      <el-table-column prop="sortNo" label="排序" width="80" />
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="160">
        <template #default="{ row }">{{ row.remark || '-' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="220" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openCreate(row)">新增下级</el-button>
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" :loading="isBusy('delete:' + row.id)" @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无组织，先新建一个根组织</span>
      </template>
    </el-table>

    <el-dialog v-model="formVisible" :title="form.id ? '编辑组织' : '新建组织'" width="520px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="上级组织">
          <el-tree-select
            v-model="form.parentId"
            :data="tree"
            :props="{ label: 'name', children: 'children', value: 'id' }"
            node-key="id"
            check-strictly
            clearable
            placeholder="不选则作为根组织"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="名称" required>
          <el-input v-model="form.name" placeholder="如：华东分公司" maxlength="128" />
        </el-form-item>
        <el-form-item label="编码">
          <el-input v-model="form.code" placeholder="如：YC-EAST（租户内唯一，可空）" maxlength="64" />
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sortNo" :min="0" :max="9999" controls-position="right" />
          <span class="hint">同级升序排列</span>
        </el-form-item>
        <el-form-item label="状态">
          <el-radio-group v-model="form.status">
            <el-radio value="ENABLED">启用</el-radio>
            <el-radio value="DISABLED">停用</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="500" />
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
import { treeOrgs, createOrg, updateOrg, deleteOrg, type OrgNode } from '@/api/org'
import { isBusy, rowLocked } from '@/utils/actionLock'
import TableSkeleton from '@/components/TableSkeleton.vue'

const tree = ref<OrgNode[]>([])
const loading = ref(false)

const formVisible = ref(false)
const saving = ref(false)
const form = ref<Partial<OrgNode>>({})

async function load() {
  loading.value = true
  try {
    tree.value = (await treeOrgs()) as unknown as OrgNode[]
  } finally {
    loading.value = false
  }
}

function openCreate(parent: OrgNode | null) {
  form.value = {
    parentId: parent?.id ?? null,
    name: '',
    code: '',
    sortNo: 0,
    status: 'ENABLED',
    remark: ''
  }
  formVisible.value = true
}

function openEdit(row: OrgNode) {
  form.value = {
    id: row.id,
    parentId: row.parentId ?? null,
    name: row.name,
    code: row.code ?? '',
    sortNo: row.sortNo ?? 0,
    status: row.status ?? 'ENABLED',
    remark: row.remark ?? ''
  }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  const name = (form.value.name || '').trim()
  if (!name) {
    ElMessage.warning('组织名称不能为空')
    return
  }
  const payload: Partial<OrgNode> = {
    parentId: form.value.parentId ?? null,
    name,
    code: (form.value.code || '').trim() || null,
    sortNo: form.value.sortNo ?? 0,
    status: form.value.status || 'ENABLED',
    remark: form.value.remark ?? ''
  }
  saving.value = true
  try {
    if (form.value.id) {
      await updateOrg(form.value.id, payload)
    } else {
      await createOrg(payload)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load()
  } catch {
    // 请求拦截器已提示错误，这里只需吞掉 rejection，避免 unhandledrejection
  } finally {
    saving.value = false
  }
}

async function handleDeleteRaw(row: OrgNode) {
  await ElMessageBox.confirm(`确定删除组织「${row.name}」吗？`, '提示', { type: 'warning' })
  try {
    await deleteOrg(row.id)
  } catch {
    // 拦截器已提示（如：存在下级 / 仍有用户），不再向上抛
    return
  }
  ElMessage.success('删除成功')
  await load()
}

const handleDelete = rowLocked<OrgNode>('delete', handleDeleteRaw)

onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
