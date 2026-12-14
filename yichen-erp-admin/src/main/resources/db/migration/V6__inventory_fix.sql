-- ============================================
-- V6: 修复 inv_transaction 缺失 trans_time 列（V5 遗漏）
-- ============================================
ALTER TABLE inv_transaction ADD COLUMN trans_time TIMESTAMP;
COMMENT ON COLUMN inv_transaction.trans_time IS '业务发生时间';
