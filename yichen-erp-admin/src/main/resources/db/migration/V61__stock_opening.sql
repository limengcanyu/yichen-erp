-- ============================================
-- M54 库存期初单（V61）
--
-- 期初库存不建表：它就是一批 inv_transaction（trans_type='OPENING_IN'、
-- biz_type='STOCK_OPENING'、biz_no='期初-yyyy-MM'），inv_stock 由既有
-- InventoryService.increase 累加。因此本迁移**不建表、不改表结构**，
-- 只补两个权限：inv:opening（菜单）/ inv:opening:write（录入与重建）。
--
-- 号段一律动态取（AGENTS.md 坑 48/56：写死 id 会撞已占号段、一条语句插多行
-- 且共用同一个 MAX(id)+1 会撞主键），role 绑定用 ROW_NUMBER 逐行算。
--
-- 设计见 docs/stock-opening-design.md
-- ============================================

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'inv:manage' AND deleted = FALSE LIMIT 1),
       '期初库存', 'inv:opening', 'MENU', '/inventory/opening', 9
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'inv:opening');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'inv:opening' AND deleted = FALSE LIMIT 1),
       '录入/重建期初', 'inv:opening:write', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'inv:opening:write');

-- ADMIN 角色获得新权限（幂等）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'inv:opening%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
