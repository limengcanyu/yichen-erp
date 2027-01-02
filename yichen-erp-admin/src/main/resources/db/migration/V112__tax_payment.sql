-- ============================================
-- V112: 税款缴纳（增值税月末结转 + 增值税与附加税缴纳 + 附加税率配置，M149）
-- 设计见 docs/tax-payment-design.md
--
-- 动机：M148 计提完附加税就断了链——2221-03/04/05 只增不减；增值税连「转出未交」都没有，
--   2221-01/02 是年度累计口径，真去银行缴 234 时账上没有任何科目能承接（借 2221-02 会把
--   M147 申报底稿的销项净冲小）。
-- 口径：月末把 2221-01/02 轧差转入新科目 2221-06 未交增值税（D2/D3），缴纳单按科目余额
--       驱动、借 2221-06 + 2221-03/04/05 / 贷 1001|1002（D5）；附加税率落一张单行租户配置表（D8）。
-- ============================================

-- ---------------------------------------------------------------- 增值税月末结转单（期间唯一）
CREATE TABLE fin_vat_transfer (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,
    period              VARCHAR(7)    NOT NULL,           -- yyyy-MM
    as_of_date          DATE          NOT NULL,           -- 结转日 = 期间月末（已关账则拒绝）
    output_net          DECIMAL(18,4) NOT NULL DEFAULT 0, -- 取 M147 底稿的销项净额（D4）
    input_net           DECIMAL(18,4) NOT NULL DEFAULT 0, -- 取 M147 底稿的进项净额（D4）
    payable             DECIMAL(18,4) NOT NULL DEFAULT 0, -- output_net − input_net，负数为留抵
    credit_amount       DECIMAL(18,4) NOT NULL DEFAULT 0, -- 转入 2221-06 的额度：正数贷未交、负数借留抵
    voucher_id          BIGINT,
    status              VARCHAR(16)   NOT NULL DEFAULT 'POSTED',
    reversed_voucher_id BIGINT,
    reversed_date       DATE,
    remark              VARCHAR(500),
    version             INTEGER       DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE fin_vat_transfer IS '增值税月末结转单（M149）：把 2221-01/02 轧差转入 2221-06 未交增值税';
COMMENT ON COLUMN fin_vat_transfer.output_net IS '销项净额，取同期 M147 申报底稿，不重算（D4：两处算法必然分叉）';
COMMENT ON COLUMN fin_vat_transfer.payable IS 'output_net − input_net；正数 = 应交未交，负数 = 留抵（转入 2221-06 借方）';
COMMENT ON COLUMN fin_vat_transfer.credit_amount IS '记入 2221-06 的额度：正数贷方（未交），负数借方（留抵），0 时不出凭证';

CREATE UNIQUE INDEX uk_fin_vat_transfer_doc ON fin_vat_transfer (doc_no);
-- 同期间只允许一张有效结转单（坑 25：靠部分唯一索引，不靠先查后插）
CREATE UNIQUE INDEX uk_fin_vat_transfer_period ON fin_vat_transfer (tenant_id, period)
    WHERE status = 'POSTED' AND deleted = FALSE;
CREATE INDEX idx_fin_vat_transfer_period ON fin_vat_transfer (tenant_id, period, status);

-- ---------------------------------------------------------------- 税款缴纳单（同期间可多次：分次缴款是常态）
CREATE TABLE fin_tax_payment (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,
    period              VARCHAR(7)    NOT NULL,           -- 所属期间，仅用于归类与页面筛选
    pay_date            DATE          NOT NULL,           -- 缴款日 = 凭证日期
    pay_method          VARCHAR(16)   NOT NULL DEFAULT 'BANK', -- CASH（1001）/ BANK（1002）
    vat_amount          DECIMAL(18,4) NOT NULL DEFAULT 0, -- 增值税部分，冲 2221-06
    city_tax            DECIMAL(18,4) NOT NULL DEFAULT 0, -- 城建税，冲 2221-03
    edu_tax             DECIMAL(18,4) NOT NULL DEFAULT 0, -- 教育费附加，冲 2221-04
    local_edu_tax       DECIMAL(18,4) NOT NULL DEFAULT 0, -- 地方教育附加，冲 2221-05
    total_amount        DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_id          BIGINT,
    status              VARCHAR(16)   NOT NULL DEFAULT 'POSTED',
    reversed_voucher_id BIGINT,
    reversed_date       DATE,
    remark              VARCHAR(500),
    version             INTEGER       DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN       DEFAULT FALSE,
    CONSTRAINT ck_fin_tax_payment_method CHECK (pay_method IN ('CASH', 'BANK'))
);
COMMENT ON TABLE fin_tax_payment IS '税款缴纳单（M149）：借 2221-06 + 2221-03/04/05 / 贷 1001|1002';
COMMENT ON COLUMN fin_tax_payment.period IS '所属期间（页面归类用）；缴款日期可与期间不同（次月缴上月是常态）';
COMMENT ON COLUMN fin_tax_payment.vat_amount IS '按 2221-06 贷方余额驱动，本次金额不得超过余额（D5）';
COMMENT ON COLUMN fin_tax_payment.total_amount IS '四项之和；四项全为 0 直接拒（10001，坑 35/60）';

CREATE UNIQUE INDEX uk_fin_tax_payment_doc ON fin_tax_payment (doc_no);
CREATE INDEX idx_fin_tax_payment_period ON fin_tax_payment (tenant_id, period, status);

-- ---------------------------------------------------------------- 附加税率配置（单行/租户，D8）
CREATE TABLE fin_surcharge_rate (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT        NOT NULL,
    doc_no          VARCHAR(32)   NOT NULL DEFAULT 'SURCHARGE-RATE', -- BaseEntity 映射列（坑 15）
    city_rate       DECIMAL(9,6)  NOT NULL DEFAULT 0.070000,
    edu_rate        DECIMAL(9,6)  NOT NULL DEFAULT 0.030000,
    local_edu_rate  DECIMAL(9,6)  NOT NULL DEFAULT 0.020000,
    status          VARCHAR(16)   NOT NULL DEFAULT 'ENABLED', -- BaseEntity 映射列（坑 15：实体继承了就得有）
    remark          VARCHAR(500),
    version         INTEGER       DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE fin_surcharge_rate IS '附加税费率配置（M149，单行/租户）：只影响计提的默认值，不改「税率落单据快照」这条';
COMMENT ON COLUMN fin_surcharge_rate.city_rate IS '城建税默认税率：市区 0.07 / 县城与镇 0.05 / 其他 0.01';

CREATE UNIQUE INDEX uk_fin_surcharge_rate_tenant ON fin_surcharge_rate (tenant_id) WHERE deleted = FALSE;

-- ---------------------------------------------------------------- 新科目 2221-06（动态取号，坑 48/56；tenant_id 写 1，坑 205）
INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-06', '应交增值税-未交增值税',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-06' AND deleted = FALSE);

-- ---------------------------------------------------------------- 权限（一行一条 + 动态取号，坑 48/56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1), 0),
       '税款缴纳', 'fin:tax-payment', 'MENU', '/finance/tax-payment', 70
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:tax-payment' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:tax-payment' AND deleted = FALSE LIMIT 1), 0),
       '缴纳税款', 'fin:tax-payment:post', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:tax-payment:post' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:tax-payment', 'fin:tax-payment:post')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
