-- ============================================
-- M64 委外加工费的预付款（V66）
--
-- 一张预付单 = 一次付给某供应商的一笔钱，可被多次冲抵（冲抵走 fin_settlement，
-- method='PREPAY'，靠新列 prepayment_id 记住花的是哪张单）。
-- 口径见 docs/prepayment-design.md §3 D1–D10。
--
-- 记账：登记 借1123/贷1001|1002；冲抵 借2202/贷1123；作废 反向（日期取今天）。
-- 1123 预付账款科目 M53 已有，不新增科目。
-- ============================================

-- 1) 预付单
CREATE TABLE fin_prepayment (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT       NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    supplier_id     BIGINT       NOT NULL,
    prepay_date     DATE         NOT NULL,
    amount          DECIMAL(18,4) NOT NULL,
    -- 已冲抵（当前值）：只回答「还能冲多少」，任何时点口径走 fin_settlement（D4）
    applied_amount  DECIMAL(18,4) NOT NULL DEFAULT 0,
    method          VARCHAR(32),
    -- 来源单据（本期只写 SUBCONTRACT + 委外单 id）：只做追溯与筛选，不约束冲抵对象（D7）
    biz_type        VARCHAR(40),
    biz_id          BIGINT,
    -- 冗余单号：finance 模块不反查 purchase 的表（模块不互相依赖），与 purchase_receive.source_no 同做法
    biz_no          VARCHAR(32),
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    remark          VARCHAR(500),
    version         INTEGER      NOT NULL DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN      NOT NULL DEFAULT FALSE
);
COMMENT ON TABLE fin_prepayment IS '预付款单（M64）：付给供应商但还没有应付可挂的钱，可分批冲抵应付';
COMMENT ON COLUMN fin_prepayment.applied_amount IS '已冲抵金额（当前值）；时点口径一律重放 fin_settlement';
COMMENT ON COLUMN fin_prepayment.status IS 'OPEN 未冲抵 / PARTIAL 部分冲抵 / CLOSED 已冲完 / VOID 已作废';
CREATE UNIQUE INDEX uk_fin_prepayment_doc_no ON fin_prepayment (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_fin_prepayment_supplier ON fin_prepayment (tenant_id, supplier_id) WHERE deleted = FALSE;

-- 2) 核销流水加「这笔冲抵花的是哪张预付单」（D2）
ALTER TABLE fin_settlement ADD COLUMN prepayment_id BIGINT;
COMMENT ON COLUMN fin_settlement.prepayment_id IS 'M64：method=PREPAY 时指向 fin_prepayment.id，作废冲抵时据此回退预付余额';
CREATE INDEX idx_fin_settlement_prepayment ON fin_settlement (prepayment_id) WHERE prepayment_id IS NOT NULL;

-- 3) 权限（4 个，动态取号；坑 48：不写死 id，坑 56：一行一条 INSERT）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '预付款', 'fin:prepayment:view', 'MENU', '/finance/prepayments', 60
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:prepayment:view');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'fin:prepayment:view' AND deleted = FALSE LIMIT 1),
       '登记预付', 'fin:prepayment:create', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:prepayment:create');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'fin:prepayment:view' AND deleted = FALSE LIMIT 1),
       '冲抵应付', 'fin:prepayment:apply', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:prepayment:apply');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'fin:prepayment:view' AND deleted = FALSE LIMIT 1),
       '作废预付', 'fin:prepayment:void', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:prepayment:void');

-- 4) 授权 ADMIN（role_id = 1，幂等）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'fin:prepayment%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
