-- V84：把「只进损益、不动存货」的成本重估差额单独成类型（M89）
--
-- 背景：InvCostAdjustService.adjustFullyRealized（批次已全部发出）写的 COST_ADJ 流水，
-- 金额 = 已实现差额，而它的凭证是「借 6401 主营业务成本 / 贷 5002 生产成本差异」，
-- 1405 一分没动。回放按 SIGNED_AMOUNT 把 quantity = 0 的行按 +cost_amount 累加，
-- 于是这笔钱被当成「存货增加」，台账/回放/总账三本账永远差这一截（真机 33 条 752.1369）。
--
-- 本迁移只做一件事：改类型。不改金额、不删行、不改单据的 trans_id
-- （补 trans_id 会让 effectiveAdjustments 双算，见设计 D5）。
--
-- 设计：docs/cost-realized-flow-design.md

UPDATE inv_transaction t
SET trans_type = 'COST_REALIZED'
WHERE t.deleted = FALSE
  AND t.trans_type = 'COST_ADJ'
  AND t.quantity = 0
  -- 判据一：文案（只有 adjustFullyRealized 用这句话）
  AND t.remark LIKE '已全部出库批次的重估差额%'
  -- 判据二：能对上一条 trans_id 为空、diff_amount 为 0、realized_diff_amount 等于流水金额的重估单
  -- 两个条件同时成立才迁：单靠文案太脆（文案改过一次），单靠金额会误伤 adjustOne 写的行
  AND EXISTS (
    SELECT 1
    FROM inv_cost_adjust a
    WHERE a.deleted = FALSE
      AND a.trans_id IS NULL
      AND COALESCE(a.diff_amount, 0) = 0
      AND a.realized_diff_amount = t.cost_amount
      AND a.material_id = t.material_id
      AND a.warehouse_id = t.warehouse_id
      AND COALESCE(NULLIF(TRIM(a.batch_no), ''), 'DEFAULT')
        = COALESCE(NULLIF(TRIM(t.batch_no), ''), 'DEFAULT')
  );

-- 守卫：没迁干净的不能悄悄放过。
-- Flyway 对「UPDATE 只命中一部分」是记 success 的（AGENTS.md 坑 48），
-- 只有显式 RAISE 才有机会在启动期发现。
DO $$
DECLARE
    left_over INT;
BEGIN
    SELECT COUNT(*) INTO left_over
    FROM inv_transaction
    WHERE deleted = FALSE
      AND trans_type = 'COST_ADJ'
      AND quantity = 0
      AND remark LIKE '已全部出库批次的重估差额%';

    IF left_over > 0 THEN
        RAISE EXCEPTION 'V84: 仍有 % 条只进损益的重估流水未迁移（检查 inv_cost_adjust 关联条件）', left_over;
    END IF;
END $$;

COMMENT ON COLUMN inv_transaction.trans_type IS
    '移动类型；COST_ADJ=成本重估(动存货，金额=在库差额)，COST_REALIZED=成本差异结转(只进损益，不动存货)';
