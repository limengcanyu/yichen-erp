-- ============================================
-- V86: 主数据 Excel 导入权限（M93）
--
-- 物料 / 客户 / 供应商三张主数据的 CRUD 一直没有权限码（页面路由也不按权限渲染），
-- 但「一次写几千行」的导入必须有独立授权，所以单独加三个 BUTTON 权限并授予 ADMIN。
--
-- 三张主数据没有对应的 MENU 权限码（侧栏菜单是 views/layout/Index.vue 手写的），
-- 因此 parent_id 给 0（顶层），不挂任何菜单。
--
-- 号段：不写死 id，一律 (MAX(id) + 1) 动态取（坑 48）；每条一行 INSERT（坑 56）。
-- ============================================

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '物料导入', 'base:material:import', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:material:import' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '客户导入', 'base:customer:import', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:customer:import' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '供应商导入', 'base:supplier:import', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:supplier:import' AND deleted = FALSE);

-- ADMIN 角色获得新权限（幂等；动态取号 + ROW_NUMBER，坑 48）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('base:material:import', 'base:customer:import', 'base:supplier:import')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
