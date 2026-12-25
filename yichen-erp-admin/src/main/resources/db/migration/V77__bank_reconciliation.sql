-- ============================================
-- M81 银行存款对账（V77）
--
-- 口径见 docs/bank-reconciliation-design.md：
--   · 对账主体 = 银行存款科目（1002 前缀），不建银行账户主数据表（D1）
--   · 对账单按月一张（account_code + period 唯一），头带银行给的期初/期末余额（D2/D6）
--   · 勾对对象是凭证现金分录行，一条流水只能配一条分录（部分唯一索引兜底，D5）
--   · 本模块不出任何凭证、不改任何既有取数（D13）
--
-- 规矩（踩坑清单）：
--   ① 继承 BaseEntity 的表必须有 doc_no / status / remark 列，缺列直接 Unknown column（坑 15）
--   ② 权限 id 一律动态取号，不写死（坑 48）；一行一条 INSERT（坑 56）
--   ③ 唯一索引全部 WHERE deleted = FALSE，逻辑删除后可重建同一期间（坑 18）
-- ============================================

-- ---------------------------------------------------------------- 1) 对账单头
CREATE TABLE IF NOT EXISTS fin_bank_statement (
    id                     BIGINT PRIMARY KEY,
    tenant_id              BIGINT        NOT NULL DEFAULT 0,
    doc_no                 VARCHAR(32),
    account_code           VARCHAR(32)   NOT NULL,
    account_name           VARCHAR(100),
    period                 VARCHAR(7)    NOT NULL,
    begin_balance          DECIMAL(18,4) NOT NULL DEFAULT 0,
    end_balance            DECIMAL(18,4) NOT NULL DEFAULT 0,
    line_count             INTEGER       NOT NULL DEFAULT 0,
    in_total               DECIMAL(18,4) NOT NULL DEFAULT 0,
    out_total              DECIMAL(18,4) NOT NULL DEFAULT 0,
    status                 VARCHAR(16)   NOT NULL DEFAULT 'DRAFT',
    confirm_by             BIGINT,
    confirm_time           TIMESTAMP,
    reopen_reason          VARCHAR(500),
    reopen_time            TIMESTAMP,
    reopen_by              BIGINT,
    version                INTEGER       DEFAULT 0,
    created_by             BIGINT,
    created_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by             BIGINT,
    updated_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                BOOLEAN       DEFAULT FALSE,
    remark                 VARCHAR(500)
);

COMMENT ON TABLE fin_bank_statement IS
    '银行对账单（M81）：按月一账户一张，头带银行给的期初/期末余额，是余额调节表的锚点';
COMMENT ON COLUMN fin_bank_statement.doc_no IS
    '对账单号 BS + yyyyMM + 3 位（坑 17：取号含已删行，否则删单后撞唯一索引）';
COMMENT ON COLUMN fin_bank_statement.account_code IS
    '银行存款科目编码（对账主体）：建单后不可修改，错就删单重建（§5.5）';
COMMENT ON COLUMN fin_bank_statement.period IS
    'yyyy-MM，与 fin_period.period 同格式；一期一账户只能一张（D6）';
COMMENT ON COLUMN fin_bank_statement.begin_balance IS
    '银行对账单期初余额（银行给的数）：与流水合计不符时只提示 balanceMismatch，不拦保存';
COMMENT ON COLUMN fin_bank_statement.end_balance IS
    '银行对账单期末余额：调节表的 bankEnd，对比企业账面余额';
COMMENT ON COLUMN fin_bank_statement.line_count IS
    '派生冗余：行增删改后重算，列表页不必 join 明细';
COMMENT ON COLUMN fin_bank_statement.in_total IS
    '期间收入合计（派生冗余），end 与 begin + in_total - out_total 不符即 balanceMismatch';
COMMENT ON COLUMN fin_bank_statement.out_total IS
    '期间支出合计（派生冗余）';
COMMENT ON COLUMN fin_bank_statement.status IS
    'DRAFT 编辑中 / CONFIRMED 已确认（禁改行、禁匹配，只能重开，D9）';
