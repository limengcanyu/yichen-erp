-- ============================================
-- V3: 基础资料（物料 / 客户 / 供应商）
-- ============================================

-- 物料
CREATE TABLE base_material (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    category     VARCHAR(64),
    unit         VARCHAR(32),
    spec         VARCHAR(128),
    purchase_price DECIMAL(18,4) DEFAULT 0,
    sale_price     DECIMAL(18,4) DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_material_code ON base_material (tenant_id, code) WHERE deleted = FALSE;
COMMENT ON TABLE base_material IS '物料';

-- 客户
CREATE TABLE base_customer (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    contact      VARCHAR(64),
    phone        VARCHAR(32),
    email        VARCHAR(128),
    address      VARCHAR(256),
    credit_limit DECIMAL(18,4) DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_customer_code ON base_customer (tenant_id, code) WHERE deleted = FALSE;
COMMENT ON TABLE base_customer IS '客户';

-- 供应商
CREATE TABLE base_supplier (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    contact      VARCHAR(64),
    phone        VARCHAR(32),
    email        VARCHAR(128),
    address      VARCHAR(256),
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_supplier_code ON base_supplier (tenant_id, code) WHERE deleted = FALSE;
COMMENT ON TABLE base_supplier IS '供应商';
