-- ============================================
-- V10: 修复 inv_check_item / inv_transfer_item 缺失 status 列
--     BaseEntity 的 status 字段要求所有继承实体对应表都有该列
-- ============================================
ALTER TABLE inv_check_item ADD COLUMN status VARCHAR(16);
ALTER TABLE inv_transfer_item ADD COLUMN status VARCHAR(16);
