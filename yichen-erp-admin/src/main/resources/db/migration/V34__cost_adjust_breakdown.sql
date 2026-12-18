-- M22-C-3 成本重估分项化：目标总额正名 + 材料 / 人工 / 制造费用明细
--
-- 历史数据没有「目标总额」这一列（M22-B/C-1 只把总额写进 remark），
-- 因此新增 target_amount 并用 new_amount 回填：数量就是原入库数量，
-- new_amount = 新单价 × 原入库数量，正好等于当时的目标总额。
-- 全新迁移，不依赖任何中间态列。

ALTER TABLE inv_cost_adjust ADD COLUMN target_amount DECIMAL(18,4);
COMMENT ON COLUMN inv_cost_adjust.target_amount IS '目标总成本（材料 + 人工 + 制造费用）；新单价 = 本列 / 原入库数量';

UPDATE inv_cost_adjust SET target_amount = new_amount WHERE target_amount IS NULL;

ALTER TABLE inv_cost_adjust ADD COLUMN material_cost_amount DECIMAL(18,4);
COMMENT ON COLUMN inv_cost_adjust.material_cost_amount IS '材料成本明细（仅留痕，不参与差额计算；老调用方未传分项时为空）';

ALTER TABLE inv_cost_adjust ADD COLUMN labor_cost_amount DECIMAL(18,4);
COMMENT ON COLUMN inv_cost_adjust.labor_cost_amount IS '人工成本明细（仅留痕，不参与差额计算）';

ALTER TABLE inv_cost_adjust ADD COLUMN overhead_cost_amount DECIMAL(18,4);
COMMENT ON COLUMN inv_cost_adjust.overhead_cost_amount IS '制造费用明细（仅留痕，不参与差额计算）';
