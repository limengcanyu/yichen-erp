<template>
  <BaseList
    :api="materialApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    name="物料"
    import-perm="base:material:import"
  />
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import BaseList from './BaseList.vue'
import { materialApi, supplierApi, type BaseData } from '@/api/base'

const columns = [
  { prop: 'code', label: '物料编码', width: 140 },
  { prop: 'name', label: '物料名称', minWidth: 160 },
  { prop: 'category', label: '分类', width: 110 },
  { prop: 'spec', label: '规格型号', minWidth: 130 },
  { prop: 'unit', label: '单位', width: 80 },
  { prop: 'purchasePrice', label: '采购价', width: 110, price: true },
  { prop: 'salePrice', label: '销售价', width: 110, price: true },
  { prop: 'safetyStock', label: '安全库存', width: 105, price: true, formatter: (v: number) => (Number(v) ? String(v) : '—') },
  // 最小起订量 / 整箱倍数 合并成一列「采购批量」：两列各占 110px 会挤掉「追踪方式」（坑 59），且两者本就是一对参数
  { prop: 'minOrderQty', label: '采购批量', width: 175, formatter: (_v: number, row: any) => lotText(row) },
  { prop: 'shelfLifeDays', label: '保质期', width: 95, formatter: (v: number) => (v ? `${v} 天` : '—') },
  { prop: 'tracking', label: '追踪方式', width: 110, formatter: (v: string) => TRACKING_LABELS[v || 'NONE'] }
]

const TRACKING_LABELS: Record<string, string> = { NONE: '不追踪', LOT: '按批次', SERIAL: '按序列号' }

/**
 * 采购批量参数合成一列展示：`起订 500 / 整箱 300`，两项都未设置显示 —。
 * 对标 SAP MARC-MINBM（最小起订量）与 MARC-BSTRF（整箱倍数）；0/null 都表示不设。
 */
const lotText = (row: any) => {
  const moq = Number(row.minOrderQty) || 0
  const mult = Number(row.orderMultiple) || 0
  if (!moq && !mult) return '—'
  const parts: string[] = []
  if (moq) parts.push(`起订 ${moq}`)
  if (mult) parts.push(`整箱 ${mult}`)
  return parts.join(' / ')
}

const suppliers = ref<BaseData[]>([])

/** 默认供应商供请购单「按默认供应商转单」使用；留空则只能在转单时手工指定供应商 */
const formFields = computed(() => [
  { prop: 'code', label: '物料编码', required: true, placeholder: '如 MAT-001' },
  { prop: 'name', label: '物料名称', required: true },
  { prop: 'category', label: '分类', placeholder: '如 原材料/成品' },
  { prop: 'spec', label: '规格型号' },
  { prop: 'unit', label: '计量单位', placeholder: '如 个/kg' },
  { prop: 'purchasePrice', label: '采购价', type: 'number' },
  { prop: 'salePrice', label: '销售价', type: 'number' },
  { prop: 'safetyStock', label: '安全库存', type: 'number', precision: 4, placeholder: 'MRP 净需求 = 毛需求 + 安全库存 − 供给；空/0 = 不设' },
  { prop: 'minOrderQty', label: '最小起订量', type: 'number', precision: 4, placeholder: '供应商最小下单量；空/0 = 不设下限' },
  { prop: 'orderMultiple', label: '整箱倍数', type: 'number', precision: 4, placeholder: '下单量按此取整，如 100 = 100 的整数倍；空/0 = 不取整' },
  { prop: 'leadTimeDays', label: '采购提前期', type: 'number', precision: 0, placeholder: '天，下单时据此推算交期' },
  { prop: 'shelfLifeDays', label: '保质期', type: 'number', precision: 0, placeholder: '天，入库给生产日期时推算失效日期；空=不管效期' },
  {
    prop: 'tracking',
    label: '追踪方式',
    type: 'select',
    placeholder: '不追踪 / 按批次 / 按序列号（单件）',
    options: [
      { label: '不追踪', value: 'NONE' },
      { label: '按批次（同一批出入）', value: 'LOT' },
      { label: '按序列号（一件一码）', value: 'SERIAL' }
    ]
  },
  {
    prop: 'defaultSupplierId',
    label: '默认供应商',
    type: 'select',
    placeholder: '不填则转单时手工指定',
    options: suppliers.value.map(s => ({ label: `${s.code} - ${s.name}`, value: s.id }))
  },
  { prop: 'remark', label: '备注' }
])

const emptyForm = {
  code: '', name: '', category: '', spec: '', unit: '',
  purchasePrice: 0, salePrice: 0, safetyStock: 0, minOrderQty: 0, orderMultiple: 0, leadTimeDays: 0, shelfLifeDays: undefined,
  tracking: 'NONE', defaultSupplierId: undefined, remark: ''
}

onMounted(async () => {
  const res = await supplierApi.list({ pageNum: 1, pageSize: 200 }) as any
  suppliers.value = res.records
})
</script>
