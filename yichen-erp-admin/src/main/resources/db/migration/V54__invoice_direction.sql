-- M46 红字发票：当月作废、跨月红冲
-- 设计见 docs/credit-note-design.md
--
-- 1) fin_invoice 加方向与来源：direction = NORMAL / RED
--    - 红字金额存正数（保留 ck_fin_invoice_amount CHECK (amount > 0)），
--      净额一律 SUM(CASE WHEN direction = 'RED' THEN -amount ELSE amount END)
--    - 红字必须引用原发票（ck_fin_invoice_red_original）
-- 2) 同一退货单对同一原发票只能红冲一次（部分唯一索引兜并发与重复点击）
-- 3) 权限 fin:invoice:red，id 动态取（坑 48）

ALTER TABLE fin_invoice ADD COLUMN IF NOT EXISTS direction VARCHAR(8) NOT NULL DEFAULT 'NORMAL';
ALTER TABLE fin_invoice ADD COLUMN IF NOT EXISTS original_invoice_id BIGINT;
ALTER TABLE fin_invoice ADD COLUMN IF NOT EXISTS source_biz_type VARCHAR(16);
ALTER TABLE fin_invoice ADD COLUMN IF NOT EXISTS source_biz_id   BIGINT;

COMMENT ON COLUMN fin_invoice.direction IS 'NORMAL 正常票 / RED 红字票（金额仍存正数，方向由本列表达）';
COMMENT ON COLUMN fin_invoice.original_invoice_id IS '红字引用的原发票 id，正常票为空';
COMMENT ON COLUMN fin_invoice.source_biz_type IS '红字关联的退货单类型：PUR_RET / SAL_RET，可空';
COMMENT ON COLUMN fin_invoice.source_biz_id IS '红字关联的退货单 id，可空';

-- 红字行引用原发票行：用于按行统计已红冲数量，避免多次部分红冲把某一行冲超
ALTER TABLE fin_invoice_item ADD COLUMN IF NOT EXISTS original_item_id BIGINT;
COMMENT ON COLUMN fin_invoice_item.original_item_id IS '红字行对应的原发票行 id，正常票为空';
CREATE INDEX IF NOT EXISTS idx_fin_invoice_item_original
    ON fin_invoice_item (tenant_id, original_item_id) WHERE original_item_id IS NOT NULL;

-- 迁移只执行一次，约束直接 ADD（PG 没有 ADD CONSTRAINT IF NOT EXISTS）
ALTER TABLE fin_invoice ADD CONSTRAINT ck_fin_invoice_direction
    CHECK (direction IN ('NORMAL', 'RED'));
ALTER TABLE fin_invoice ADD CONSTRAINT ck_fin_invoice_red_original
    CHECK (direction = 'NORMAL' OR original_invoice_id IS NOT NULL);

CREATE INDEX IF NOT EXISTS idx_fin_invoice_original
    ON fin_invoice (tenant_id, original_invoice_id) WHERE deleted = FALSE;

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_invoice_red_biz
    ON fin_invoice (tenant_id, original_invoice_id, source_biz_type, source_biz_id)
    WHERE deleted = FALSE AND direction = 'RED' AND source_biz_id IS NOT NULL;

-- 权限：发票红冲（父节点 108 发票管理），id 与授权 id 均动态取
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       108, '发票红冲', 'fin:invoice:red', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:invoice:red' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.code = 'fin:invoice:red' AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
