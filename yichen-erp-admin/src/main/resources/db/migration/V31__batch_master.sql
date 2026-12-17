-- M16-C 批次主数据：批次从「台账上的一个字符串」升级为「档案」，承载生产/失效日期、供应商批号与冻结状态
-- 语义：
--   1) 唯一键是「物料 + 批次号」，不是批次号全局唯一（不同物料可以同批号，如按日期编批）
--   2) DEFAULT 桶不建档案：它表示「不按批次管理」，建档会在批次列表里变成假批次，还会被 FEFO 排序误伤
--   3) expiry_date 与 shelf_life_days 二选一给全即可，服务端据生产日期 + 保质期推算失效日期（对标 SAP MHDRZ → VFDAT）

CREATE TABLE IF NOT EXISTS base_batch (
    id                BIGINT       PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    doc_no            VARCHAR(64),
    material_id       BIGINT       NOT NULL,
    batch_no          VARCHAR(64)  NOT NULL,
    supplier_batch_no VARCHAR(64),
    production_date   DATE,
    expiry_date       DATE,
    shelf_life_days   INTEGER,
    inspection_status VARCHAR(16)  DEFAULT 'NONE',
    source_type       VARCHAR(16),
    source_doc_no     VARCHAR(64),
    status            VARCHAR(16)  DEFAULT 'ACTIVE',
    version           INTEGER      DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN      DEFAULT FALSE,
    remark            VARCHAR(500)
);

COMMENT ON TABLE base_batch IS '批次档案（对标 SAP MCH1 / Odoo stock.lot）：批次属性主数据，数量事实仍在 inv_stock';
COMMENT ON COLUMN base_batch.batch_no IS '批次号，与 material_id 组合唯一';
COMMENT ON COLUMN base_batch.supplier_batch_no IS '供应商批号（SAP LICHA）';
COMMENT ON COLUMN base_batch.production_date IS '生产日期（SAP HSDAT）';
COMMENT ON COLUMN base_batch.expiry_date IS '失效日期（SAP VFDAT），FEFO 按此排序';
COMMENT ON COLUMN base_batch.shelf_life_days IS '保质期天数，只给生产日期时据此推算失效日期';
COMMENT ON COLUMN base_batch.inspection_status IS '检验状态：NONE/PENDING/PASSED/FAILED';
COMMENT ON COLUMN base_batch.status IS '批次状态：ACTIVE 可用 / FROZEN 冻结 / EXPIRED 已过期（查询时按失效日期计算）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_base_batch
    ON base_batch (tenant_id, material_id, batch_no) WHERE deleted = false;
CREATE INDEX IF NOT EXISTS idx_base_batch_expiry
    ON base_batch (tenant_id, expiry_date) WHERE deleted = false;

-- 入库明细带批次属性：没有效期录入，FEFO 就没有数据可用，等于摆设
-- 三列都可空：不清楚效期的批次照样能收（建档后效期为空，FEFO 时排最后，也不阻止出库）
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS supplier_batch_no VARCHAR(64);
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS production_date DATE;
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS expiry_date DATE;

-- 权限：批次档案（菜单 126 / 编辑 127 / 删除 128），id 从 126 起（M15 用到 125）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 126, 21, '批次档案', 'base:batch', 'MENU', '/base/batches', 0
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 126 OR code = 'base:batch');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 127, 126, '新增/修改批次', 'base:batch:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 127 OR code = 'base:batch:edit');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 128, 126, '删除批次', 'base:batch:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 128 OR code = 'base:batch:delete');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 126 AND 128
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
