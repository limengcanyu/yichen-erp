<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="query.username"
        placeholder="操作人"
        clearable
        style="width: 150px"
        @keyup.enter="search"
        @clear="search"
      />
      <el-select v-model="query.module" placeholder="全部模块" clearable style="width: 130px" @change="search">
        <el-option v-for="m in MODULES" :key="m" :label="m" :value="m" />
      </el-select>
      <el-select v-model="query.success" placeholder="全部结果" clearable style="width: 120px" @change="search">
        <el-option label="成功" :value="true" />
        <el-option label="失败" :value="false" />
      </el-select>
      <el-input
        v-model="query.keyword"
        placeholder="接口路径 / 方法 / 错误信息"
        clearable
        style="width: 230px"
        @keyup.enter="search"
        @clear="search"
      />
      <el-date-picker
        v-model="range"
        type="datetimerange"
        range-separator="至"
        start-placeholder="开始时间"
        end-placeholder="结束时间"
        value-format="YYYY-MM-DDTHH:mm:ss"
        style="width: 340px"
        @change="search"
      />
      <el-button type="primary" @click="search">查询</el-button>
      <el-button @click="resetQuery">重置</el-button>
      <span class="count">共 {{ total }} 条</span>
    </div>

    <el-table :data="logs" v-loading="loading" border row-key="id">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div class="detail">
            <div class="detail-row"><span class="label">处理器</span><span>{{ row.handler || '-' }}</span></div>
            <div class="detail-row"><span class="label">请求参数</span><code class="params">{{ row.requestParams || '无' }}</code></div>
            <div v-if="!row.success" class="detail-row">
              <span class="label">失败原因</span><span class="error">{{ row.errorMsg || '-' }}</span>
            </div>
            <div class="detail-row"><span class="label">客户端</span><span>{{ row.clientIp || '-' }} · {{ row.userAgent || '-' }}</span></div>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="createdTime" label="时间" width="170">
        <template #default="{ row }">{{ formatTime(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column label="操作人" width="130">
        <template #default="{ row }">{{ row.username || '-' }}</template>
      </el-table-column>
      <el-table-column prop="module" label="模块" width="100" />
      <el-table-column label="动作" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="ACTION_TAG[row.action] || 'info'">{{ ACTION_TEXT[row.action] || row.action }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="接口" min-width="300" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="method">{{ row.httpMethod }}</span>
          <span class="uri">{{ row.uri }}</span>
        </template>
      </el-table-column>
      <el-table-column label="结果" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="row.success ? 'success' : 'danger'">
            {{ row.success ? '成功' : `失败 ${row.resultCode ?? ''}` }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="耗时" width="90" align="right">
        <template #default="{ row }">{{ row.durationMs != null ? row.durationMs + ' ms' : '-' }}</template>
      </el-table-column>
      <el-table-column prop="clientIp" label="IP" width="130">
        <template #default="{ row }">{{ row.clientIp || '-' }}</template>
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
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { listOperLogs, type OperLogItem } from '@/api/operLog'
import TableSkeleton from '@/components/TableSkeleton.vue'

const MODULES = ['system', 'base', 'purchase', 'sales', 'inventory', 'finance', 'report', 'open']
const ACTION_TEXT: Record<string, string> = { CREATE: '新增', UPDATE: '修改', DELETE: '删除', PATCH: '变更' }
const ACTION_TAG: Record<string, string> = { CREATE: 'success', UPDATE: 'primary', DELETE: 'danger', PATCH: 'warning' }

const logs = ref<OperLogItem[]>([])
const total = ref(0)
const loading = ref(false)
const pageSize = 20
const pageNum = ref(1)
const range = ref<[string, string] | null>(null)

const query = reactive<{ username: string; module: string; success: boolean | ''; keyword: string }>({
  username: '',
  module: '',
  success: '',
  keyword: ''
})

onMounted(() => load())

watch(range, () => search())

function search() {
  load(1)
}

function resetQuery() {
  query.username = ''
  query.module = ''
  query.success = ''
  query.keyword = ''
  range.value = null
  load(1)
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listOperLogs({
      pageNum: pageNum.value,
      pageSize,
      username: query.username.trim() || undefined,
      module: query.module || undefined,
      success: query.success === '' ? undefined : query.success,
      keyword: query.keyword.trim() || undefined,
      startTime: range.value?.[0],
      endTime: range.value?.[1]
    })
    logs.value = data.records
    total.value = Number(data.total)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    loading.value = false
  }
}

function formatTime(value?: string) {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}
</script>

<style scoped>
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin-bottom: 14px;
}
.count {
  margin-left: auto;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.pager {
  margin-top: 14px;
  justify-content: flex-end;
}
.method {
  display: inline-block;
  min-width: 54px;
  margin-right: 8px;
  padding: 0 6px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  font-size: 12px;
  text-align: center;
}
.uri {
  font-family: var(--el-font-family);
  color: var(--el-text-color-primary);
}
.detail {
  padding: 6px 16px;
  font-size: 13px;
}
.detail-row {
  display: flex;
  gap: 12px;
  margin-bottom: 6px;
  line-height: 1.6;
}
.detail-row .label {
  flex: none;
  width: 70px;
  color: var(--el-text-color-secondary);
}
.params {
  white-space: pre-wrap;
  word-break: break-all;
}
.error {
  color: var(--el-color-danger);
}
</style>
