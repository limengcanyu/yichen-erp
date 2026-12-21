-- M41 生产领料/完工记账：科目语义调整 + 生产成本差异科目
-- 设计见 docs/production-cost-voucher-design.md
--
-- 为什么改 5001 的名字而不是新建 5001：code 必须与用友/金蝶一致（5001 = 生产成本），
-- 挪 code 会让所有已引用 5001 的历史成本重估凭证显示成「生产成本差异」，比改名更糟。
-- 真机改前 5001 余额 0.00（借 7.40 / 贷 7.40），改动不影响任何金额。

-- ============================================================
-- 1. 5001 从「生产成本差异」正名为「生产成本」（在制品归集科目）
-- ============================================================
UPDATE fin_account
SET name = '生产成本',
    updated_time = CURRENT_TIMESTAMP
WHERE code = '5001'
  AND deleted = FALSE;

-- ============================================================
-- 2. 新增 5002 生产成本差异（承接 M21-C-1 的成本重估差额）
--    与 5001 分离的理由：5001 余额要能等于「在制品材料成本」，
--    混进重估差异后它就是一个无法解释的混合值（设计文档 C2）
-- ============================================================
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT 16, 1, '5002', '生产成本差异', 'EXPENSE', 'ENABLED', FALSE, 'OPERATING', NULL
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 16 OR code = '5002');
