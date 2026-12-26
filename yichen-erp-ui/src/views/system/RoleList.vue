<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建角色</el-button>
    </div>

    <el-table :data="roles" v-loading="loading" border>
      <el-table-column prop="id" label="ID" width="220" />
      <el-table-column prop="name" label="角色名称" min-width="140" />
      <el-table-column prop="code" label="角色编码" min-width="140" />
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="160" />
      <el-table-column label="操作" width="220" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="primary" @click="openAssign(row)">分配权限</el-button>
          <el-button link type="danger" :disabled="String(row.id) === '1'" :loading="isBusy('delete:' + row.id)" @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, prev, pager, next"
      :total="total"
      :page-size="pageSize"
      :current-page="pageNum"
      @current-change="load"
    />

    <el-dialog v-model="formVisible" :title="form.id ? '编辑角色' : '新建角色'" width="480px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="角色名称" required>
          <el-input v-model="form.name" placeholder="如：仓库管理员" />
        </el-form-item>
        <el-form-item label="角色编码" required>
          <el-input v-model="form.code" :disabled="!!form.id" placeholder="如：WAREHOUSE" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="permVisible" :title="`分配权限 - ${current?.name || ''}`" width="520px">
      <el-tree
        ref="permTreeRef"
        :data="permTree"
        show-checkbox
        node-key="id"
        :props="{ label: 'name', children: 'children' }"
        default-expand-all
      />
      <template #footer>
        <el-button @click="permVisible = false">取消</el-button>
        <el-button type="primary" :loading="assigning" @click="savePermissions">保存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { ElTree } from 'element-plus'
import {
  listRoles, createRole, updateRole, deleteRole,
  getRolePermissionIds, assignRolePermissions, getPermissionTree,
  type Role, type PermissionNode
} from '@/api/role'
import { isBusy, rowLocked } from '@/utils/actionLock'

const roles = ref<Role[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)

const formVisible = ref(false)
const saving = ref(false)
const form = ref<Partial<Role>>({})

const permVisible = ref(false)
const assigning = ref(false)
const current = ref<Role | null>(null)
const permTree = ref<PermissionNode[]>([])
const permTreeRef = ref<InstanceType<typeof ElTree>>()

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listRoles(pageNum.value, pageSize) as any
    roles.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.value = { name: '', code: '', remark: '' }
  formVisible.value = true
}

function openEdit(row: Role) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.name || !form.value.code) {
    ElMessage.warning('角色名称和编码不能为空')
    return
  }
  saving.value = true
  try {
    if (form.value.id) {
      await updateRole(form.value.id, form.value)
    } else {
      await createRole(form.value as Role)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function handleDeleteRaw(row: Role) {
  await ElMessageBox.confirm(`确定删除角色「${row.name}」吗？`, '提示', { type: 'warning' })
  await deleteRole(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openAssign(row: Role) {
  current.value = row
  permVisible.value = true
  const [treeRes, idsRes] = await Promise.all([getPermissionTree(), getRolePermissionIds(row.id!)])
  permTree.value = treeRes as any
  await nextTickIfChecked(idsRes as unknown as number[])
}

async function nextTickIfChecked(ids: number[]) {
  // 等待树渲染完成后勾选
  setTimeout(() => {
    permTreeRef.value?.setCheckedKeys(ids.filter(id => id !== undefined))
  }, 100)
}

async function savePermissions() {
  if (assigning.value) return
  if (!current.value) return
  // 叶子全选时父节点也会包含在 getCheckedKeys + getHalfCheckedKeys 中
  const checked = permTreeRef.value?.getCheckedKeys() as number[]
  const half = permTreeRef.value?.getHalfCheckedKeys() as number[]
  assigning.value = true
  try {
    await assignRolePermissions(current.value.id!, [...(half || []), ...(checked || [])])
    ElMessage.success('权限已保存')
    permVisible.value = false
  } finally {
    assigning.value = false
  }
}

onMounted(() => load())
</script>

<style scoped>
</style>
