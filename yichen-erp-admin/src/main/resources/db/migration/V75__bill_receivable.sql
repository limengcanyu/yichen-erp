-- ============================================
-- M79 应收票据（V75）
--
-- 口径见 docs/bill-receivable-design.md：
--   · 一张表 + 五个状态（RECEIVED / COLLECTED / DISCOUNTED / ENDORSED / DISHONORED），
--     四个动作接口，不做处理单子表（D1）
--   · 收票即记账：借 1121 应收票据 / 贷 1122 应收账款，并核销一张未结应收（§5-①）
--   · 托收 借 1002 / 贷 1121；贴现 借 1002 + 6604 / 贷 1121；背书 借 2202 / 贷 1121；
--     拒付 借 1122 / 贷 1121 且新开一张 BILL_DISHONOR 应收（§5-④~⑦）
--   · 1121 / 2201 / 6604 补现金流归类，否则托收与贴现整笔落 unmapped（§5-⑧）
--
-- 规矩（踩坑清单）：
--   ① 权限 id 一律动态取号，不写死（坑 48）
--   ② 一行一条 INSERT，同一条语句插多行会算出同一个号（坑 56）
--   ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
--   ④ 已有迁移不得修改内容（checksum 冲突会让启动直接失败），只能新加版本（坑 48）
-- ============================================

-- ---------------------------------------------------------------- 1) 票据表
CREATE TABLE IF NOT EXISTS fin_bill_receivable (
    id                     BIGINT PRIMARY KEY,
    tenant_id              BIGINT        NOT NULL DEFAULT 0,
    doc_no                 VARCHAR(32),
    customer_id            BIGINT        NOT NULL,
    customer_name          VARCHAR(100),
    bill_type              VARCHAR(20)   NOT NULL,
    bill_no                VARCHAR(64)   NOT NULL,
    drawer                 VARCHAR(100),
    acceptor               VARCHAR(100),
    issue_date             DATE          NOT NULL,
    due_date               DATE          NOT NULL,
    amount                 DECIMAL(18,4) NOT NULL DEFAULT 0,
    status                 VARCHAR(16)   NOT NULL DEFAULT 'RECEIVED',
    received_date          DATE          NOT NULL,
    source_receivable_id   BIGINT,
    source_receivable_no   VARCHAR(32),
    settlement_id          BIGINT,
    settle_voucher_id      BIGINT,
    settle_voucher_no      VARCHAR(32),
    action_date            DATE,
    action_voucher_id      BIGINT,
    action_voucher_no      VARCHAR(32),
    discount_rate          DECIMAL(8,4),
    discount_days          INTEGER,
    discount_interest      DECIMAL(18,4),
    net_amount             DECIMAL(18,4),
    endorse_supplier_id    BIGINT,
    endorse_payable_id     BIGINT,
    endorse_payable_no     VARCHAR(32),
    dishonor_reason        VARCHAR(200),
    dishonor_receivable_id BIGINT,
    dishonor_receivable_no VARCHAR(32),
    version                INTEGER       DEFAULT 0,
    created_by             BIGINT,
    created_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by             BIGINT,
    updated_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                BOOLEAN       DEFAULT FALSE,
    remark                 VARCHAR(500)
);

COMMENT ON TABLE fin_bill_receivable IS
    '应收票据（M79）：收票登记即记账并核销应收，之后托收 / 贴现 / 背书 / 拒付四种终态动作';
COMMENT ON COLUMN fin_bill_receivable.doc_no IS
    '票据单号 BR + yyyyMMdd + 3 位（坑 17：取号必须含已删行，否则删单后撞唯一索引）';
COMMENT ON COLUMN fin_bill_receivable.customer_id IS
    '客户 base_customer.id，与来源应收的客户必须一致（§5-② V1）';
COMMENT ON COLUMN fin_bill_receivable.bill_type IS
    'BANK_ACCEPT 银行承兑 / COMMERCIAL_ACCEPT 商业承兑（封闭枚举，不建主数据表，D1）';
COMMENT ON COLUMN fin_bill_receivable.bill_no IS
    '票据号：(tenant_id, bill_no) WHERE deleted=false 唯一，防同一张票登记两次';
COMMENT ON COLUMN fin_bill_receivable.due_date IS
    '到期日：逾期提示与贴现天数都按它算；不强制晚于今天（允许补录已到期票据，§5-④）';
COMMENT ON COLUMN fin_bill_receivable.status IS
    'RECEIVED 在库 / COLLECTED 已托收 / DISCOUNTED 已贴现 / ENDORSED 已背书 / DISHONORED 已拒付；四个动作都是终态（D7）';
