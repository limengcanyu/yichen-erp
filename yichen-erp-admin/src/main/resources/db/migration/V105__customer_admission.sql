-- ============================================
-- V105: 客户准入门禁（M139，设计见 docs/customer-admission-design.md）
--
-- 动机：销售侧三处报错写着「客户不存在或未启用」，实现只判 selectById == null，
--       base_customer.status 从建表起没被任何业务读过；档案页也没有「停用」入口
--       （CustomerService.create 硬写 ENABLED）。本迁移补两层准入：
--       整档停用 status=DISABLED + 只冻结发货 blocked（对标 SAP 客户删除标记 / 交货冻结），
--       并把「暂停发货」做成人工开关。与 M138 供应商准入同构、错误码分列 30009/30010。
-- ============================================

ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS blocked BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS block_reason VARCHAR(200);
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS blocked_at TIMESTAMP;
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS blocked_by BIGINT;

COMMENT ON COLUMN base_customer.status IS '档案状态（M139 起可停用）：ENABLED 启用 / DISABLED 停用；停用后不能新建任何销售单据（错误码 30009）';
COMMENT ON COLUMN base_customer.blocked IS '暂停发货（M139）：只冻结履约维度，档案仍可查询与追溯；新建销售单据与出库审核都会被拒（错误码 30010）；与 status 正交';
COMMENT ON COLUMN base_customer.block_reason IS '暂停发货原因（M139）：暂停时必填 1~200 字，恢复时置 NULL';
COMMENT ON COLUMN base_customer.blocked_at IS '暂停发货时间（M139）：恢复时置 NULL，与 blocked_by 一起用于追溯';
COMMENT ON COLUMN base_customer.blocked_by IS '暂停发货操作人（M139）：恢复时置 NULL';

-- 权限：停用 / 暂停发货（四个动作共用一个码，避免「能停用不能恢复」的半开权限）
-- 一行一条 INSERT + 动态取号（AGENTS 坑 48/56：写死 id 会撞已占号段且静默 0 行）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'biz:base' AND deleted = FALSE LIMIT 1), 0),
       '停用/暂停发货', 'base:customer:delivery', 'BUTTON', NULL, 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:customer:delivery' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code = 'base:customer:delivery'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
