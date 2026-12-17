-- M14 库存状态维度：非限制 / 质检 / 冻结（对标 SAP MARD 的 LABST / INSME / SPEME）
-- 采用「列式」：一行仍是「物料+仓库+批次」，三个状态各占一个数量列，成本在行上唯一，不会跨状态漂移

-- 1. 台账加两个状态数量列；quantity 语义收窄为非限制使用库存
ALTER TABLE inv_stock ADD COLUMN IF NOT EXISTS qc_qty      DECIMAL(18,4) DEFAULT 0;
ALTER TABLE inv_stock ADD COLUMN IF NOT EXISTS blocked_qty DECIMAL(18,4) DEFAULT 0;
COMMENT ON COLUMN inv_stock.quantity    IS '非限制使用库存（可用量，SAP LABST）';
COMMENT ON COLUMN inv_stock.qc_qty      IS '质检库存（SAP INSME），不参与可用量';
COMMENT ON COLUMN inv_stock.blocked_qty IS '冻结库存（SAP SPEME），不参与可用量';

-- 2. 流水记录本笔变动落在哪个状态
ALTER TABLE inv_transaction ADD COLUMN IF NOT EXISTS stock_status VARCHAR(16) DEFAULT 'UNRESTRICTED';
COMMENT ON COLUMN inv_transaction.stock_status IS '本笔变动落入的库存状态：UNRESTRICTED 非限制 / QC 质检 / BLOCKED 冻结';

-- 3. 日结快照：三状态分别留量（quantity 仍是非限制合计，周转口径不变）
ALTER TABLE inv_stock_daily ADD COLUMN IF NOT EXISTS qc_qty      DECIMAL(18,4) DEFAULT 0;
ALTER TABLE inv_stock_daily ADD COLUMN IF NOT EXISTS blocked_qty DECIMAL(18,4) DEFAULT 0;
COMMENT ON COLUMN inv_stock_daily.quantity    IS '日终结存数量（非限制使用库存，跨仓合计）';
COMMENT ON COLUMN inv_stock_daily.qc_qty      IS '日终结存质检库存（跨仓合计，不计入可用量）';
COMMENT ON COLUMN inv_stock_daily.blocked_qty IS '日终结存冻结库存（跨仓合计，不计入可用量）';

-- 4. 库存状态转移单（SAP 321/322/343/344 等移动类型的单据载体）
CREATE TABLE inv_status_transfer (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32) NOT NULL,
    status       VARCHAR(16) DEFAULT 'DRAFT',
    from_status  VARCHAR(16) NOT NULL,
    to_status    VARCHAR(16) NOT NULL,
    auditor_id   BIGINT,
    audit_time   TIMESTAMP,
    version      INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_inv_status_transfer_doc_no ON inv_status_transfer (tenant_id, doc_no);
CREATE INDEX idx_inv_status_transfer_status ON inv_status_transfer (tenant_id, status);
COMMENT ON TABLE inv_status_transfer IS '库存状态转移单（非限制/质检/冻结之间的数量迁移）';

CREATE TABLE inv_status_transfer_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),                     -- BaseEntity.docNo（明细不单独取号）
    transfer_id  BIGINT NOT NULL,
    line_no      INT,
    material_id  BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL,
    row_status   VARCHAR(16) DEFAULT 'NORMAL',   -- 明细行状态（与其它明细表一致）
    status       VARCHAR(16),                     -- BaseEntity.status（V10 起所有明细表都要有）
    version      INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_inv_status_transfer_item_head ON inv_status_transfer_item (transfer_id);
CREATE INDEX idx_inv_status_transfer_item_material ON inv_status_transfer_item (material_id);
COMMENT ON TABLE inv_status_transfer_item IS '库存状态转移单明细';

-- 5. 权限种子（id 接在现有 max=121 之后，先查真库确认；parent 70 = 库存管理）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 122, 70, '库存状态转移', 'inv:status', 'MENU', '/inventory/status-transfers', 6
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 122 OR code = 'inv:status');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 123, 122, '新增转移', 'inv:status:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 123 OR code = 'inv:status:edit');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 124, 122, '删除转移', 'inv:status:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 124 OR code = 'inv:status:delete');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 125, 122, '审核转移', 'inv:status:audit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 125 OR code = 'inv:status:audit');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 122 AND 125
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
