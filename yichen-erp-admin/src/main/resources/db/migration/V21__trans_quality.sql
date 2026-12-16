-- 完工回写带质检状态：入库流水记录质量结论与检验单号（MES 完工入库回写）
ALTER TABLE inv_transaction ADD COLUMN IF NOT EXISTS quality_status VARCHAR(16);
ALTER TABLE inv_transaction ADD COLUMN IF NOT EXISTS inspection_no VARCHAR(64);

COMMENT ON COLUMN inv_transaction.quality_status IS '质量结论：QUALIFIED 合格 / CONCESSION 让步接收 / UNQUALIFIED 不合格 / UNINSPECTED 未检验';
COMMENT ON COLUMN inv_transaction.inspection_no IS 'MES 检验单号（来源系统单号，不建外键）';
