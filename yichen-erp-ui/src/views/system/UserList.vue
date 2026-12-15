<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="query.keyword"
        placeholder="用户名 / 姓名 / 手机号"
        clearable
        style="width: 240px"
        @keyup.enter="search"
        @clear="search"
      />
      <el-select v-model="query.status" placeholder="全部状态" clearable style="width: 130px" @change="search">
        <el-option label="启用" value="ENABLED" />
        <el-option label="停用" value="DISABLED" />
      </el-select>
      <el-button type="primary" @click="search">查询</el-button>
      <el-button @click="resetQuery">重置</el-button>
      <span class="count">共 {{ total }} 个用户</span>
      <el-button type="primary" @click="openCreate">新建用户</el-button>
    </div>

    <el-table :data="users" v-loading="loading" border>
      <el-table-column prop="username" label="用户名" min-width="120" />
      <el-table-column prop="realName" label="姓名" min-width="110">
        <template #default="{ row }">{{ row.realName || '-' }}</template>
      </el-table-column>
      <el-table-column prop="mobile" label="手机号" width="130">
        <template #default="{ row }">{{ row.mobile || '-' }}</template>
      </el-table-column>
      <el-table-column prop="email" label="邮箱" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">{{ row.email || '-' }}</template>
      </el-table-column>
      <el-table-column label="角色" min-width="170">
        <template #default="{ row }">
          <template v-if="row.roleNames && row.roleNames.length">
            <el-tag v-for="name in row.roleNames" :key="name" size="small" class="role-tag">{{ name }}</el-tag>
          </template>
          <span v-else class="muted">未分配</span>
        </template>
      </el-table-column>
      <el-table-column label="所属组织" min-width="130">
        <template #default="{ row }">{{ orgNameOf(row) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="90">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="createdTime" label="创建时间" width="170">
        <template #default="{ row }">{{ formatTime(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      <el-table-column label="操作" width="270" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="primary" @click="openResetPwd(row)">重置密码</el-button>
          <el-button
            link
            :type="row.status === 'ENABLED' ? 'danger' : 'success'"
            :disabled="isProtected(row)"
            :loading="isBusy('user-status:' + row.id)"
            @click="handleToggle(row)"
          >
            {{ row.status === 'ENABLED' ? '停用' : '启用' }}
          </el-button>
          <el-button
            link
            type="danger"
            :disabled="isProtected(row)"
            :loading="isBusy('user-del:' + row.id)"
            @click="handleDelete(row)"
          >
            删除
          </el-button>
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

    <!-- 新建 / 编辑用户 -->
    <el-dialog v-model="formVisible" :title="form.id ? '编辑用户' : '新建用户'" width="520px">
      <el-form ref="formRef" :model="form" :rules="formRules" label-width="90px">
        <el-form-item label="用户名" prop="username">
          <el-input v-model="form.username" :disabled="!!form.id" maxlength="64" placeholder="登录账号，如 zhangsan" />
        </el-form-item>
        <el-form-item label="姓名" prop="realName">
          <el-input v-model="form.realName" maxlength="64" placeholder="真实姓名" />
        </el-form-item>
        <el-form-item label="手机号" prop="mobile">
          <el-input v-model="form.mobile" maxlength="20" placeholder="选填" />
        </el-form-item>
        <el-form-item label="邮箱" prop="email">
          <el-input v-model="form.email" maxlength="128" placeholder="选填" />
        </el-form-item>
        <el-form-item v-if="!form.id" label="初始密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            autocomplete="new-password"
            placeholder="8-64 位，需含字母和数字"
          />
        </el-form-item>
        <el-form-item label="角色" prop="roleIds">
          <el-select v-model="form.roleIds" multiple placeholder="选择角色（可留空）" style="width: 100%">
            <el-option v-for="r in roleOptions" :key="r.value" :label="r.label" :value="r.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="所属组织" prop="orgId">
          <el-select v-model="form.orgId" placeholder="选择组织（可留空）" clearable filterable style="width: 100%">
            <el-option v-for="o in orgOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注" prop="remark">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="500" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 重置密码 -->
    <el-dialog v-model="pwdVisible" :title="`重置密码 - ${pwdTarget?.username || ''}`" width="460px">
      <el-form ref="pwdFormRef" :model="pwdForm" :rules="pwdRules" label-width="90px">
        <el-form-item label="新密码" prop="newPassword">
          <el-input
            v-model="pwdForm.newPassword"
            type="password"
            show-password
            autocomplete="new-password"
            placeholder="8-64 位，需含字母和数字"
          />
        </el-form-item>
        <el-form-item label="确认密码" prop="confirmPassword">
          <el-input
            v-model="pwdForm.confirmPassword"
            type="password"
            show-password
            autocomplete="new-password"
            placeholder="再次输入新密码"
            @keyup.enter="submitPwd"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="pwdVisible = false">取消</el-button>
        <el-button type="primary" :loading="resetting" @click="submitPwd">确认重置</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import {
  listUsers, createUser, updateUser, resetUserPassword, updateUserStatus, deleteUser,
  type UserItem
} from '@/api/user'
import { listAllRoles, type Role } from '@/api/role'
import { allOrgs, type OrgNode } from '@/api/org'
import { useUserStore } from '@/store/user'
import { isBusy, rowLocked } from '@/utils/actionLock'

