-- M16-B：出库按批。明细带 batch_no，空 = 由服务层按 FIFO 分配（盘点空 = DEFAULT 桶）
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS batch_no VARCHAR(64);
ALTER TABLE inv_transfer_item  ADD COLUMN IF NOT EXISTS batch_no VARCHAR(64);
ALTER TABLE inv_check_item     ADD COLUMN IF NOT EXISTS batch_no VARCHAR(64);

COMMENT ON COLUMN sales_delivery_item.batch_no IS '出库批次（M16-B）：空 = FIFO 自动分配';
COMMENT ON COLUMN inv_transfer_item.batch_no IS '调拨批次（M16-B）：空 = 源仓 FIFO 分配，按分配结果逐批入目标仓';
COMMENT ON COLUMN inv_check_item.batch_no IS '盘点批次（M16-B）：空 = DEFAULT 桶';
