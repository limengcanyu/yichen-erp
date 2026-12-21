-- ============================================
-- V43: M33 期末结转损益
-- 设计见 docs/profit-transfer-design.md
--
-- 只加一个科目 + 一个权限，不加表：
--   结转凭证复用 fin_voucher，biz_type = 'PERIOD_CLOSING'、biz_id = fin_period.id，
--   靠 uk_fin_voucher_biz (tenant_id, biz_type, biz_id) WHERE deleted = FALSE 保证「一期一张」；
--   反结转做逻辑删除，索引自动放行，可重新结转（不必新增幂等表）。
-- ============================================

-- 4103 本年利润：结转时损益科目余额的归宿（SAP 保留盈余 / 用友「本年利润」同一语义）
INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT 7, 1, '4103', '本年利润', 'EQUITY', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '4103' AND tenant_id = 1);

COMMENT ON COLUMN fin_account.category IS 'ASSET / LIABILITY / EQUITY / INCOME / EXPENSE；INCOME+EXPENSE 是期末结转向 4103 结平的对象';

-- ---------- 权限种子（写前已查真库 select max(id) from sys_permission = 132） ----------
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 133, 130, '结转损益', 'fin:period:closing', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 133 OR code = 'fin:period:closing');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.code = 'fin:period:closing'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
