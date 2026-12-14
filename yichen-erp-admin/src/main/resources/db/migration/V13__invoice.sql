-- ============================================
-- V13: 发票管理（销项开票 / 进项票登记）
--      发票关联应收/应付单，支持部分开票；本模块只做业务登记，
--      不对接税局，也不重复生成收入/成本凭证（出入库审核时已记账）。
-- ============================================

ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS invoiced_amount DECIMAL(18,4) DEFAULT 0;
ALTER TABLE fin_payable ADD COLUMN IF NOT EXISTS invoiced_amount DECIMAL(18,4) DEFAULT 0;

CREATE TABLE fin_invoice (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32) NOT NULL,
    invoice_type   VARCHAR(16) NOT NULL,          -- OUTPUT 销项 / INPUT 进项
    target_id      BIGINT NOT NULL,               -- receivable.id / payable.id
    source_no      VARCHAR(32),                   -- 来源出库单/入库单号
    partner_id     BIGINT NOT NULL,               -- customer_id / supplier_id
    invoice_no     VARCHAR(64),                   -- 税局发票号码，开票时必填
    invoice_title  VARCHAR(200),                  -- 发票抬头
    tax_no         VARCHAR(64),                   -- 纳税人识别号
    invoice_date   DATE,
    amount         DECIMAL(18,4) NOT NULL,
    issued_time    TIMESTAMP,
    void_time      TIMESTAMP,
    status         VARCHAR(16) DEFAULT 'DRAFT',   -- DRAFT / ISSUED / VOID
    version        INT DEFAULT 0,
    created_by     BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN DEFAULT FALSE,
    remark         VARCHAR(500),
    CONSTRAINT ck_fin_invoice_amount CHECK (amount > 0),
    CONSTRAINT ck_fin_invoice_type CHECK (invoice_type IN ('OUTPUT', 'INPUT'))
);
CREATE UNIQUE INDEX uk_fin_invoice_doc_no ON fin_invoice (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE UNIQUE INDEX uk_fin_invoice_no ON fin_invoice (tenant_id, invoice_type, invoice_no)
    WHERE deleted = FALSE AND invoice_no IS NOT NULL;
CREATE INDEX idx_fin_invoice_target ON fin_invoice (tenant_id, invoice_type, target_id);
CREATE INDEX idx_fin_invoice_status ON fin_invoice (tenant_id, status);

-- 权限 ID 段 108-110，挂在财务凭证（100）下
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(108, 100, '发票管理', 'fin:invoice',     'MENU',   '/finance/invoices', 6),
(109, 100, '发票开票', 'fin:invoice:issue', 'BUTTON', NULL,              1),
(110, 100, '发票作废', 'fin:invoice:void',  'BUTTON', NULL,              2);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 9000 + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 108 AND 110 AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