COMMENT ON COLUMN fin_bill_receivable.received_date IS
    '收票日：收票凭证日期取它而不是录入日（与 M77 claim_date 同口径）';
COMMENT ON COLUMN fin_bill_receivable.source_receivable_id IS
    '核销的应收 fin_receivable.id：必须关联，否则 1122 掉了、账龄没行（D2）';
COMMENT ON COLUMN fin_bill_receivable.settlement_id IS
    '收票写下的 fin_settlement.id（method=BILL，settle_type=RECEIVE）';
COMMENT ON COLUMN fin_bill_receivable.settle_voucher_id IS
    '收票凭证：借 1121 应收票据 / 贷 1122 应收账款';
COMMENT ON COLUMN fin_bill_receivable.action_voucher_id IS
    '动作凭证：托收 BILL_COLLECT / 贴现 BILL_DISCOUNT / 拒付 BILL_DISHONOR；背书复用 PAYMENT 核销凭证';
COMMENT ON COLUMN fin_bill_receivable.discount_rate IS
    '年贴现率，百分比数值（3.5 = 3.5%），三个数都落库便于事后复核算法（§5-⑤）';
COMMENT ON COLUMN fin_bill_receivable.discount_days IS
    '剩余天数 = due_date − action_date，落库便于复核贴现息';
COMMENT ON COLUMN fin_bill_receivable.discount_interest IS
    '贴现息 = 票面 × rate/100 × days / 360，scale 4 HALF_UP';
COMMENT ON COLUMN fin_bill_receivable.net_amount IS
    '实收 = 票面 − 贴现息，必须 > 0';
COMMENT ON COLUMN fin_bill_receivable.endorse_payable_id IS
    '背书抵付的应付 fin_payable.id：未结余额必须 ≥ 票面（D5）';
COMMENT ON COLUMN fin_bill_receivable.dishonor_reason IS
    '拒付原因（必填 ≤200）：谁告知、凭什么，对标 SAP 的退票原因';
COMMENT ON COLUMN fin_bill_receivable.dishonor_receivable_id IS
    '拒付新开的应收（biz_type=BILL_DISHONOR）：不回滚原应收，账龄能讲清「钱什么时候又欠回来」（§5-⑦）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bill_receivable_doc
    ON fin_bill_receivable (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bill_receivable_bill_no
    ON fin_bill_receivable (tenant_id, bill_no) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_bill_receivable_status
    ON fin_bill_receivable (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_fin_bill_receivable_customer
    ON fin_bill_receivable (tenant_id, customer_id);
CREATE INDEX IF NOT EXISTS idx_fin_bill_receivable_due
    ON fin_bill_receivable (tenant_id, due_date);

-- ---------------------------------------------------------------- 2) 现金流归类（§5-⑧）
-- 托收/贴现凭证里 1121 是非现金对方科目，不配 item 整笔落 unmapped
UPDATE fin_account SET cash_flow_category = 'OPERATING',
       cash_flow_item = '销售商品、提供劳务收到的现金'
 WHERE code = '1121' AND deleted = FALSE;
-- 应付票据（M80 才用），顺手补，避免上线时再忘一次
UPDATE fin_account SET cash_flow_category = 'OPERATING',
       cash_flow_item = '购买商品、接受劳务支付的现金'
 WHERE code = '2201' AND deleted = FALSE;
-- 财务费用 6604 **刻意不配 item**：M53 定的口径是「利息收/支双向、手续费混在一起，
-- 配单一项目会把两个方向显成一行净额」，`ChartOfAccountsTest.legacyExpenseAccountsItemBackfilled` 锁着它。
-- 贴现息不需要它——贴现凭证是「借 1002 实收 + 借 6604 息 / 贷 1121 票面」，现金流分摊只摊
-- 「与现金方向相反的对方行」（流入看贷方），所以 6604 借方根本不参与分摊，净额法自动成立。

-- ---------------------------------------------------------------- 3) 权限（坑 48/56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '应收票据', 'fin:bill', 'MENU', '/finance/bill-receivables', 63
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bill');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:bill' AND deleted = FALSE LIMIT 1),
       '收票登记', 'fin:bill:create', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bill:create');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:bill' AND deleted = FALSE LIMIT 1),
       '票据处理', 'fin:bill:action', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bill:action');

-- ADMIN 角色获得新权限（幂等；动态取号 + ROW_NUMBER，坑 48）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code IN ('fin:bill', 'fin:bill:create', 'fin:bill:action')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
