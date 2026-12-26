-- ============================================
-- V87: 客户档案批量变更权限（M94）
--
-- 客户维护的列表/新建/改/删一直没有权限码（登录即可），但「一次改 200 条」风险不是一个量级，
-- 所以批量变更单独一个 BUTTON 权限并授予 ADMIN。
--
-- 客户没有 MENU 权限码（侧栏菜单是 views/layout/Index.vue 手写的），parent_id 给 0（顶层）。
--
-- 号段：不写死 id，一律 (MAX(id) + 1) 动态取（坑 48）；每条一行 INSERT（坑 56）。
-- ADMIN 没有通配权限（SysPermissionServiceImpl 严格按 sys_role_permission 取码），
-- 不显式授权连管理员都用不了（design §1.4）。
-- ============================================

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '客户批量变更', 'base:customer:batch-update', 'BUTTON', NULL, 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:customer:batch-update' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code = 'base:customer:batch-update'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
