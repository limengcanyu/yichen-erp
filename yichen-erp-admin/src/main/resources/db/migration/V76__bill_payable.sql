-- ============================================
-- M80 应付票据（V76）
--
-- 口径见 docs/bill-payable-design.md：
--   · 一张表 + 三个状态（ISSUED / PAID / DISHONORED），两个终态动作接口，不做处理单子表（D1）
--   · 开票即记账：借 2202 应付账款 / 贷 2201 应付票据，并核销一张未结应付（§5-①）
--   · 到期付款 借 2201 / 贷 1002（不经 fin_settlement，D13）
--   · 退票 借 2201 / 贷 2202 且新开一张 BILL_PAYABLE_DISHONOR 应付（§5-⑤）
--   · 2201 的现金流 item 在 V75 已配，本期不动；6603 刻意不配（D5 + 坑 141）
--
-- 规矩（踩坑清单）：
--   ① 权限 id 一律动态取号，不写死（坑 48）
--   ② 一行一条 INSERT，同一条语句插多行会算出同一个号（坑 56）
--   ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
--   ④ 已有迁移不得修改内容（checksum 冲突会让启动直接失败），只能新加版本（坑 48）
-- ============================================

-- ---------------------------------------------------------------- 1) 票据表
CREATE TABLE IF NOT EXISTS fin_bill_payable (
    id                     BIGINT PRIMARY KEY,
    tenant_id              BIGINT        NOT NULL DEFAULT 0,
    doc_no                 VARCHAR(32),
    supplier_id            BIGINT        NOT NULL,
    supplier_name          VARCHAR(100),
    bill_type              VARCHAR(20)   NOT NULL,
    bill_no                VARCHAR(64)   NOT NULL,
    payee                  VARCHAR(100),
    acceptor               VARCHAR(100),
    issue_date             DATE          NOT NULL,
    due_date               DATE          NOT NULL,
    amount                 DECIMAL(18,4) NOT NULL DEFAULT 0,
    status                 VARCHAR(16)   NOT NULL DEFAULT 'ISSUED',
    source_payable_id      BIGINT,
    source_payable_no      VARCHAR(32),
    settlement_id          BIGINT,
    settle_voucher_id      BIGINT,
    settle_voucher_no      VARCHAR(32),
    pay_date               DATE,
    pay_voucher_id         BIGINT,
    pay_voucher_no         VARCHAR(32),
    dishonor_date          DATE,
    dishonor_reason        VARCHAR(200),
    dishonor_voucher_id    BIGINT,
    dishonor_voucher_no    VARCHAR(32),
    dishonor_payable_id    BIGINT,
    dishonor_payable_no    VARCHAR(32),
    version                INTEGER       DEFAULT 0,
    created_by             BIGINT,
    created_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by             BIGINT,
    updated_time           TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                BOOLEAN       DEFAULT FALSE,
    remark                 VARCHAR(500)
);

COMMENT ON TABLE fin_bill_payable IS
    '应付票据（M80）：开票登记即记账并核销应付，之后到期付款 / 退票两个终态动作';
COMMENT ON COLUMN fin_bill_payable.doc_no IS
    '票据单号 BP + yyyyMMdd + 3 位（坑 17：取号必须含已删行，否则删单后撞唯一索引）';
COMMENT ON COLUMN fin_bill_payable.supplier_id IS
    '供应商 base_supplier.id，与来源应付的供应商必须一致（§5-② V1：doSettle 不校验归属，service 自己校验）';
COMMENT ON COLUMN fin_bill_payable.supplier_name IS
    '冗余供应商名：finance 不依赖 base，由前端下拉带上落库（M79 customerName 同款）';
COMMENT ON COLUMN fin_bill_payable.bill_type IS
    'BANK_ACCEPT 银行承兑 / COMMERCIAL_ACCEPT 商业承兑（封闭枚举，不建主数据表，D1）';
