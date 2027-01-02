-- ============================================
-- V113: 企业所得税季度预缴（M150）
-- 设计见 docs/income-tax-design.md
--
-- 动机：M149 之后流转税（增值税 + 附加）在账务侧闭环了，但企业所得税整块是空的——
--   fin_account 里 6801 所得税费用是 V59 种下的「空格子」（fin_voucher_line 里 0 条分录），
--   2221 下面没有 07 应交所得税，全库没有任何所得税单据；利润表「减：所得税费用」行
--   永远 0、净利润 = 利润总额。企业每季去税局预缴时只能手录凭证，且没有任何单据能回答
--   「这个季度该预缴多少、已经预缴了多少」。
-- 口径：基数取利润表「三、利润总额」本年累计（D1），应纳税额 = max(0, 利润) × 税率（D3），
--       本次应预缴 = 年累计应纳 − 年内已预缴（D4）；缴纳复用 fin_tax_payment 加第五项（D7）。
-- ============================================

-- ---------------------------------------------------------------- 企业所得税季度预缴单（季度唯一）
CREATE TABLE fin_income_tax (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,
    period              VARCHAR(7)    NOT NULL,           -- 季末月 yyyy-MM（03/06/09/12），页面归类用
    quarter             VARCHAR(7)    NOT NULL,           -- 季度 yyyyQn（2027Q1），唯一键用它
    as_of_date          DATE          NOT NULL,           -- min(季末月末, 今天)：月中预缴不写未来凭证
    year_profit         DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本年累计利润总额，取利润表「三、利润总额」
    tax_rate            DECIMAL(9,6)  NOT NULL DEFAULT 0.250000, -- 税率快照（小微可改，D5）
    tax_amount          DECIMAL(18,4) NOT NULL DEFAULT 0, -- 年累计应纳税额 = max(0, year_profit) × tax_rate
    provisioned_before  DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本年已预缴累计（有效预缴单合计，D4）
    current_amount      DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本次应预缴 = tax_amount − provisioned_before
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
COMMENT ON TABLE fin_income_tax IS '企业所得税季度预缴单（M150）：借 6801 所得税费用 / 贷 2221-07 应交企业所得税';
COMMENT ON COLUMN fin_income_tax.quarter IS '季度 yyyyQn；同季度只允许一张有效单（部分唯一索引，坑 25）';
COMMENT ON COLUMN fin_income_tax.year_profit IS '本年累计（1 月 1 日 → min(季末, 今天)）利润总额，取利润表不重算（D1/坑 62）';
COMMENT ON COLUMN fin_income_tax.current_amount IS '本次应预缴：季度预缴按「累计 − 已预缴」，不是「本季利润 × 税率」（D4）';

CREATE UNIQUE INDEX uk_fin_income_tax_doc ON fin_income_tax (doc_no);
CREATE UNIQUE INDEX uk_fin_income_tax_quarter ON fin_income_tax (tenant_id, quarter)
    WHERE status = 'POSTED' AND deleted = FALSE;
CREATE INDEX idx_fin_income_tax_quarter ON fin_income_tax (tenant_id, quarter, status);

-- ---------------------------------------------------------------- 缴纳单加第五项（D7：一个缴纳入口）
ALTER TABLE fin_tax_payment ADD COLUMN income_tax_amount DECIMAL(18,4) NOT NULL DEFAULT 0;
COMMENT ON COLUMN fin_tax_payment.income_tax_amount IS '企业所得税部分（M150 加）：冲 2221-07；与增值税/附加同列一张缴纳单';

-- ---------------------------------------------------------------- 新科目 2221-07（动态取号，坑 48/56；tenant_id 写 1，坑 205）
INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-07', '应交企业所得税',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-07' AND deleted = FALSE);

-- ---------------------------------------------------------------- 权限（一行一条 + 动态取号，坑 48/56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1), 0),
       '企业所得税', 'fin:income-tax', 'MENU', '/finance/income-tax', 71
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:income-tax' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:income-tax' AND deleted = FALSE LIMIT 1), 0),
       '所得税预缴', 'fin:income-tax:post', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:income-tax:post' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:income-tax', 'fin:income-tax:post')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
