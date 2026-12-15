<template>
  <BaseList :api="materialApi" :columns="columns" :form-fields="formFields" :empty-form="emptyForm" name="物料" />
</template>

<script setup lang="ts">
import BaseList from './BaseList.vue'
import { materialApi } from '@/api/base'

const columns = [
  { prop: 'code', label: '物料编码', width: 140 },
  { prop: 'name', label: '物料名称', minWidth: 160 },
  { prop: 'category', label: '分类', width: 110 },
  { prop: 'spec', label: '规格型号', minWidth: 130 },
  { prop: 'unit', label: '单位', width: 80 },
  { prop: 'purchasePrice', label: '采购价', width: 110, price: true },
  { prop: 'salePrice', label: '销售价', width: 110, price: true }
]

const formFields = [
  { prop: 'code', label: '物料编码', required: true, placeholder: '如 MAT-001' },
  { prop: 'name', label: '物料名称', required: true },
  { prop: 'category', label: '分类', placeholder: '如 原材料/成品' },
  { prop: 'spec', label: '规格型号' },
  { prop: 'unit', label: '计量单位', placeholder: '如 个/kg' },
  { prop: 'purchasePrice', label: '采购价', type: 'number' },
  { prop: 'salePrice', label: '销售价', type: 'number' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = { code: '', name: '', category: '', spec: '', unit: '', purchasePrice: 0, salePrice: 0, remark: '' }
</script>