const userStore = useUserStore()

const users = ref<UserItem[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)
const query = reactive({ keyword: '', status: '' })

const roleOptions = ref<{ value: string; label: string }[]>([])
const orgOptions = ref<{ value: string; label: string }[]>([])
const orgNameMap = ref<Record<string, string>>({})

const formVisible = ref(false)
const saving = ref(false)
const formRef = ref<FormInstance>()
const form = ref<{
  id?: string
  username: string
  realName: string
  mobile: string
  email: string
  password: string
  remark: string
  roleIds: string[]
  orgId: string | null
}>({ username: '', realName: '', mobile: '', email: '', password: '', remark: '', roleIds: [], orgId: null })

const pwdVisible = ref(false)
const resetting = ref(false)
const pwdFormRef = ref<FormInstance>()
const pwdTarget = ref<UserItem | null>(null)
const pwdForm = ref({ newPassword: '', confirmPassword: '' })

function strongEnough(pwd: string) {
  return pwd.length >= 8 && pwd.length <= 64 && /[A-Za-z]/.test(pwd) && /\d/.test(pwd)
}

const formRules: FormRules = {
  username: [
    { required: true, message: '请输入用户名', trigger: 'blur' },
    { max: 64, message: '用户名不能超过 64 位', trigger: 'blur' }
  ],
  password: [
    { required: true, message: '请输入初始密码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (!value || strongEnough(value)) callback()
        else callback(new Error('密码需 8-64 位，且同时包含字母和数字'))
      },
      trigger: 'blur'
    }
  ],
  email: [{ type: 'email', message: '邮箱格式不正确', trigger: 'blur' }],
  mobile: [{ max: 20, message: '手机号不能超过 20 位', trigger: 'blur' }]
}

const pwdRules: FormRules = {
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (!value || strongEnough(value)) callback()
        else callback(new Error('密码需 8-64 位，且同时包含字母和数字'))
      },
      trigger: 'blur'
    }
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (value !== pwdForm.value.newPassword) callback(new Error('两次输入的密码不一致'))
        else callback()
      },
      trigger: 'blur'
    }
  ]
}

function formatTime(value?: string) {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}

function isSelf(row: UserItem) {
  return !!userStore.userId && String(row.id) === String(userStore.userId)
}

function isProtected(row: UserItem) {
  return row.username === 'admin' || isSelf(row)
}

