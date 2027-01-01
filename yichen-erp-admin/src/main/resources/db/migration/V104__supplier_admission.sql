-- ============================================
-- V104: 供应商准入门禁（M138，设计见 docs/supplier-admission-design.md）
--
-- 动机：采购侧四处报错文案已经写着「供应商不存在或未启用」，实现却只判了 selectById == null，
--       status 一个字都没读；而档案页根本没有「停用」入口（SupplierService.create 硬写 ENABLED）。
--       本迁移补上两层准入：整档停用 status=DISABLED + 采购维度暂停 blocked（SAP MM 的
--       删除标记 / Blocked for purchasing 拆开），并把「暂停采购」做成人工开关。
-- ============================================

ALTER TABLE base_supplier ADD COLUMN IF NOT EXISTS blocked BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE base_supplier ADD COLUMN IF NOT EXISTS block_reason VARCHAR(200);
ALTER TABLE base_supplier ADD COLUMN IF NOT EXISTS blocked_at TIMESTAMP;
ALTER TABLE base_supplier ADD COLUMN IF NOT EXISTS blocked_by BIGINT;

COMMENT ON COLUMN base_supplier.status IS '档案状态（M138 起可停用）：ENABLED 启用 / DISABLED 停用；停用后不能用于任何采购单据（错误码 30007）';
COMMENT ON COLUMN base_supplier.blocked IS '暂停采购（M138）：仅采购维度冻结，档案仍可查询与追溯（错误码 30008）；与 status 正交';
COMMENT ON COLUMN base_supplier.block_reason IS '暂停采购原因（M138）：暂停时必填 1~200 字，恢复时置 NULL';
COMMENT ON COLUMN base_supplier.blocked_at IS '暂停采购时间（M138）：恢复时置 NULL，与 blocked_by 一起用于追溯';
COMMENT ON COLUMN base_supplier.blocked_by IS '暂停采购操作人（M138）：恢复时置 NULL';

-- 权限：停用 / 暂停采购（两个动作共用一个码，避免「能停用不能恢复」的半开权限）
-- 一行一条 INSERT + 动态取号（AGENTS 坑 48/56：写死 id 会撞已占号段且静默 0 行）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'biz:base' AND deleted = FALSE LIMIT 1), 0),
       '停用/暂停采购', 'base:supplier:status', 'BUTTON', NULL, 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:supplier:status' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code = 'base:supplier:status'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
