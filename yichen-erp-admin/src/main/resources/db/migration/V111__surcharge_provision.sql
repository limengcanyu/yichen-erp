-- ============================================
-- V111: 附加税费计提（城建税 / 教育费附加 / 地方教育附加，M148）
-- 设计见 docs/surcharge-provision-design.md
--
-- 动机：M147 已能算出「本期应纳增值税」（/finance/vat-filing），但算出来之后没有下游：
--   6403 税金及附加在 V59 就种下了、fin_voucher_line 里却零行发生额；
--   2221 下只有 2221-01 进项 / 2221-02 销项，没有三个附加税应交子科目；
--   关账清单 14 项里也没有任何附加税检查项。
-- 口径：基数 = M147 的应纳额正数部分（D1）；税率落单据快照（D2）；
--       一张单 = 借 6403 合计 + 贷 2221-03/04/05（D3）；期间唯一 + 反计提换 bizType（D4）。
-- ============================================

CREATE TABLE fin_surcharge_provision (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,           -- BaseEntity 映射列（坑 15）
    period              VARCHAR(7)    NOT NULL,           -- yyyy-MM
    as_of_date          DATE          NOT NULL,           -- 计提基准日 = 凭证日期
    base_amount         DECIMAL(18,4) NOT NULL DEFAULT 0, -- 应纳增值税额（正数），D1
    -- 三项税率与税额的快照（D2）：事后必须能复现「当时按哪几个点算出来的」
    city_rate           DECIMAL(9,6)  NOT NULL DEFAULT 0, -- 城建税，0.07 / 0.05 / 0.01
    city_tax            DECIMAL(18,4) NOT NULL DEFAULT 0,
    edu_rate            DECIMAL(9,6)  NOT NULL DEFAULT 0, -- 教育费附加，0.03
    edu_tax             DECIMAL(18,4) NOT NULL DEFAULT 0,
    local_edu_rate      DECIMAL(9,6)  NOT NULL DEFAULT 0, -- 地方教育附加，0.02
    local_edu_tax       DECIMAL(18,4) NOT NULL DEFAULT 0,
    total_amount        DECIMAL(18,4) NOT NULL DEFAULT 0, -- 三项之和（分项各自取整到分后再相加，D3）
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
COMMENT ON TABLE fin_surcharge_provision IS '附加税费计提单（M148）：按应纳增值税计提城建税 / 教育费附加 / 地方教育附加';
COMMENT ON COLUMN fin_surcharge_provision.base_amount IS '计税基数 = 同期 M147 申报底稿的应纳增值税额（payable 正数部分），不重算（D1）';
COMMENT ON COLUMN fin_surcharge_provision.city_rate IS '城市维护建设税率快照：市区 0.07 / 县城与镇 0.05 / 其他 0.01';
COMMENT ON COLUMN fin_surcharge_provision.edu_rate IS '教育费附加率快照，默认 0.03';
COMMENT ON COLUMN fin_surcharge_provision.local_edu_rate IS '地方教育附加率快照，默认 0.02';
COMMENT ON COLUMN fin_surcharge_provision.city_tax IS '城建税 = round(基数 × 税率, 2)，三项各自取整后再相加（D3）';
COMMENT ON COLUMN fin_surcharge_provision.total_amount IS '三项之和；≤ 0 不建单不出凭证（零金额凭证会被 FinanceService.post 拒，坑 35/60）';
COMMENT ON COLUMN fin_surcharge_provision.status IS 'POSTED 已计提 / REVERSED 已作废';
COMMENT ON COLUMN fin_surcharge_provision.reversed_date IS '作废日期（操作当天），红冲凭证与原计提凭证都留在原期间';

CREATE UNIQUE INDEX uk_fin_surcharge_provision_doc ON fin_surcharge_provision (doc_no);
-- 同期间只允许一张有效计提单（AGENTS 坑 25：靠索引不靠先查后插）
CREATE UNIQUE INDEX uk_fin_surcharge_provision_period ON fin_surcharge_provision (tenant_id, period)
    WHERE status = 'POSTED' AND deleted = FALSE;
CREATE INDEX idx_fin_surcharge_provision_period ON fin_surcharge_provision (tenant_id, period, status);

-- 三个应交子科目（动态取号，坑 48/56；tenant_id 写 1，坑 205）
INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-03', '应交城市维护建设税',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-03' AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-04', '应交教育费附加',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-04' AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-05', '应交地方教育附加',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-05' AND deleted = FALSE);

-- 权限：查看 + 计提/作废（一行一条 INSERT + 动态取号，坑 48/56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1), 0),
       '附加税费计提', 'fin:surcharge', 'MENU', '/finance/surcharge-provision', 69
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:surcharge' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:surcharge' AND deleted = FALSE LIMIT 1), 0),
       '计提附加税费', 'fin:surcharge:post', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:surcharge:post' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:surcharge', 'fin:surcharge:post')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
