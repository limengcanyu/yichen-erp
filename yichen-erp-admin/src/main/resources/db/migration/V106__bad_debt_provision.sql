-- ============================================
-- V106: 应收坏账准备（账龄法计提，M142）
-- 设计见 docs/bad-debt-provision-design.md
--
-- 动机：12 开头科目只有 1221 其他应收款——1231 坏账准备压根不存在，1122 没有任何备抵科目；
--       资负表「应收账款」行只有 1122（总额列示）；全仓 biz_type ILIKE '%IMPAIR%' 只有 2 张，
--       全是 M73 的存货跌价；关账清单 12 项里 IMPAIRMENT_NOT_PROVISIONED 只查存货。
--       月末结账时账上应收有没有收不回来，系统一个字都不问。
-- ============================================

CREATE TABLE fin_bad_debt_provision (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,           -- BaseEntity 映射列（坑 15）
    period              VARCHAR(7)    NOT NULL,           -- yyyy-MM
    as_of_date          DATE          NOT NULL,           -- 计提基准日 = 凭证日期
    -- 账龄四档金额（与 AgingService 同源，D1）：未结金额，不是开票金额（D2）
    bucket_0_30         DECIMAL(18,4) NOT NULL DEFAULT 0,
    bucket_31_60        DECIMAL(18,4) NOT NULL DEFAULT 0,
    bucket_61_90        DECIMAL(18,4) NOT NULL DEFAULT 0,
    bucket_over_90      DECIMAL(18,4) NOT NULL DEFAULT 0,
    -- 四档比例快照（D8）：事后必须能复现「当时按哪些比例算出来的」
    rate_0_30           DECIMAL(9,6)  NOT NULL DEFAULT 0,
    rate_31_60          DECIMAL(9,6)  NOT NULL DEFAULT 0,
    rate_61_90          DECIMAL(9,6)  NOT NULL DEFAULT 0,
    rate_over_90        DECIMAL(9,6)  NOT NULL DEFAULT 0,
    target_amount       DECIMAL(18,4) NOT NULL DEFAULT 0, -- 目标准备 = Σ(档金额 × 档比例)，D3
    opening_balance     DECIMAL(18,4) NOT NULL DEFAULT 0, -- 计提前 1231 贷方余额（取正数），D4
    diff_amount         DECIMAL(18,4) NOT NULL DEFAULT 0, -- target − opening；正补提、负冲回，D4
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
COMMENT ON TABLE fin_bad_debt_provision IS '应收坏账准备计提单（M142）：账龄法，按目标余额差额补提/冲回';
COMMENT ON COLUMN fin_bad_debt_provision.bucket_0_30 IS '账龄 0~30 天的未结应收金额（含 30，与 AgingService.bucketIndex 同源）';
COMMENT ON COLUMN fin_bad_debt_provision.rate_0_30 IS '本档计提比例快照，0.01 = 1%；页面可改，仅本单生效';
COMMENT ON COLUMN fin_bad_debt_provision.target_amount IS '目标准备 = Σ(档金额 × 档比例)，四舍五入到分';
COMMENT ON COLUMN fin_bad_debt_provision.opening_balance IS '计提前 1231 贷方余额（取正数）；按目标余额而非本期新增计提，否则收回应收的准备永不释放';
COMMENT ON COLUMN fin_bad_debt_provision.diff_amount IS 'target − opening：正数补提（借 6702/贷 1231），负数冲回反向，|额| ≤ 0.005 不出凭证';
COMMENT ON COLUMN fin_bad_debt_provision.status IS 'POSTED 已计提 / REVERSED 已作废';
COMMENT ON COLUMN fin_bad_debt_provision.reversed_date IS '作废日期（操作当天），红冲凭证落原期间期末';

CREATE UNIQUE INDEX uk_fin_bad_debt_provision_doc ON fin_bad_debt_provision (doc_no);
-- 同期间只允许一张有效计提单（AGENTS 坑 25：一单一张靠索引，不靠先查后插）
CREATE UNIQUE INDEX uk_fin_bad_debt_provision_period ON fin_bad_debt_provision (tenant_id, period)
    WHERE status = 'POSTED' AND deleted = FALSE;
CREATE INDEX idx_fin_bad_debt_provision_period ON fin_bad_debt_provision (tenant_id, period, status);

-- 科目种子 1231 坏账准备（备抵科目：贷方增，subjectBalance 里贷方余额为负数，与 1122 相加即净额）
-- 动态取号（AGENTS 坑 48/56：按文档里的旧号段推算会撞已占号段且静默 0 行）；tenant_id 写 1（坑 205）
INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1231', '坏账准备', 'ASSET', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1231' AND deleted = FALSE);

-- 权限：查看 + 计提/作废（两个码，一行一条 INSERT + 动态取号）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1), 0),
       '坏账准备', 'fin:baddebts', 'MENU', '/finance/bad-debts', 68
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:baddebts' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:baddebts' AND deleted = FALSE LIMIT 1), 0),
       '计提坏账准备', 'fin:baddebts:post', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:baddebts:post' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:baddebts', 'fin:baddebts:post')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
