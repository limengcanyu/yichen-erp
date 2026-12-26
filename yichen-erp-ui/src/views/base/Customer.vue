<template>
  <BaseList
    :api="customerApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    name="客户"
    import-perm="base:customer:import"
  />
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import BaseList from './BaseList.vue'
import { customerApi } from '@/api/base'
import { userOptions, type UserOption } from '@/api/user'

/**
 * 客户档案（M84 加「归属业务员」）。
 *
 * <p>归属业务员只是<b>新单默认带出值</b>：改它不会动任何已生成的应收
 * （应收有自己的一份快照）。列表显示灰色「未指定」而不是空白，一眼能看出哪些客户没人跟。
 */
const columns = [
  { prop: 'code', label: '客户编码', width: 140 },
  { prop: 'name', label: '客户名称', minWidth: 160 },
  { prop: 'contact', label: '联系人', width: 110 },
  { prop: 'phone', label: '电话', width: 140 },
  { prop: 'email', label: '邮箱', minWidth: 140 },
  {
    prop: 'salesmanName',
    label: '归属业务员',
    width: 120,
    formatter: (v: any) => (v ? String(v) : '未指定')
  },
  { prop: 'creditLimit', label: '信用额度', width: 120, price: true },
  // M47：额度用超时怎么处理（BLOCK 拒绝 / WARN 仅提醒）
  { prop: 'creditCheck', label: '超限处理', width: 110, formatter: (v: any) => (v === 'WARN' ? '仅提醒' : '直接拒绝') },
  // M47：最长逾期满 N 天直接拒绝下单与出库；0 = 不启用
  { prop: 'creditOverdueDays', label: '逾期阈值', width: 110, formatter: (v: any) => (Number(v) > 0 ? `${v} 天` : '不启用') },
  { prop: 'creditDays', label: '账期(天)', width: 100, formatter: (v: any) => (v === 0 ? '现结' : v) },
  { prop: 'address', label: '地址', minWidth: 160 }
]

const salesmen = ref<UserOption[]>([])

/**
 * 业务员下拉。
 * <p><b>value 必须是字符串</b>：雪花 id 有 19 位，超过 JS 安全整数（2^53），
 * `Number("2128696275250446337")` 会变成 ...300，传给后端就是一个不存在的人。
 * 后端 Long 字段能直接吃 JSON 字符串，所以全程按字符串走。
 */
const salesmanOptions = computed(() =>
  salesmen.value.map(u => ({
    value: u.id,
    label: u.status === 'DISABLED' ? `${u.realName || u.username}（已停用）` : u.realName || u.username
  }))
)

const formFields = computed(() => [
  { prop: 'code', label: '客户编码', required: true, placeholder: '如 CUST-001' },
  { prop: 'name', label: '客户名称', required: true },
  { prop: 'contact', label: '联系人' },
  { prop: 'phone', label: '电话' },
  { prop: 'email', label: '邮箱' },
  {
    prop: 'salesmanId',
    label: '归属业务员',
    type: 'select',
    placeholder: '新单默认带出这个人',
    // 不允许清空：清空后客户就没有默认签单人，而历史应收还挂在人头上（M84 决策）
    clearable: false,
    options: salesmanOptions.value
  },
  { prop: 'creditLimit', label: '信用额度', type: 'number', placeholder: '0 = 不控额度' },
  {
    prop: 'creditCheck',
    label: '超限处理',
    type: 'select',
    placeholder: '额度用超时怎么处理',
    options: [
      { label: '直接拒绝', value: 'BLOCK' },
      { label: '仅提醒', value: 'WARN' }
    ]
  },
  { prop: 'creditOverdueDays', label: '逾期阈值', type: 'number', precision: 0, placeholder: '0=不启用，N=逾期满 N 天拒绝下单' },
  { prop: 'creditDays', label: '账期(天)', type: 'number', precision: 0, placeholder: '0=现结，默认 30' },
  { prop: 'address', label: '地址' },
  { prop: 'remark', label: '备注' }
])

const emptyForm = {
  code: '', name: '', contact: '', phone: '', email: '',
  salesmanId: undefined as string | number | undefined,
  creditLimit: 0, creditCheck: 'BLOCK', creditOverdueDays: 0, creditDays: 30,
  address: '', remark: ''
}

onMounted(async () => {
  try {
    salesmen.value = ((await userOptions()) as any) || []
  } catch {
    // 拿不到用户列表时下拉为空，不影响客户其它字段维护
    salesmen.value = []
  }
})
</script>
