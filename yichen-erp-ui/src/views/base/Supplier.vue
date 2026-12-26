<template>
  <BaseList
    :api="supplierApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    name="供应商"
    import-perm="base:supplier:import"
  />
</template>

<script setup lang="ts">
import BaseList from './BaseList.vue'
import { supplierApi } from '@/api/base'

const columns = [
  { prop: 'code', label: '供应商编码', width: 140 },
  { prop: 'name', label: '供应商名称', minWidth: 160 },
  { prop: 'contact', label: '联系人', width: 110 },
  { prop: 'phone', label: '电话', width: 140 },
  { prop: 'email', label: '邮箱', minWidth: 140 },
  { prop: 'creditDays', label: '账期(天)', width: 100, formatter: (v: any) => (v === 0 ? '现结' : v) },
  { prop: 'address', label: '地址', minWidth: 160 }
]

const formFields = [
  { prop: 'code', label: '供应商编码', required: true, placeholder: '如 SUP-001' },
  { prop: 'name', label: '供应商名称', required: true },
  { prop: 'contact', label: '联系人' },
  { prop: 'phone', label: '电话' },
  { prop: 'email', label: '邮箱' },
  { prop: 'creditDays', label: '账期(天)', type: 'number', precision: 0, placeholder: '0=现结，默认 30' },
  { prop: 'address', label: '地址' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = { code: '', name: '', contact: '', phone: '', email: '', creditDays: 30, address: '', remark: '' }
</script>
