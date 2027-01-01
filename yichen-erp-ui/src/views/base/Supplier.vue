<template>
  <BaseList
    :api="supplierApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    :extra-actions="extraActions"
    name="供应商"
    import-perm="base:supplier:import"
  />
</template>

<script setup lang="ts">
import { ElMessageBox } from 'element-plus'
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

/**
 * 准入开关（M138）：四个动作共用一个权限码 `base:supplier:status`。
 *
 * <p>「暂停采购」与「停用档案」刻意分成两档：<br>
 * - 暂停采购 = 只冻结采购维度（来料整改、试产观察），档案仍可查、仍可收货退货；<br>
 * - 停用档案 = 整档退出使用，之后不能出现在任何新采购单据上。
 */
const extraActions = [
  {
    key: 'block',
    label: '暂停采购',
    type: 'warning',
    perm: 'base:supplier:status',
    visible: (row: any) => !row.blocked,
    handler: async (row: any) => {
      let reason = ''
      try {
        const result = await ElMessageBox.prompt(
          `暂停「${row.name}」的采购：暂停后不能新建采购订单 / 报价单 / 价格协议 / 委外单，已有在途单据仍可收货。请填写原因（1~200 字）。`,
          '暂停采购',
          {
            type: 'warning',
            inputPlaceholder: '如：来料连续不合格，待整改',
            inputValidator: (v: string) =>
              (!!v && v.trim().length >= 1 && v.trim().length <= 200) || '请填写原因，且不超过 200 字'
          }
        )
        reason = String(result?.value ?? '').trim()
      } catch {
        // 用户取消：什么都不做（不能落成「原因为空」的暂停）
        return
      }
      await supplierApi.block(row.id, reason)
    }
  },
  {
    key: 'unblock',
    label: '恢复采购',
    perm: 'base:supplier:status',
    visible: (row: any) => !!row.blocked,
    confirm: (row: any) => `恢复「${row.name}」的采购？暂停原因「${row.blockReason || ''}」将被清空。`,
    handler: async (row: any) => { await supplierApi.unblock(row.id) }
  },
  {
    key: 'disable',
    label: '停用',
    type: 'danger',
    perm: 'base:supplier:status',
    visible: (row: any) => row.status === 'ENABLED',
    confirm: (row: any) => `停用「${row.name}」？停用后该供应商不能用于任何新采购单据，已有在途单据仍可收货与退货。`,
    handler: async (row: any) => { await supplierApi.disable(row.id) }
  },
  {
    key: 'enable',
    label: '启用',
    perm: 'base:supplier:status',
    visible: (row: any) => row.status !== 'ENABLED',
    handler: async (row: any) => { await supplierApi.enable(row.id) }
  }
]
</script>
