-- ============================================
-- V88: 应付付款排程与批量付款（M101）
--
-- 见 docs/payment-run-design.md。
-- 核心取舍：一个付款批 = 一个供应商 + 一种付款方式 + 一天（D1），整批只出 1 张凭证（D2）。
-- 核销留痕仍逐张应付落 fin_settlement（账龄重放 / 核销明细 / 票据与预付校验都按它工作，D3），
-- 只把凭证归属上移到批次：fin_settlement 加 batch_id，批次内行不再各自出 PAYMENT 凭证。
--
-- 号段：权限不写死 id，逐条 INSERT + (MAX(id)+1) 动态取（坑 48 / 坑 56）。
-- ============================================

CREATE TABLE fin_payment_run (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT        NOT NULL,
    doc_no          VARCHAR(32),
    supplier_id     BIGINT        NOT NULL,
    method          VARCHAR(16)   NOT NULL,
    pay_date        DATE          NOT NULL,
    total_amount    DECIMAL(18, 4) NOT NULL DEFAULT 0,
    item_count      INTEGER       NOT NULL DEFAULT 0,
    status          VARCHAR(16)   NOT NULL DEFAULT 'DRAFT',
    voucher_id      BIGINT,
    voucher_no      VARCHAR(32),
    remark          VARCHAR(255),
    version         INTEGER       NOT NULL DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP,
    deleted         BOOLEAN       NOT NULL DEFAULT FALSE
);

CREATE UNIQUE INDEX uk_fin_payment_run_doc_no ON fin_payment_run (tenant_id, doc_no);
CREATE INDEX idx_fin_payment_run_supplier ON fin_payment_run (tenant_id, supplier_id, pay_date);

CREATE TABLE fin_payment_run_item (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL,
    run_id            BIGINT        NOT NULL,
    payable_id        BIGINT        NOT NULL,
    payable_doc_no    VARCHAR(32),
    due_date          DATE,
    unsettled_amount  DECIMAL(18, 4),
    amount            DECIMAL(18, 4) NOT NULL,
    -- BaseEntity 的通用列（坑 15：继承 BaseEntity 的表必须先对一遍 DDL 列，
    -- MyBatis-Plus 默认查询会把它们全部 SELECT 出来）。明细行不发号、不流转，只为列对齐。
    doc_no            VARCHAR(32),
    status            VARCHAR(16),
    remark            VARCHAR(255),
    version           INTEGER       NOT NULL DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP,
    deleted           BOOLEAN       NOT NULL DEFAULT FALSE
);

CREATE UNIQUE INDEX uk_fin_payment_run_item ON fin_payment_run_item (tenant_id, run_id, payable_id);
CREATE INDEX idx_fin_payment_run_item_payable ON fin_payment_run_item (tenant_id, payable_id);

-- 带 batch_id 的核销行：凭证由批次承担，单独作废被守卫拒绝（D4）
ALTER TABLE fin_settlement ADD COLUMN batch_id BIGINT;
CREATE INDEX idx_fin_settlement_batch ON fin_settlement (tenant_id, batch_id);

-- 权限：206 / 207（当前 max(id)=205，动态取号）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '付款排程', 'fin:payment-run:view', 'MENU', '/finance/payment-run', 61
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:payment-run:view' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '付款批执行', 'fin:payment-run:manage', 'BUTTON', NULL, 62
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:payment-run:manage' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:payment-run:view', 'fin:payment-run:manage')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
