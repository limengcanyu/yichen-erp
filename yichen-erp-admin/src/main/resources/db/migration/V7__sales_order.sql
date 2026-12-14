-- ============================================
-- V7: 销售订单 + 销售出库（对称采购线）
-- 状态机: DRAFT -> SUBMITTED -> APPROVED / REJECTED; APPROVED -> CLOSED
-- 出库: 审核时扣减库存（InventoryService.decrease），库存不足返回 30001
-- ============================================

-- 销售订单头
CREATE TABLE sales_order (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    customer_id  BIGINT NOT NULL,
    order_date   DATE NOT NULL,
    total_amount DECIMAL(18,4) DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'DRAFT',   -- DRAFT/SUBMITTED/APPROVED/REJECTED/CLOSED
    auditor_id   BIGINT,
    audit_time   TIMESTAMP,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sales_order_doc_no ON sales_order (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_sales_order_customer ON sales_order (customer_id);
CREATE INDEX idx_sales_order_status ON sales_order (tenant_id, status);
COMMENT ON TABLE sales_order IS '销售订单头';

-- 销售订单明细
CREATE TABLE sales_order_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    order_id     BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL,
    price        DECIMAL(18,4) DEFAULT 0,
    amount       DECIMAL(18,4) DEFAULT 0,
    delivered_qty DECIMAL(18,4) DEFAULT 0,
    row_status   VARCHAR(16) DEFAULT 'NORMAL',
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_sales_order_item_order ON sales_order_item (order_id);
COMMENT ON TABLE sales_order_item IS '销售订单明细';

-- 销售出库单头
CREATE TABLE sales_delivery (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    order_id     BIGINT NOT NULL,            -- 来源销售订单
    customer_id  BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL,
    delivery_date DATE NOT NULL,
    total_qty    DECIMAL(18,4) DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'DRAFT', -- DRAFT / APPROVED
    auditor_id   BIGINT,
    audit_time   TIMESTAMP,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sales_delivery_doc_no ON sales_delivery (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_sales_delivery_order ON sales_delivery (order_id);
COMMENT ON TABLE sales_delivery IS '销售出库单头';

-- 销售出库单行
CREATE TABLE sales_delivery_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    delivery_id  BIGINT NOT NULL,
    order_item_id BIGINT NOT NULL,           -- 来源销售订单行
    material_id  BIGINT NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL,     -- 本次出库数量
    price        DECIMAL(18,4) DEFAULT 0,
    amount       DECIMAL(18,4) DEFAULT 0,
    row_status   VARCHAR(16) DEFAULT 'NORMAL',
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_sales_delivery_item_head ON sales_delivery_item (delivery_id);
COMMENT ON TABLE sales_delivery_item IS '销售出库单行';

-- 权限：销售订单 / 销售出库单（挂在 23 销售管理下）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(80, 23, '销售订单',       'sales:order',           'MENU',   '/sales/orders', 1),
(81, 80, '新增/修改订单',  'sales:order:edit',      'BUTTON', NULL, 1),
(82, 80, '删除订单',       'sales:order:delete',    'BUTTON', NULL, 2),
(83, 80, '提交订单',       'sales:order:submit',    'BUTTON', NULL, 3),
(84, 80, '审核/驳回订单',  'sales:order:audit',     'BUTTON', NULL, 4),
(85, 80, '关闭订单',       'sales:order:close',     'BUTTON', NULL, 5),
(86, 23, '销售出库单',     'sales:delivery',           'MENU',   '/sales/deliveries', 2),
(87, 86, '新增出库单',     'sales:delivery:edit',      'BUTTON', NULL, 1),
(88, 86, '审核出库单',     'sales:delivery:audit',     'BUTTON', NULL, 2),
(89, 86, '删除出库单',     'sales:delivery:delete',    'BUTTON', NULL, 3);

-- ADMIN 角色获得新权限
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 6000 + p.id, 1, p.id
FROM sys_permission p
WHERE (p.code LIKE 'sales:%') AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
