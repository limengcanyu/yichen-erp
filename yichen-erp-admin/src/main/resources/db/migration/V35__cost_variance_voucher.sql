-- ============================================
-- V35: M21-C-1 成本差异凭证
--   1) 补会计科目 5001 生产成本（差异归集池，对标 SAP 生产差异 PRD / 用友「生产成本—成本差异」）
--   2) inv_cost_adjust 记录已出库部分的数量与差额（已实现差异，进 6401 主营业务成本）
-- ============================================

-- 科目 id 取下一个空号；用 NOT EXISTS 兜住重复执行
INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT 6, 1, '5001', '生产成本差异', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '5001' AND tenant_id = 1);

-- 已出库部分：quantity − revalued_qty；差额 = (新单价 − 原入库单价) × 已出库数量
ALTER TABLE inv_cost_adjust ADD COLUMN realized_qty DECIMAL(18,4);
COMMENT ON COLUMN inv_cost_adjust.realized_qty IS '本单已离开库存的数量（入库量 − 在手量），已实现差异的乘数';

ALTER TABLE inv_cost_adjust ADD COLUMN realized_diff_amount DECIMAL(18,4);
COMMENT ON COLUMN inv_cost_adjust.realized_diff_amount IS '已实现差异 = (新单价 − 原入库单价) × 已出库数量，进 6401 主营业务成本；不改历史出库流水';
