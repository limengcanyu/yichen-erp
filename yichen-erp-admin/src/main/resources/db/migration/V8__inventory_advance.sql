-- ============================================
-- V8: 库存管理进阶 —— 安全库存预警 + 盘点单 + 调拨单
-- ============================================

-- 1. 库存台账补安全库存（预警线，0 表示不预警）
ALTER TABLE inv_stock ADD COLUMN safety_qty DECIMAL(18,4) DEFAULT 0;
COMMENT ON COLUMN inv_stock.safety_qty IS '安全库存（预警线），0 表示不预警';

-- 2. 盘点单（头）
CREATE TABLE inv_check (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32) NOT NULL,
    check_date    DATE NOT NULL,
    warehouse_id  BIGINT NOT NULL,
    status        VARCHAR(16) NOT NULL DEFAULT 'DRAFT',   -- DRAFT / APPROVED
    auditor_id    BIGINT,
    audit_time    TIMESTAMP,
    total_book_qty  DECIMAL(18,4) DEFAULT 0,              -- 账面合计
    total_real_qty  DECIMAL(18,4) DEFAULT 0,              -- 实盘合计
    total_diff_qty  DECIMAL(18,4) DEFAULT 0,              -- 差异合计（实盘-账面）
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_inv_check_doc_no ON inv_check (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_inv_check_warehouse ON inv_check (warehouse_id);
CREATE INDEX idx_inv_check_status ON inv_check (tenant_id, status);

-- 3. 盘点单（行）：创建时快照账面数量，审核时按差异修正台账
CREATE TABLE inv_check_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    check_id     BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    book_qty     DECIMAL(18,4) DEFAULT 0,   -- 创建时快照的账面数量
    real_qty     DECIMAL(18,4) NOT NULL,    -- 实盘数量
    diff_qty     DECIMAL(18,4) DEFAULT 0,   -- 差异 = 实盘 - 账面
    price        DECIMAL(18,4) DEFAULT 0,   -- 快照时的成本单价（盘盈入账用）
    amount       DECIMAL(18,4) DEFAULT 0,   -- 差异金额 = diff * price
    row_status   VARCHAR(16) DEFAULT 'NORMAL',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_inv_check_item_check ON inv_check_item (check_id);

-- 4. 调拨单（头）
CREATE TABLE inv_transfer (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT NOT NULL DEFAULT 0,
    doc_no             VARCHAR(32) NOT NULL,
    transfer_date      DATE NOT NULL,
    from_warehouse_id  BIGINT NOT NULL,
    to_warehouse_id    BIGINT NOT NULL,
    status             VARCHAR(16) NOT NULL DEFAULT 'DRAFT',  -- DRAFT / APPROVED
    auditor_id         BIGINT,
    audit_time         TIMESTAMP,
    total_qty          DECIMAL(18,4) DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_inv_transfer_doc_no ON inv_transfer (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_inv_transfer_from ON inv_transfer (from_warehouse_id);
CREATE INDEX idx_inv_transfer_status ON inv_transfer (tenant_id, status);

-- 5. 调拨单（行）：审核时从调出仓扣（按源仓成本结转）、调入仓加
CREATE TABLE inv_transfer_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    transfer_id  BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL,
    price        DECIMAL(18,4) DEFAULT 0,   -- 源仓成本单价（结转）
    row_status   VARCHAR(16) DEFAULT 'NORMAL',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_inv_transfer_item_transfer ON inv_transfer_item (transfer_id);

-- 6. 权限（ID 段 90-98，挂在 70 库存管理下）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(90, 70, '库存盘点',        'inv:check',         'MENU',   '/inventory/checks',    5),
(91, 90, '新增/修改盘点',   'inv:check:edit',    'BUTTON', NULL, 1),
(92, 90, '删除盘点',        'inv:check:delete',  'BUTTON', NULL, 2),
(93, 90, '审核盘点',        'inv:check:audit',   'BUTTON', NULL, 3),
(94, 70, '库存调拨',        'inv:transfer',      'MENU',   '/inventory/transfers', 6),
(95, 94, '新增调拨',        'inv:transfer:edit',   'BUTTON', NULL, 1),
(96, 94, '删除调拨',        'inv:transfer:delete', 'BUTTON', NULL, 2),
(97, 94, '审核调拨',        'inv:transfer:audit',  'BUTTON', NULL, 3),
(98, 70, '安全库存设置',    'inv:stock:safety',  'BUTTON', NULL, 7);

-- ADMIN 角色获得新权限（避免与 V5/V7 已授权冲突）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 6000 + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 90 AND 98 AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