COMMENT ON COLUMN fin_bill_payable.bill_no IS
    '我方开出的票据号：(tenant_id, bill_no) WHERE deleted=false 唯一，防同一张票登记两次（D14）';
COMMENT ON COLUMN fin_bill_payable.payee IS
    '收款人：默认取供应商名，可改（集团内代收是真实业务）';
COMMENT ON COLUMN fin_bill_payable.acceptor IS
    '承兑人：银承填银行名，商承填我方公司名（必填）';
COMMENT ON COLUMN fin_bill_payable.due_date IS
    '到期日：逾期提示与「哪几张票要到期」都按它算；不强制晚于今天（允许补录历史票据）';
COMMENT ON COLUMN fin_bill_payable.status IS
    'ISSUED 已开立 / PAID 已付款 / DISHONORED 已退票；两个动作都是终态（D7）';
COMMENT ON COLUMN fin_bill_payable.source_payable_id IS
    '核销的应付 fin_payable.id：必须关联，否则借 2202 掉了、账龄没行（D2）';
COMMENT ON COLUMN fin_bill_payable.settlement_id IS
    '开票写下的 fin_settlement.id（method=BILL_PAYABLE，settle_type=PAY）';
COMMENT ON COLUMN fin_bill_payable.settle_voucher_id IS
    '开票凭证：借 2202 应付账款 / 贷 2201 应付票据（biz_type=BILL_ISSUE）';
COMMENT ON COLUMN fin_bill_payable.pay_date IS
    '付款日：允许早于到期日（提前付款是真实业务），凭证日期取它';
COMMENT ON COLUMN fin_bill_payable.pay_voucher_id IS
    '付款凭证：借 2201 应付票据 / 贷 1002 银行存款（biz_type=BILL_PAY，不经 fin_settlement，D13）';
COMMENT ON COLUMN fin_bill_payable.dishonor_reason IS
    '退票原因（必填 ≤200）：谁告知、凭什么，对标 SAP 的汇票拒付原因';
COMMENT ON COLUMN fin_bill_payable.dishonor_voucher_id IS
    '退票凭证：借 2201 应付票据 / 贷 2202 应付账款（biz_type=BILL_PAYABLE_DISHONOR）';
COMMENT ON COLUMN fin_bill_payable.dishonor_payable_id IS
    '退票新开的应付（biz_type=BILL_PAYABLE_DISHONOR）：不回滚原应付，账龄能讲清「货款什么时候又欠回来」（§5-⑤）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bill_payable_doc
    ON fin_bill_payable (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_bill_payable_bill_no
    ON fin_bill_payable (tenant_id, bill_no) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_bill_payable_status
    ON fin_bill_payable (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_fin_bill_payable_supplier
    ON fin_bill_payable (tenant_id, supplier_id);
CREATE INDEX IF NOT EXISTS idx_fin_bill_payable_due
    ON fin_bill_payable (tenant_id, due_date);

-- ---------------------------------------------------------------- 2) 科目
-- 2201 的现金流 item 在 V75 已配（「购买商品、接受劳务支付的现金」），本期不重复 UPDATE。
-- 6603 / 1012 刻意不动：D5 明确本期不做保证金与手续费自动记账，
-- 给 6603 配 item 会把「手工记的付息/手续费」从 unmapped 的告警变成静默归集（坑 141）。

-- ---------------------------------------------------------------- 3) 权限（坑 48/56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '应付票据', 'fin:bill-payable', 'MENU', '/finance/bill-payables', 64
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bill-payable');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:bill-payable' AND deleted = FALSE LIMIT 1),
       '开票登记', 'fin:bill-payable:create', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bill-payable:create');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:bill-payable' AND deleted = FALSE LIMIT 1),
       '票据处理', 'fin:bill-payable:action', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:bill-payable:action');

-- ADMIN 角色获得新权限（幂等；动态取号 + ROW_NUMBER，坑 48）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:bill-payable', 'fin:bill-payable:create', 'fin:bill-payable:action')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
