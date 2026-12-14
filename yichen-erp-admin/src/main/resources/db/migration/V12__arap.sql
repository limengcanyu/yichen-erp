-- ============================================
-- V12: 应收应付雏形 + 核销流水
--      所有表严格包含 BaseEntity 全套字段：
--      id, tenant_id, doc_no, status, version, created_by, created_time,
--      updated_by, updated_time, deleted, remark
-- ============================================

-- 1. 应收账款：销售出库审核时按收入金额生成
CREATE TABLE fin_receivable (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),
    customer_id    BIGINT NOT NULL,
    biz_type       VARCHAR(40) NOT NULL,          -- SALES_DELIVERY
    biz_id         BIGINT NOT NULL,
    biz_no         VARCHAR(32),
    amount         DECIMAL(18,4) NOT NULL,        -- 应收金额
    settled_amount DECIMAL(18,4) DEFAULT 0,       -- 已核销金额
    due_date       DATE,
    status         VARCHAR(16) DEFAULT 'OPEN',    -- OPEN / PARTIAL / SETTLED
    version        INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_fin_receivable_biz ON fin_receivable (tenant_id, biz_type, biz_id) WHERE deleted = FALSE;
CREATE INDEX idx_fin_receivable_customer ON fin_receivable (customer_id);
CREATE INDEX idx_fin_receivable_status ON fin_receivable (tenant_id, status);

-- 2. 应付账款：采购入库审核时按入库金额生成
CREATE TABLE fin_payable (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),
    supplier_id    BIGINT NOT NULL,
    biz_type       VARCHAR(40) NOT NULL,          -- PURCHASE_RECEIVE
    biz_id         BIGINT NOT NULL,
    biz_no         VARCHAR(32),
    amount         DECIMAL(18,4) NOT NULL,
    settled_amount DECIMAL(18,4) DEFAULT 0,
    due_date       DATE,
    status         VARCHAR(16) DEFAULT 'OPEN',
    version        INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_fin_payable_biz ON fin_payable (tenant_id, biz_type, biz_id) WHERE deleted = FALSE;
CREATE INDEX idx_fin_payable_supplier ON fin_payable (supplier_id);
CREATE INDEX idx_fin_payable_status ON fin_payable (tenant_id, status);

-- 3. 核销流水：每次收款/付款留痕，便于追溯
CREATE TABLE fin_settlement (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    settle_type  VARCHAR(16) NOT NULL,   -- RECEIVE / PAY
    target_id    BIGINT NOT NULL,        -- receivable.id / payable.id
    amount       DECIMAL(18,4) NOT NULL,
    settle_date  DATE NOT NULL,
    method       VARCHAR(32),            -- CASH / BANK / OTHER
    status       VARCHAR(16) DEFAULT 'NORMAL',
    version      INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_fin_settlement_target ON fin_settlement (settle_type, target_id);

-- 4. 权限（ID 段 105-107，挂在 100 财务凭证下）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(105, 100, '应收账款',  'fin:receivable', 'MENU',   '/finance/receivables', 2),
(106, 100, '应付账款',  'fin:payable',    'MENU',   '/finance/payables',    3),
(107, 100, '往来核销',  'fin:settle',     'BUTTON', NULL,                   4);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 8000 + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 105 AND 107 AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
