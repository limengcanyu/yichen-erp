-- ============================================
-- V11: 财务凭证自动记账
--      fin_account 会计科目 / fin_voucher 凭证头 / fin_voucher_line 分录行
--      所有业务表严格包含 BaseEntity 全套字段：
--      id, tenant_id, doc_no, status, version, created_by, created_time,
--      updated_by, updated_time, deleted, remark
-- ============================================

-- 1. 会计科目（MVP 固定 5 个科目，后续可做科目维护页）
CREATE TABLE fin_account (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    code         VARCHAR(32) NOT NULL,
    name         VARCHAR(100) NOT NULL,
    category     VARCHAR(20) NOT NULL,    -- ASSET / LIABILITY / INCOME / EXPENSE
    doc_no       VARCHAR(32),
    status       VARCHAR(16) DEFAULT 'ENABLED',
    version      INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_fin_account_code ON fin_account (tenant_id, code) WHERE deleted = FALSE;

INSERT INTO fin_account (id, tenant_id, code, name, category) VALUES
(1, 1, '1405', '库存商品',   'ASSET'),
(2, 1, '2202', '应付账款',   'LIABILITY'),
(3, 1, '1122', '应收账款',   'ASSET'),
(4, 1, '6001', '主营业务收入', 'INCOME'),
(5, 1, '6401', '主营业务成本', 'EXPENSE');

-- 2. 记账凭证头：biz_type + biz_id 唯一，防止同一业务单重复记账
CREATE TABLE fin_voucher (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32) NOT NULL,
    voucher_date  DATE NOT NULL,
    biz_type      VARCHAR(40) NOT NULL,          -- PURCHASE_RECEIVE / SALES_DELIVERY
    biz_id        BIGINT NOT NULL,
    biz_no        VARCHAR(32),
    total_debit   DECIMAL(18,4) DEFAULT 0,
    total_credit  DECIMAL(18,4) DEFAULT 0,
    auditor_id    BIGINT,
    audit_time    TIMESTAMP,
    status        VARCHAR(16) DEFAULT 'POSTED',  -- POSTED / VOID
    version       INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_fin_voucher_doc_no ON fin_voucher (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE UNIQUE INDEX uk_fin_voucher_biz ON fin_voucher (tenant_id, biz_type, biz_id) WHERE deleted = FALSE;
CREATE INDEX idx_fin_voucher_date ON fin_voucher (tenant_id, voucher_date);

-- 3. 分录行：借方/贷方金额二选一（另一为 0），合计必须相等
CREATE TABLE fin_voucher_line (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32),
    voucher_id    BIGINT NOT NULL,
    line_no       INT NOT NULL,
    summary       VARCHAR(200),
    subject_code  VARCHAR(32) NOT NULL,
    subject_name  VARCHAR(100) NOT NULL,
    debit_amount  DECIMAL(18,4) DEFAULT 0,
    credit_amount DECIMAL(18,4) DEFAULT 0,
    status        VARCHAR(16) DEFAULT 'NORMAL',
    version       INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE INDEX idx_fin_voucher_line_voucher ON fin_voucher_line (voucher_id);
CREATE INDEX idx_fin_voucher_line_subject ON fin_voucher_line (subject_code);

-- 4. 权限（ID 段 100-104，挂在 20 业务管理下）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(100, 23, '财务凭证',   'fin:voucher',       'MENU',   '/finance/vouchers',      4),
(101, 100, '冲销凭证',  'fin:voucher:void',  'BUTTON', NULL, 1),
(102, 23, '科目余额表', 'fin:report',        'MENU',   '/finance/balance',       5);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 7000 + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 100 AND 102 AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
