-- ============================================
-- V58: 应收应付账龄表（M50）
--
-- 1. fin_receivable / fin_payable 加 biz_date：业务单据日期（出库日 / 入库日）。
--    账龄分档必须以它为准，不能用 created_time（审核时刻）——
--    月末最后一天出库、次月 1 号才审核，两者差一个月，账龄会凭空少 30 天。
--    也不能用「due_date − 账期」反推：账期是当前主数据，一改账期历史账龄全变。
-- 2. fin_settlement 加 reversed_date：作废日期。
--    时点重放要判断「某个历史时点这笔核销是否已作废」，
--    用 updated_time 只是隐式约定（改个备注就把它弄脏）。
--
-- 不建新表、不加权限行（复用 fin:report，与资产负债表/利润表同码）。
-- 设计见 docs/ar-ap-aging-design.md
-- ============================================

-- 1. 应收：业务单据日期
ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS biz_date DATE;
UPDATE fin_receivable SET biz_date = created_time::date WHERE biz_date IS NULL;
CREATE INDEX IF NOT EXISTS idx_fin_receivable_biz_date ON fin_receivable (tenant_id, biz_date);

-- 2. 应付：业务单据日期
ALTER TABLE fin_payable ADD COLUMN IF NOT EXISTS biz_date DATE;
UPDATE fin_payable SET biz_date = created_time::date WHERE biz_date IS NULL;
CREATE INDEX IF NOT EXISTS idx_fin_payable_biz_date ON fin_payable (tenant_id, biz_date);

-- 3. 核销：作废日期
ALTER TABLE fin_settlement ADD COLUMN IF NOT EXISTS reversed_date DATE;
UPDATE fin_settlement SET reversed_date = updated_time::date
 WHERE status = 'REVERSED' AND reversed_date IS NULL;
