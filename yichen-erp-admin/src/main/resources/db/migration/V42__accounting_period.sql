-- ============================================
-- V42: 会计期间关账
-- 设计见 docs/period-close-design.md
--
-- 只存「开/关状态」：没有行 = 未关账（OPEN）。期间粒度 yyyy-MM，
-- 与凭证的对应关系一律用 to_char(voucher_date,'YYYY-MM') 现算，
-- 不在 fin_voucher 上加 period 列（那会变成双份真值）。
-- ============================================

CREATE TABLE fin_period (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),
    period         VARCHAR(7) NOT NULL,               -- yyyy-MM
    status         VARCHAR(16) DEFAULT 'OPEN',        -- OPEN / CLOSED
    closed_by      BIGINT,
    closed_time    TIMESTAMP,
    reopened_by    BIGINT,
    reopened_time  TIMESTAMP,
    reopen_reason  VARCHAR(500),
    version        INT DEFAULT 0,
    created_by     BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN DEFAULT FALSE,
    remark         VARCHAR(500)
);
CREATE UNIQUE INDEX uk_fin_period ON fin_period (tenant_id, period) WHERE deleted = FALSE;
COMMENT ON TABLE fin_period IS '会计期间开闭状态：无行 = 未关账；反关账保留行只改状态';
COMMENT ON COLUMN fin_period.reopen_reason IS '反关账原因（必填），保留最后一次';

-- ---------- 权限种子（写前已查真库 select max(id) from sys_permission = 129） ----------
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 130, 100, '会计期间', 'fin:period', 'MENU', '/finance/periods', 9
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 130 OR code = 'fin:period');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 131, 130, '关账', 'fin:period:close', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 131 OR code = 'fin:period:close');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 132, 130, '反关账', 'fin:period:reopen', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 132 OR code = 'fin:period:reopen');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.code IN ('fin:period', 'fin:period:close', 'fin:period:reopen')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
