-- ============================================
-- V15: 经营分析（账龄 / 采购价格趋势 / 库存周转）
--      仅新增菜单权限，报表由现有业务表实时汇总，无新表。
-- ============================================

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(114, 20, '经营分析', 'report:analysis', 'MENU', '/report/analysis', 6);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 10000 + p.id, 1, p.id
FROM sys_permission p
WHERE p.id = 114 AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
