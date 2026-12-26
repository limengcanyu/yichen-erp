-- ============================================
-- V89: 应收收款排程与批量收款（M102）
--
-- 见 docs/receipt-run-design.md。
-- 与 M101（V88 付款批）对称：一个收款批 = 一个客户 + 一种收款方式 + 一天（D1），整批只出 1 张凭证（D2）。
-- 核销留痕仍逐张应收落 fin_settlement（账龄重放 / 催收承诺判定 / 信用敞口都按它工作，D3）。
--
-- 本轮给 fin_settlement 加 batch_type：M101 只有 batch_id，靠 settle_type 能推断批种；
-- 进来第二种批之后「一个字段承载两类批」会让作废守卫退化成靠方向猜（D4），
-- 因此显式标注来源并回填 M101 已有行。
--
-- 号段：权限不写死 id，逐条 INSERT + (MAX(id)+1) 动态取（坑 48 / 坑 56）。
-- ============================================

CREATE TABLE fin_receipt_run (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT        NOT NULL,
    doc_no          VARCHAR(32),
    customer_id     BIGINT        NOT NULL,
    method          VARCHAR(16)   NOT NULL,
    receipt_date    DATE          NOT NULL,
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

CREATE UNIQUE INDEX uk_fin_receipt_run_doc_no ON fin_receipt_run (tenant_id, doc_no);
CREATE INDEX idx_fin_receipt_run_customer ON fin_receipt_run (tenant_id, customer_id, receipt_date);

CREATE TABLE fin_receipt_run_item (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    run_id              BIGINT        NOT NULL,
    receivable_id       BIGINT        NOT NULL,
    receivable_doc_no   VARCHAR(32),
    due_date            DATE,
    unsettled_amount    DECIMAL(18, 4),
    amount              DECIMAL(18, 4) NOT NULL,
    -- BaseEntity 的通用列（坑 15：继承 BaseEntity 的表必须先对一遍 DDL 列）。明细行不发号、不流转。
    doc_no              VARCHAR(32),
    status              VARCHAR(16),
    remark              VARCHAR(255),
    version             INTEGER       NOT NULL DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP,
    deleted             BOOLEAN       NOT NULL DEFAULT FALSE
);

CREATE UNIQUE INDEX uk_fin_receipt_run_item ON fin_receipt_run_item (tenant_id, run_id, receivable_id);
CREATE INDEX idx_fin_receipt_run_item_receivable ON fin_receipt_run_item (tenant_id, receivable_id);

-- 批种显式化：付款批 / 收款批（D4）。历史行（M101 起的付款批核销）回填 PAYMENT_RUN。
ALTER TABLE fin_settlement ADD COLUMN batch_type VARCHAR(16);
UPDATE fin_settlement SET batch_type = 'PAYMENT_RUN' WHERE batch_id IS NOT NULL AND batch_type IS NULL;
CREATE INDEX idx_fin_settlement_batch_type ON fin_settlement (tenant_id, batch_type, batch_id);

-- 权限：208 / 209（当前 max(id)=207，动态取号）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '收款排程', 'fin:receipt-run:view', 'MENU', '/finance/receipt-run', 63
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:receipt-run:view' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '收款批执行', 'fin:receipt-run:manage', 'BUTTON', NULL, 64
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:receipt-run:manage' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:receipt-run:view', 'fin:receipt-run:manage')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