COMMENT ON COLUMN fin_bank_statement.reopen_reason IS
    '重开原因（必填 ≤500）：与 fin_period.reopen_reason 同范式，CONFIRMED 退回 DRAFT 必须留痕';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bank_statement_period
    ON fin_bank_statement (tenant_id, account_code, period) WHERE deleted = FALSE;
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bank_statement_doc_no
    ON fin_bank_statement (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_bank_statement_period
    ON fin_bank_statement (tenant_id, period, status);

-- ---------------------------------------------------------------- 2) 银行流水行
CREATE TABLE IF NOT EXISTS fin_bank_statement_line (
    id                     BIGINT PRIMARY KEY,
    tenant_id              BIGINT        NOT NULL DEFAULT 0,
    doc_no                 VARCHAR(32),
    statement_id           BIGINT        NOT NULL,
    account_code           VARCHAR(32)   NOT NULL,
    seq                    INTEGER       NOT NULL DEFAULT 1,
    trade_date             DATE          NOT NULL,
    summary                VARCHAR(200),
    counterparty           VARCHAR(200),
    ref_no                 VARCHAR(64),
    in_amount              DECIMAL(18,4) NOT NULL DEFAULT 0,
    out_amount             DECIMAL(18,4) NOT NULL DEFAULT 0,
    balance                DECIMAL(18,4),
    match_status           VARCHAR(16)   NOT NULL DEFAULT 'UNMATCHED',
    matched_voucher_id     BIGINT,
    matched_voucher_no     VARCHAR(32),
    matched_line_id        BIGINT,
    matched_type           VARCHAR(8),
    matched_at             TIMESTAMP,
    ignore_reason          VARCHAR(200),
    status                 VARCHAR(16)   NOT NULL DEFAULT 'ACTIVE',
    version                INTEGER       DEFAULT 0,
    created_by             BIGINT,
    created_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by             BIGINT,
    updated_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                BOOLEAN       DEFAULT FALSE,
    remark                 VARCHAR(500),
    CONSTRAINT ck_fin_bank_line_direction CHECK (
        in_amount >= 0 AND out_amount >= 0 AND ((in_amount > 0) <> (out_amount > 0)))
);

COMMENT ON TABLE fin_bank_statement_line IS
    '银行流水行（M81）：一条流水对应银行账上的一笔进出，勾对对象是企业侧的凭证现金分录';
COMMENT ON COLUMN fin_bank_statement_line.doc_no IS
    '流水行无单号，仅因实体继承 BaseEntity、MyBatis-Plus 会 SELECT doc_no 而保留（坑 15），恒为 NULL';
COMMENT ON COLUMN fin_bank_statement_line.account_code IS
    '冗余自对账单头：候选分录查询按它过滤，避免每次 join 头表';
COMMENT ON COLUMN fin_bank_statement_line.seq IS
    '对账单内行号，从 1 递增；同一张对账单内唯一';
COMMENT ON COLUMN fin_bank_statement_line.trade_date IS
    '银行交易日期：必须落在对账单期间内（D7），跨期流水应录到它所属的对账单';
COMMENT ON COLUMN fin_bank_statement_line.in_amount IS
    '收入（正数）：方向由 in/out 哪个非零决定，不接受带符号金额（坑 35/44 落成库约束）';
COMMENT ON COLUMN fin_bank_statement_line.out_amount IS
    '支出（正数）：与 in_amount 有且仅有一个为正（CHECK 兜底）';
COMMENT ON COLUMN fin_bank_statement_line.balance IS
    '银行给的当日余额（可空）：仅展示与人工核对，不参与调节表计算';
COMMENT ON COLUMN fin_bank_statement_line.match_status IS
    'UNMATCHED 未匹配 / MATCHED 已匹配 / IGNORED 已忽略（忽略不参与匹配与调节表，D8）';
COMMENT ON COLUMN fin_bank_statement_line.matched_line_id IS
    '命中的 fin_voucher_line.id：(tenant_id, matched_line_id) 部分唯一，一条分录只能被一条流水匹配（D5）';
COMMENT ON COLUMN fin_bank_statement_line.matched_type IS
    'AUTO 自动匹配 / MANUAL 手工匹配：调节表数字对不上时先看这里谁配的';
COMMENT ON COLUMN fin_bank_statement_line.ignore_reason IS
    '忽略原因（必填 ≤200）：内部划转、重复录入等；忽略是责任动作，必须留痕（D8）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bank_line_seq
    ON fin_bank_statement_line (tenant_id, statement_id, seq) WHERE deleted = FALSE;
-- 一条凭证分录只能被一条流水匹配：并发手工匹配时后到者拿 DuplicateKeyException → 30002（§4.2）
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bank_line_voucher
    ON fin_bank_statement_line (tenant_id, matched_line_id)
    WHERE matched_line_id IS NOT NULL AND deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_bank_line_account
    ON fin_bank_statement_line (tenant_id, account_code, trade_date);
CREATE INDEX IF NOT EXISTS idx_fin_bank_line_statement
    ON fin_bank_statement_line (tenant_id, statement_id, match_status);

-- ---------------------------------------------------------------- 3) 权限（坑 48/56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '银行对账', 'fin:bank-recon', 'MENU', '/finance/bank-recon', 65
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bank-recon');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:bank-recon' AND deleted = FALSE LIMIT 1),
       '对账单维护', 'fin:bank-recon:create', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bank-recon:create');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:bank-recon' AND deleted = FALSE LIMIT 1),
       '对账处理', 'fin:bank-recon:action', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bank-recon:action');

-- ADMIN 角色获得新权限（幂等；动态取号 + ROW_NUMBER，坑 48）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:bank-recon', 'fin:bank-recon:create', 'fin:bank-recon:action')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
