-- M16-A 批次管理：让「入库 / 状态转移」能落到真实批次，不再一律 DEFAULT
-- 前置事实：inv_stock 唯一索引 uk_inv_stock 本就包含 batch_no，inv_transaction.batch_no 早已存在，
--           InvStockMapper.moveStatusQty 本就收批次参数——缺的只是业务层写死 DEFAULT。
-- 语义：batch_no 为空 = 未指定批次，统一归一为 'DEFAULT'，不落 null（唯一索引对 null 是分开的）

-- 1. 采购入库明细记录批次（空 = DEFAULT）
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS batch_no VARCHAR(64);
COMMENT ON COLUMN purchase_receive_item.batch_no IS '入库批次，空表示未指定批次（落 DEFAULT）';

-- 2. 库存状态转移明细记录批次（M15 自动放行按入库流水批次搬量）
ALTER TABLE inv_status_transfer_item ADD COLUMN IF NOT EXISTS batch_no VARCHAR(64) DEFAULT 'DEFAULT';
COMMENT ON COLUMN inv_status_transfer_item.batch_no IS '转移批次，空/未填按 DEFAULT';

-- 3. 台账按批次查询的补充索引（唯一索引前缀是 tenant_id/material_id/warehouse_id，按批次过滤时用得上）
CREATE INDEX IF NOT EXISTS idx_inv_stock_batch ON inv_stock (tenant_id, material_id, warehouse_id, batch_no);
