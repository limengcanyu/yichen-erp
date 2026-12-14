-- ============================================
-- V9: 修复 inv_check / inv_transfer 单头表缺失 version 列
--     BaseEntity 的 @Version 乐观锁要求所有业务表都有 version 列
-- ============================================
ALTER TABLE inv_check ADD COLUMN version INT DEFAULT 0;
ALTER TABLE inv_transfer ADD COLUMN version INT DEFAULT 0;