async function load(page = 1) {
  if (!orgOptions.value.length) loadOrgs()
  pageNum.value = page
  loading.value = true
  try {
    const data = await listUsers({
      pageNum: pageNum.value,
      pageSize,
      keyword: query.keyword.trim() || undefined,
      status: query.status || undefined
    }) as any
    users.value = data.records
    total.value = Number(data.total)
  } catch {
    users.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

function search() {
  load(1)
}

function resetQuery() {
  query.keyword = ''
  query.status = ''
  load(1)
}

async function loadRoles() {
  if (roleOptions.value.length) return
  try {
    const roles = await listAllRoles() as any as Role[]
    roleOptions.value = (roles || []).map(r => ({ value: String(r.id), label: r.name }))
  } catch {
    // 拦截器已提示
  }
}

async function loadOrgs() {
  if (orgOptions.value.length) return
  try {
    const list = await allOrgs() as unknown as OrgNode[]
    orgOptions.value = (list || []).map(o => ({ value: String(o.id), label: o.name }))
    const map: Record<string, string> = {}
    ;(list || []).forEach(o => { map[String(o.id)] = o.name })
    orgNameMap.value = map
  } catch {
    // 拦截器已提示
  }
}

function orgNameOf(row: UserItem) {
  if (!row.orgId) return '-'
  return orgNameMap.value[String(row.orgId)] || '-'
}

function openCreate() {
  form.value = { username: '', realName: '', mobile: '', email: '', password: '', remark: '', roleIds: [], orgId: null }
  formVisible.value = true
  loadRoles()
  loadOrgs()
  nextTick(() => formRef.value?.clearValidate())
}

function openEdit(row: UserItem) {
  form.value = {
    id: String(row.id),
    username: row.username,
    realName: row.realName || '',
    mobile: row.mobile || '',
    email: row.email || '',
    password: '',
    remark: row.remark || '',
    roleIds: (row.roleIds || []).map(String),
    orgId: row.orgId ? String(row.orgId) : null
  }
  formVisible.value = true
  loadRoles()
  loadOrgs()
  nextTick(() => formRef.value?.clearValidate())
}

async function save() {
  if (saving.value) return
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  saving.value = true
  try {
    if (form.value.id) {
      await updateUser(form.value.id, {
        realName: form.value.realName,
        mobile: form.value.mobile,
        email: form.value.email,
        orgId: form.value.orgId || null,
        remark: form.value.remark,
        roleIds: form.value.roleIds
      })
      ElMessage.success('保存成功')
    } else {
      await createUser({
        username: form.value.username.trim(),
        password: form.value.password,
        realName: form.value.realName,
        mobile: form.value.mobile,
        email: form.value.email,
        orgId: form.value.orgId || null,
        remark: form.value.remark,
        roleIds: form.value.roleIds
      })
      ElMessage.success('用户已创建')
    }
    formVisible.value = false
    await load(pageNum.value)
  } catch {
    // 请求拦截器已提示错误
  } finally {
    saving.value = false
  }
}

async function deleteRaw(row: UserItem) {
  try {
    await ElMessageBox.confirm(`确定删除用户「${row.username}」吗？其角色关联将一并清除。`, '删除用户', { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteUser(String(row.id))
    ElMessage.success('删除成功')
    await load(pageNum.value)
  } catch {
    // 请求拦截器已提示错误
  }
}

const handleDelete = rowLocked<any>('user-del', deleteRaw)

async function toggleRaw(row: UserItem) {
  const enabled = row.status === 'ENABLED'
  try {
    await ElMessageBox.confirm(
      `确认${enabled ? '停用' : '启用'}用户「${row.username}」？${enabled ? '停用后该账号将无法登录。' : ''}`,
      '用户状态',
      { type: 'warning' }
    )
  } catch {
    return
  }
  try {
    await updateUserStatus(String(row.id), enabled ? 'DISABLED' : 'ENABLED')
    ElMessage.success(`已${enabled ? '停用' : '启用'}`)
    await load(pageNum.value)
  } catch {
    // 请求拦截器已提示错误
  }
}

const handleToggle = rowLocked<any>('user-status', toggleRaw)

function openResetPwd(row: UserItem) {
  pwdTarget.value = row
  pwdForm.value = { newPassword: '', confirmPassword: '' }
  pwdVisible.value = true
  nextTick(() => pwdFormRef.value?.clearValidate())
}

async function submitPwd() {
  if (resetting.value) return
  const valid = await pwdFormRef.value?.validate().catch(() => false)
  if (!valid) return
  if (!pwdTarget.value) return
  resetting.value = true
  try {
    await resetUserPassword(String(pwdTarget.value.id), pwdForm.value.newPassword)
    ElMessage.success('密码已重置')
    pwdVisible.value = false
  } catch {
    // 请求拦截器已提示错误
  } finally {
    resetting.value = false
  }
}

onMounted(() => {
  load()
  loadRoles()
})
</script>

<style scoped>
.role-tag { margin: 0 4px 4px 0; }
.muted { color: var(--ink-400); }
</style>
