-- ============================================
-- M77 期间费用报销单（V73）
--
-- 口径见 docs/expense-claim-design.md（D1–D14）：
--   · 单头 + 费用明细两张表，明细每行记一个 6 开头费用科目（D1/D2）
--   · 贷方三选一封闭：UNPAID→2241 / CASH→1001 / BANK→1002（D3）
--   · 审核通过即记账（凭证日期取 claim_date 而不是审核日，D4）；
--     UNPAID 单的付款是第二次记账，biz_type 用 EXPENSE_PAYMENT 区分（D5）
--   · 审核通过后不可撤销（D13，本期已知取舍）
--
-- 规矩（踩坑清单）：
--   ① 权限 id 一律动态取号，不写死（坑 48）
--   ② 一行一条 INSERT ... 同一条语句插多行会算出同一个号（坑 56）
--   ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
--   ④ 子表必须冗余 doc_no / status / remark 三列：BaseEntity 映射列，缺了默认查询直接 500（坑 15）
-- ============================================

-- ---------------------------------------------------------------- 1) 单头
CREATE TABLE IF NOT EXISTS fin_expense_claim (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32)   NOT NULL,
    status            VARCHAR(16)   NOT NULL DEFAULT 'DRAFT',
    claim_date        DATE          NOT NULL,
    claimant_id       BIGINT,
    claimant_name     VARCHAR(64)   NOT NULL,
    dept_name         VARCHAR(64),
    expense_type      VARCHAR(32)   NOT NULL,
    pay_method        VARCHAR(16)   NOT NULL,
    cash_subject_code VARCHAR(16),
    total_amount      DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_id        BIGINT,
    voucher_no        VARCHAR(32),
    pay_voucher_id    BIGINT,
    pay_voucher_no    VARCHAR(32),
    paid_date         DATE,
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE,
    remark            VARCHAR(500)
);

COMMENT ON TABLE fin_expense_claim IS '期间费用报销单（M77）：提交 → 审批 → 记账（挂 2241 或直接付现）→ 付款';
COMMENT ON COLUMN fin_expense_claim.status IS 'DRAFT 草稿 / SUBMITTED 待审批 / APPROVED 已审核待付款 / PAID 已付款 / REJECTED 已驳回';
COMMENT ON COLUMN fin_expense_claim.claim_date IS '报销业务日期：凭证日期取它而不是审核日，红冲/跨期都靠它（D4）';
COMMENT ON COLUMN fin_expense_claim.claimant_id IS '报销人 sys_user.id，可空（本期不建员工主数据，D9）';
COMMENT ON COLUMN fin_expense_claim.claimant_name IS '报销人姓名（必填文本，列表与凭证摘要都读它）';
COMMENT ON COLUMN fin_expense_claim.expense_type IS 'TRAVEL 差旅 / OFFICE 办公 / ENTERTAIN 招待 / FREIGHT 运费 / OTHER 其他（封闭枚举，不建主数据表）';
COMMENT ON COLUMN fin_expense_claim.pay_method IS 'UNPAID 挂账(2241) / CASH 现金(1001) / BANK 银行(1002)，封闭枚举（D3）';
COMMENT ON COLUMN fin_expense_claim.cash_subject_code IS 'CASH/BANK 时的现金科目，必须与 pay_method 匹配；UNPAID 为空';
COMMENT ON COLUMN fin_expense_claim.total_amount IS 'Σ 明细金额，服务端重算不采信前端（D7）';
COMMENT ON COLUMN fin_expense_claim.voucher_id IS '审核通过的记账凭证（biz_type=EXPENSE_CLAIM）';
COMMENT ON COLUMN fin_expense_claim.pay_voucher_id IS 'UNPAID 单付款的凭证（biz_type=EXPENSE_PAYMENT，D5）';
COMMENT ON COLUMN fin_expense_claim.paid_date IS '付款日：CASH/BANK 直接等于 claim_date，UNPAID 由付款动作写入';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_expense_claim_doc
    ON fin_expense_claim (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_expense_claim_date
    ON fin_expense_claim (tenant_id, claim_date);
CREATE INDEX IF NOT EXISTS idx_fin_expense_claim_status
    ON fin_expense_claim (tenant_id, status);

-- ---------------------------------------------------------------- 2) 费用明细
CREATE TABLE IF NOT EXISTS fin_expense_claim_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT        NOT NULL DEFAULT 0,
    claim_id     BIGINT        NOT NULL,
    line_no      INTEGER       NOT NULL,
    doc_no       VARCHAR(32),
    status       VARCHAR(16)   DEFAULT 'NORMAL',
    subject_code VARCHAR(16)   NOT NULL,
    subject_name VARCHAR(64),
    amount       DECIMAL(18,4) NOT NULL DEFAULT 0,
    summary      VARCHAR(200),
    version      INTEGER       DEFAULT 0,
    created_by   BIGINT,
    created_time TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT,
    updated_time TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN       DEFAULT FALSE,
    remark       VARCHAR(500)
);

COMMENT ON TABLE fin_expense_claim_item IS '费用报销明细（M77）：一行一个 6 开头费用科目，同一科目允许多行（不同事由）';
COMMENT ON COLUMN fin_expense_claim_item.subject_code IS '只能是 6 开头的 EXPENSE 科目：5001/5002 也是 EXPENSE，必须靠编码前缀排除（D2 / 坑 66）';
COMMENT ON COLUMN fin_expense_claim_item.amount IS '必须 > 0：0 金额分录会被 FinanceService.post 拒掉（坑 35），在入口就挡';
COMMENT ON COLUMN fin_expense_claim_item.summary IS '摘要，直接作为凭证行摘要';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_expense_claim_item
    ON fin_expense_claim_item (tenant_id, claim_id, line_no) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_expense_claim_item_head
    ON fin_expense_claim_item (claim_id);

-- ---------------------------------------------------------------- 3) 2241 现金流归类（D14）
-- UNPAID 单付款是「借 2241 / 贷 1002」，CashFlowService 读的是非现金行的 cash_flow_item；
-- 2241 的 category 早已是 OPERATING 但 item 为空，不补这一列每笔报销付款都会落进直接法「未映射」。
-- 只补空值，不覆盖人工改过的配置。
UPDATE fin_account
   SET cash_flow_category = 'OPERATING',
       cash_flow_item     = '支付其他与经营活动有关的现金'
 WHERE code = '2241'
   AND deleted = FALSE
   AND (cash_flow_item IS NULL OR cash_flow_item = '');

-- ---------------------------------------------------------------- 4) 权限（菜单 + 审批 + 付款）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '费用报销', 'fin:expense', 'MENU', '/finance/expense', 62
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:expense');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:expense' AND deleted = FALSE LIMIT 1),
       '审批报销', 'fin:expense:audit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:expense:audit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:expense' AND deleted = FALSE LIMIT 1),
       '报销付款', 'fin:expense:pay', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:expense:pay');

-- ADMIN 角色获得新权限（幂等）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'fin:expense%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
