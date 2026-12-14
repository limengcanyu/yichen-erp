-- ============================================
-- V5: 库存 MVP（仓库 / 库存台账 / 库存流水 / 采购入库单）
-- 闭环: 采购订单审核 -> 生成入库单 -> 入库审核 -> 库存台账+流水 -> 回写订单已收数量
-- ============================================

-- 仓库基础资料
CREATE TABLE base_warehouse (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    address      VARCHAR(256),
    manager      VARCHAR(64),
    phone        VARCHAR(32),
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_warehouse_code ON base_warehouse (tenant_id, code) WHERE deleted = FALSE;
COMMENT ON TABLE base_warehouse IS '仓库';

-- 初始仓库（租户 1）
INSERT INTO base_warehouse (id, tenant_id, code, name, address, status)
VALUES (1, 1, 'WH01', '主仓库', '公司主库', 'ENABLED');

-- 库存台账（每个物料+仓库+批次一行；MVP 批次固定 DEFAULT）
CREATE TABLE inv_stock (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    material_id  BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL,
    batch_no     VARCHAR(64) DEFAULT 'DEFAULT',
    quantity     DECIMAL(18,4) DEFAULT 0,    -- 可用数量
    locked_qty   DECIMAL(18,4) DEFAULT 0,    -- 锁定数量
    cost_price   DECIMAL(18,4) DEFAULT 0,    -- 移动加权平均成本
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_inv_stock ON inv_stock (tenant_id, material_id, warehouse_id, batch_no) WHERE deleted = FALSE;
CREATE INDEX idx_inv_stock_material ON inv_stock (material_id);
COMMENT ON TABLE inv_stock IS '库存台账';

-- 库存流水（每次出入库都留痕，正数入、负数出）
CREATE TABLE inv_transaction (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    material_id  BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL,
    batch_no     VARCHAR(64) DEFAULT 'DEFAULT',
    trans_type   VARCHAR(16) NOT NULL,       -- PUR_IN / PUR_RETURN / SALE_OUT / OTHER_IN / OTHER_OUT
    biz_type     VARCHAR(32),               -- 来源单据类型：PURCHASE_RECEIVE 等
    biz_id       BIGINT,
    biz_no       VARCHAR(32),               -- 来源单据号
    quantity     DECIMAL(18,4) NOT NULL,    -- 正数入库、负数出库
    cost_amount  DECIMAL(18,4) DEFAULT 0,
    balance_qty  DECIMAL(18,4) DEFAULT 0,   -- 变动后结存
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_inv_trans_material ON inv_transaction (tenant_id, material_id, created_time);
CREATE INDEX idx_inv_trans_biz ON inv_transaction (biz_type, biz_id);
COMMENT ON TABLE inv_transaction IS '库存流水';

-- 采购入库单头
CREATE TABLE purchase_receive (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    order_id     BIGINT NOT NULL,            -- 来源采购订单
    supplier_id  BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL,
    receive_date DATE NOT NULL,
    total_qty    DECIMAL(18,4) DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'DRAFT', -- DRAFT / APPROVED
    auditor_id   BIGINT,
    audit_time   TIMESTAMP,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_purchase_receive_doc_no ON purchase_receive (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_purchase_receive_order ON purchase_receive (order_id);
COMMENT ON TABLE purchase_receive IS '采购入库单头';

-- 采购入库单行
CREATE TABLE purchase_receive_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    receive_id   BIGINT NOT NULL,
    order_item_id BIGINT NOT NULL,           -- 来源采购订单行
    material_id  BIGINT NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL,     -- 本次入库数量
    price        DECIMAL(18,4) DEFAULT 0,
    amount       DECIMAL(18,4) DEFAULT 0,
    row_status   VARCHAR(16) DEFAULT 'NORMAL',
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_purchase_receive_item_head ON purchase_receive_item (receive_id);
COMMENT ON TABLE purchase_receive_item IS '采购入库单行';

-- 采购订单行补「已收数量」
ALTER TABLE purchase_order_item ADD COLUMN received_qty DECIMAL(18,4) DEFAULT 0;

-- 权限：仓库 / 库存台账 / 采购入库单（挂在 20 业务管理下）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(70, 0,  '库存管理',           'inv:manage',          'MENU',   '/inventory',          3),
(71, 70, '库存台账',           'inv:stock',           'MENU',   '/inventory/stocks',   1),
(72, 70, '库存流水',           'inv:transaction',     'MENU',   '/inventory/transactions', 2),
(73, 70, '仓库管理',           'inv:warehouse',       'MENU',   '/inventory/warehouses', 3),
(74, 70, '库存调整',           'inv:stock:adjust',    'BUTTON', NULL, 4),
(75, 22, '采购入库单',         'purchase:receive',       'MENU',   '/purchase/receives',  2),
(76, 75, '新增入库单',         'purchase:receive:edit',  'BUTTON', NULL, 1),
(77, 75, '审核入库单',         'purchase:receive:audit', 'BUTTON', NULL, 2),
(78, 75, '删除入库单',         'purchase:receive:delete','BUTTON', NULL, 3);

-- ADMIN 角色获得新权限
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 4000 + p.id, 1, p.id
FROM sys_permission p
WHERE (p.code LIKE 'inv:%' OR p.code LIKE 'purchase:receive%') AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );

-- MES 集成角色补库存读取权限（物料齐套/库存占用需要读台账）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 5000 + p.id, r.id, p.id
FROM sys_permission p
CROSS JOIN sys_role r
WHERE r.code = 'MES_INTEGRATION'
  AND p.code IN ('inv:manage', 'inv:stock', 'inv:transaction')
  AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
  );
