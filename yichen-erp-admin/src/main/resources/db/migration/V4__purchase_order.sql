-- ============================================
-- V4: 采购订单（单据头 + 明细行）
-- 状态机: DRAFT -> SUBMITTED -> APPROVED / REJECTED; APPROVED -> CLOSED
-- ============================================

-- 采购订单头
CREATE TABLE purchase_order (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    supplier_id  BIGINT NOT NULL,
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
CREATE UNIQUE INDEX uk_purchase_order_doc_no ON purchase_order (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_purchase_order_supplier ON purchase_order (supplier_id);
CREATE INDEX idx_purchase_order_status ON purchase_order (tenant_id, status);
COMMENT ON TABLE purchase_order IS '采购订单头';

-- 采购订单明细
CREATE TABLE purchase_order_item (
    id          BIGINT PRIMARY KEY,
    tenant_id   BIGINT NOT NULL DEFAULT 0,
    doc_no      VARCHAR(32),
    version     INT DEFAULT 0,
    order_id    BIGINT NOT NULL,
    material_id BIGINT NOT NULL,
    quantity    DECIMAL(18,4) NOT NULL,
    price       DECIMAL(18,4) DEFAULT 0,
    amount      DECIMAL(18,4) DEFAULT 0,
    row_status  VARCHAR(16) DEFAULT 'NORMAL',
    status      VARCHAR(16) DEFAULT 'ENABLED',
    created_by  BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by  BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted     BOOLEAN DEFAULT FALSE,
    remark      VARCHAR(500)
);
CREATE INDEX idx_purchase_order_item_order ON purchase_order_item (order_id);
CREATE INDEX idx_purchase_order_item_material ON purchase_order_item (material_id);
COMMENT ON TABLE purchase_order_item IS '采购订单明细';

-- 采购订单菜单权限（挂在 22 采购管理下）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(60, 22, '采购订单',       'purchase:order',        'MENU',   '/purchase/orders', 1),
(61, 60, '新增/修改订单',  'purchase:order:edit',   'BUTTON', NULL, 1),
(62, 60, '删除订单',       'purchase:order:delete', 'BUTTON', NULL, 2),
(63, 60, '提交订单',       'purchase:order:submit', 'BUTTON', NULL, 3),
(64, 60, '审核/驳回订单',  'purchase:order:audit',  'BUTTON', NULL, 4),
(65, 60, '关闭订单',       'purchase:order:close',  'BUTTON', NULL, 5);

-- ADMIN 角色（role_id=1）自动获得新权限
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 3000 + p.id, 1, p.id FROM sys_permission p WHERE p.code LIKE 'purchase:%' AND p.deleted = FALSE;
