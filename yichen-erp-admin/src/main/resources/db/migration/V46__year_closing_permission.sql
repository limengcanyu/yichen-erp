-- ============================================
-- V46: 年度结转（年末 4103 本年利润 → 4104 未分配利润）
-- 设计见 docs/year-closing-design.md
--
-- 不建表：年结状态就是一张 biz_type='YEAR_CLOSING'、biz_id={year} 的普通凭证，
-- 靠 uk_fin_voucher_biz 的部分唯一索引保证「一个租户一年一张」。
-- 4104 未分配利润科目已在 V45 种入，这里只补一个权限。
-- ============================================

-- ---------- 权限种子（写前已查真库 select max(id) from sys_permission = 135） ----------
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 136, 130, '年度结转', 'fin:period:year', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 136 OR code = 'fin:period:year');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.code = 'fin:period:year'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
