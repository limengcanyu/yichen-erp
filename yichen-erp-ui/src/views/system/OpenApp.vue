<template>
  <div>
    <el-card class="intro">
      <div class="intro-title">开放平台应用</div>
      <div class="intro-desc">
        供 MES / WMS 等外部系统以 HMAC-SHA256 签名调用同步接口（只读 + 库存写）。请求需携带
        <code>X-App-Key</code>、<code>X-Timestamp</code>、<code>X-Nonce</code>、<code>X-Signature</code>，
        时间窗 ±5 分钟，nonce 10 分钟内不可重复。写接口须授予「库存写操作」范围，并在请求体带
        <code>idempotencyKey</code> 保证重试不重复入库/出库。
      </div>
    </el-card>

    <el-card>
      <div class="toolbar">
        <span class="count">共 {{ apps.length }} 个应用</span>
        <el-button v-if="hasPerm('openapi:app:manage')" type="primary" @click="openCreate">创建应用</el-button>
      </div>

      <el-table :data="apps" v-loading="loading" border>
        <el-table-column prop="name" label="应用名称" min-width="150" />
        <el-table-column prop="appKey" label="AppKey" min-width="250">
          <template #default="{ row }">
            <span class="mono">{{ row.appKey }}</span>
            <el-button link type="primary" size="small" @click="copy(row.appKey)">复制</el-button>
          </template>
        </el-table-column>
        <el-table-column label="访问范围" min-width="240">
          <template #default="{ row }">
            <el-tag v-for="scope in row.scopes" :key="scope" size="small" class="scope-tag">
              {{ scopeLabel(scope) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
              {{ row.status === 'ENABLED' ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lastAccessTime" label="最近调用" width="180">
          <template #default="{ row }">{{ formatTime(row.lastAccessTime) }}</template>
        </el-table-column>
        <el-table-column prop="remark" label="备注" min-width="140" />
        <el-table-column label="操作" width="220" fixed="right">
          <template #default="{ row }">
            <el-button v-if="hasPerm('openapi:app:reset')" link type="primary" :loading="isBusy('app-reset:' + row.id)" @click="resetSecret(row)">重置密钥</el-button>
            <el-button v-if="hasPerm('openapi:app:manage')" link
              :type="row.status === 'ENABLED' ? 'danger' : 'success'" :loading="isBusy('app-toggle:' + row.id)" @click="toggle(row)">
              {{ row.status === 'ENABLED' ? '停用' : '启用' }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <TableSkeleton v-if="loading" />
          <span v-else>暂无数据</span>
        </template>
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" title="创建开放平台应用" width="560px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="应用名称" required>
          <el-input v-model="form.name" maxlength="100" placeholder="例如：MES 生产系统" />
        </el-form-item>
        <el-form-item label="访问范围" required>
          <el-checkbox-group v-model="form.scopes" class="scope-group">
            <el-checkbox v-for="scope in OPEN_SCOPES" :key="scope.value" :value="scope.value">
              {{ scope.label }}（{{ scope.value }}）
              <span class="scope-desc">{{ scope.desc }}</span>
            </el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="用途、负责人等" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveCreate">创建并生成密钥</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="secretVisible" title="应用密钥（仅显示一次）" width="620px" :close-on-click-modal="false">
      <el-alert type="warning" :closable="false" show-icon
        title="请立即复制并妥善保存 AppSecret。关闭后无法再次查看，只能重置密钥。" />
      <el-descriptions :column="1" border class="secret-info">
        <el-descriptions-item label="应用名称">{{ secret?.name }}</el-descriptions-item>
        <el-descriptions-item label="AppKey">
          <span class="mono">{{ secret?.appKey }}</span>
          <el-button link type="primary" size="small" @click="copy(secret?.appKey || '')">复制</el-button>
        </el-descriptions-item>
        <el-descriptions-item label="AppSecret">
          <span class="mono secret">{{ secret?.appSecret }}</span>
          <el-button link type="primary" size="small" @click="copy(secret?.appSecret || '')">复制</el-button>
        </el-descriptions-item>
        <el-descriptions-item label="访问范围">
          <el-tag v-for="scope in secret?.scopes" :key="scope" size="small" class="scope-tag">{{ scope }}</el-tag>
        </el-descriptions-item>
      </el-descriptions>
      <div class="sign-hint">
        签名串：<code>METHOD\nPATH\nCANONICAL_QUERY\nTIMESTAMP\nNONCE\nSHA256(BODY)</code>，
        HMAC-SHA256(secret, stringToSign) 后转小写十六进制。
      </div>
      <template #footer>
        <el-button type="primary" @click="secretVisible = false">我已保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import {
  listOpenApps, createOpenApp, resetOpenAppSecret, enableOpenApp, disableOpenApp,
  OPEN_SCOPES, type OpenApp, type OpenAppSecret
} from '@/api/openapi'
import { isBusy, rowLocked } from '@/utils/actionLock'

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const apps = ref<OpenApp[]>([])
const loading = ref(false)
const saving = ref(false)
const createVisible = ref(false)
const secretVisible = ref(false)
const secret = ref<OpenAppSecret | null>(null)
const form = ref<{ name: string; scopes: string[]; remark?: string }>({ name: '', scopes: [] })

function scopeLabel(scope: string) {
  return OPEN_SCOPES.find(s => s.value === scope)?.label || scope
}

function formatTime(value?: string) {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}

async function copy(value: string) {
  if (!value) return
  await navigator.clipboard.writeText(value)
  ElMessage.success('已复制')
}

async function load() {
  loading.value = true
  try { apps.value = await listOpenApps() as any as OpenApp[] } finally { loading.value = false }
}

function openCreate() {
  form.value = { name: '', scopes: [] }
  createVisible.value = true
}

async function saveCreate() {
  if (saving.value) return
  if (!form.value.name.trim()) { ElMessage.warning('请输入应用名称'); return }
  if (!form.value.scopes.length) { ElMessage.warning('至少选择一个访问范围'); return }
  saving.value = true
  try {
    secret.value = await createOpenApp({ ...form.value, name: form.value.name.trim() }) as any as OpenAppSecret
    createVisible.value = false
    secretVisible.value = true
    await load()
  } finally { saving.value = false }
}

async function resetSecretRaw(row: OpenApp) {
  try {
    await ElMessageBox.confirm(`重置后 ${row.name} 的旧密钥立即失效，确认继续？`, '重置应用密钥', { type: 'warning' })
  } catch { return }
  secret.value = await resetOpenAppSecret(row.id!) as any as OpenAppSecret
  secretVisible.value = true
}

const resetSecret = rowLocked<any>('app-reset', resetSecretRaw)

async function toggleRaw(row: OpenApp) {
  const enabled = row.status === 'ENABLED'
  try {
    await ElMessageBox.confirm(`确认${enabled ? '停用' : '启用'}应用 ${row.name}？`, '应用状态', { type: 'warning' })
  } catch { return }
  if (enabled) await disableOpenApp(row.id!)
  else await enableOpenApp(row.id!)
  ElMessage.success(`已${enabled ? '停用' : '启用'}`)
  await load()
}

const toggle = rowLocked<any>('app-toggle', toggleRaw)

onMounted(load)
</script>

<style scoped>
.intro { margin-bottom: 16px; }
.intro-title { font-size: 16px; font-weight: 600; margin-bottom: 8px; }
.intro-desc { color: #606266; line-height: 1.8; font-size: 13px; }
code { background: #f5f7fa; padding: 2px 6px; border-radius: 4px; color: #c7254e; }
.count { color: #909399; font-size: 13px; }
.mono { font-family: Menlo, Monaco, Consolas, monospace; font-size: 12px; }
.secret { color: #f56c6c; font-weight: 600; word-break: break-all; }
.scope-tag { margin-right: 6px; }
.scope-group { display: flex; flex-direction: column; align-items: flex-start; gap: 4px; }
.scope-desc { color: #909399; font-size: 12px; margin-left: 4px; }
.secret-info { margin-top: 16px; }
.sign-hint { margin-top: 16px; color: #606266; font-size: 12px; line-height: 1.8; }
</style>
