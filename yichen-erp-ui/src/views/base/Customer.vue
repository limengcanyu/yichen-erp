<template>
  <BaseList
    :api="customerApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    name="客户"
    import-perm="base:customer:import"
    batch-perm="base:customer:batch-update"
    :batch-fields="batchFields"
    :extra-actions="extraActions"
    block-label="暂停发货"
  />
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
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

/**
 * 批量变更支持的字段（M94）：只做「一批客户改成同一个值」真有场景的 5 个属性。
 *
 * <p>刻意不含 {@code status}：客户状态在销售侧没有任何校验，批量「停用」只改标记，
 * 会让人误以为这客户不能下单了（design §1.2）。编码/名称/联系人逐条不同，设成同一个值一定是误操作。
 */
const batchFields = computed(() => [
  {
    value: 'salesmanId',
    label: '归属业务员',
    type: 'select',
    options: salesmanOptions.value,
    hint: '只改新单的默认带出值，已生成的应收不受影响'
  },
  {
    value: 'creditDays',
    label: '账期(天)',
    placeholder: '0=现结，0~365',
    hint: '新生成的应收按新账期算到期日，已有应收不变'
  },
  {
    value: 'creditLimit',
    label: '信用额度',
    placeholder: '0 = 不控额度，最多 4 位小数',
    hint: '立即影响下单与出库的额度校验'
  },
  {
    value: 'creditCheck',
    label: '超限处理',
    type: 'select',
    options: [
      { label: '直接拒绝', value: 'BLOCK' },
      { label: '仅提醒', value: 'WARN' }
    ],
    hint: '立即影响额度用超时的动作'
  },
  {
    value: 'creditOverdueDays',
    label: '逾期阈值',
    placeholder: '0 = 不启用，0~365',
    hint: '立即影响逾期阻断（逾期满 N 天拒绝下单与出库）'
  }
])

/**
 * 准入开关（M139）：四个动作共用一个权限码 `base:customer:delivery`。
 *
 * <p>与供应商侧刻意不同的是拦截面：供应商「暂停采购」只拦新单、在途收货照常；
 * 客户「暂停发货」<b>还要拦出库审核</b>——催收 / 争议 / 合同到期都是冲着履约中的订单，
 * 只拦建单等于没做（设计 D2）。所以提示文案里要写明「未审核的出库单也发不出去」。
 */
const extraActions = [
  {
    key: 'block',
    label: '暂停发货',
    type: 'warning',
    perm: 'base:customer:delivery',
    visible: (row: any) => !row.blocked,
    handler: async (row: any) => {
      let reason = ''
      try {
        const result = await ElMessageBox.prompt(
          `暂停「${row.name}」的发货：暂停后不能新建销售订单 / 报价单 / 价格协议，未审核的销售出库单也审不过；订单审批与销售退货不受影响。请填写原因（1~200 字）。`,
          '暂停发货',
          {
            type: 'warning',
            inputPlaceholder: '如：欠款催收中，暂停发货',
            inputValidator: (v: string) =>
              (!!v && v.trim().length >= 1 && v.trim().length <= 200) || '请填写原因，且不超过 200 字'
          }
        )
        reason = String(result?.value ?? '').trim()
      } catch {
        // 用户取消：什么都不做（不能落成「原因为空」的暂停）
        return
      }
      await customerApi.block(row.id, reason)
    }
  },
  {
    key: 'unblock',
    label: '恢复发货',
    perm: 'base:customer:delivery',
    visible: (row: any) => !!row.blocked,
    confirm: (row: any) => `恢复「${row.name}」的发货？暂停原因「${row.blockReason || ''}」将被清空。`,
    handler: async (row: any) => { await customerApi.unblock(row.id) }
  },
  {
    key: 'disable',
    label: '停用',
    type: 'danger',
    perm: 'base:customer:delivery',
    visible: (row: any) => row.status === 'ENABLED',
    confirm: (row: any) => `停用「${row.name}」？停用后该客户不能用于任何新销售单据与出库，已有订单审批与退货仍可继续。`,
    handler: async (row: any) => { await customerApi.disable(row.id) }
  },
  {
    key: 'enable',
    label: '启用',
    perm: 'base:customer:delivery',
    visible: (row: any) => row.status !== 'ENABLED',
    handler: async (row: any) => { await customerApi.enable(row.id) }
  }
]

onMounted(async () => {
  try {
    salesmen.value = ((await userOptions()) as any) || []
  } catch {
    // 拿不到用户列表时下拉为空，不影响客户其它字段维护
    salesmen.value = []
  }
})
</script>
