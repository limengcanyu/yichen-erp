-- ============================================
-- M82 银行对账看板（V78）
--
-- 口径见 docs/bank-recon-board-design.md：
--   · 零新增表：矩阵、未达归因、账龄全部现算（D1，时点视图落表就会与事实脱节）
--   · 只读页：只给一个 report 权限，不给 create/action（D9）
--   · 不改 PeriodCloseChecklist、不改任何既有取数（D10）
--
-- 规矩：
--   ① 权限 id 一律动态取号，不写死（坑 48）；一行一条 INSERT（坑 56）
--   ② ADMIN 授权用 MAX(id) + ROW_NUMBER 幂等（坑 48）
-- ============================================

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '银行对账看板', 'fin:bank-recon:report', 'MENU', '/finance/bank-recon-board', 66
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bank-recon:report');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:bank-recon:report')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
