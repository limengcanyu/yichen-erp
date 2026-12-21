-- M43 采购退货单：权限补丁
--
-- 为什么单独一条迁移：V51 里把权限写成固定 id 137~140，而这四个 id 早在 M39（固定资产）
-- 就被占用了 → V51 的 INSERT ... WHERE NOT EXISTS (id = 137 ...) 全部命中已有行、一条都没插，
-- 迁移照样 success（INSERT 0 行不报错），表现是「菜单不出现、接口 10003 无权限」。
--
-- V51 已执行、不能改内容（会与 flyway_schema_history 的 checksum 冲突），所以在这里按
-- 「当前最大 id + 1」动态补号。全新库与真机库跑出来的结果一致，且幂等（按 code 判重）。

-- 1. 菜单
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 22, '采购退货', 'purchase:return', 'MENU', '/purchase/returns', 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:return');

-- 2. 三个按钮（parent 用 code 反查菜单 id，不写死号）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'purchase:return'),
       '新增/修改退货', 'purchase:return:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:return:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'purchase:return'),
       '删除退货', 'purchase:return:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:return:delete');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'purchase:return'),
       '审核退货', 'purchase:return:audit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:return:audit');

-- 3. ADMIN 授权（幂等；sys_role_permission.id 是雪花段，用 MAX + row_number 避免撞号）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.code LIKE 'purchase:return%'
  AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
