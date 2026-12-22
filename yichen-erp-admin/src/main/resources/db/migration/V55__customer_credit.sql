-- ============================================
-- V55: 客户信用额度与逾期管控（M47）
--
-- base_customer.credit_limit 从 V3 就在，但全项目零引用——填了也不生效。
-- 这里补两个「怎么控」的字段，把额度真正接上：
--   credit_check        超额动作（WARN 提示放行 / BLOCK 拒绝）
--   credit_overdue_days 逾期阻断阈值（天），0 = 不按逾期阻断
--
-- 语义：credit_limit = 0 表示「不控」（SAP：未维护额度即不检查）。
-- 迁移后所有存量客户 = 额度 0 + 阈值 0 = 不控，行为与迁移前完全一致。
-- ============================================

ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS credit_check VARCHAR(8) NOT NULL DEFAULT 'BLOCK';
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS credit_overdue_days INT NOT NULL DEFAULT 0;

COMMENT ON COLUMN base_customer.credit_limit IS '信用额度，0 = 不控（不限）';
COMMENT ON COLUMN base_customer.credit_check IS '超额动作：WARN 提示放行 / BLOCK 拒绝';
COMMENT ON COLUMN base_customer.credit_overdue_days IS '逾期阻断阈值（天），0 = 不按逾期阻断';

ALTER TABLE base_customer DROP CONSTRAINT IF EXISTS ck_base_customer_credit_check;
ALTER TABLE base_customer ADD CONSTRAINT ck_base_customer_credit_check
    CHECK (credit_check IN ('WARN', 'BLOCK'));
ALTER TABLE base_customer DROP CONSTRAINT IF EXISTS ck_base_customer_credit_overdue_days;
ALTER TABLE base_customer ADD CONSTRAINT ck_base_customer_credit_overdue_days
    CHECK (credit_overdue_days >= 0 AND credit_overdue_days <= 365);

-- 权限（挂 biz:sales；id 动态取，坑 48：绝不写死号段）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'biz:sales' AND deleted = FALSE LIMIT 1),
       '客户信用', 'sales:credit', 'MENU', '/sales/credit', 10
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:credit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:credit' AND deleted = FALSE LIMIT 1),
       '调整信用额度', 'sales:credit:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:credit:edit');

-- ADMIN 角色获得新权限（幂等；role_permission id 取当前最大值 + 行号）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'sales:credit%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
