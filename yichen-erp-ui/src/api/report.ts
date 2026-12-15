import request from './request'

export interface AgingRow {
  partnerId?: number
  partnerName?: string
  total?: number
  notDue?: number
  d1To30?: number
  d31To60?: number
  d61To90?: number
  over90?: number
  invoiceCount?: number
}

export interface AgingResponse {
  type?: 'AR' | 'AP'
  asOf?: string
  total?: number
  notDue?: number
  d1To30?: number
  d31To60?: number
  d61To90?: number
  over90?: number
  invoiceCount?: number
  rows?: AgingRow[]
}

export interface PriceTrendPoint {
  month?: string
  avgPrice?: number
  minPrice?: number
  maxPrice?: number
  quantity?: number
  amount?: number
  receiveCount?: number
}

export interface PriceTrendResponse {
  materialId?: number
  materialCode?: string
  materialName?: string
  unit?: string
  from?: string
  to?: string
  avgPrice?: number
  totalQuantity?: number
  totalAmount?: number
  points?: PriceTrendPoint[]
}

export interface TurnoverRow {
  materialId?: number
  materialCode?: string
  materialName?: string
  unit?: string
  outboundQty?: number
  outboundCost?: number
  stockQty?: number
  stockValue?: number
  avgStockValue?: number
  snapshotBased?: boolean
  turnoverRate?: number | null
  turnoverDays?: number | null
}

export interface TurnoverResponse {
  from?: string
  to?: string
  periodDays?: number
  totalOutboundCost?: number
  totalStockValue?: number
  totalAvgStockValue?: number
  snapshotMaterialCount?: number
  backfilled?: number
  materialCount?: number
  slowMovingCount?: number
  rows?: TurnoverRow[]
}

export function agingReport(params: { type: 'AR' | 'AP'; asOf?: string }) {
  return request.get('/v1/reports/aging', { params })
}

export function purchasePriceReport(params: {
  materialId: number; from?: string; to?: string
}) {
  return request.get('/v1/reports/purchase-price', { params })
}

export function turnoverReport(params: { from?: string; to?: string }) {
  return request.get('/v1/reports/inventory-turnover', { params })
}
