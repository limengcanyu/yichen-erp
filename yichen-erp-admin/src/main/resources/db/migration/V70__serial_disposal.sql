-- M70 序列号处置单（docs/serial-disposal-design.md）
-- 目的：给「检验判了不合格」的件一条正规出口。SCRAP = 报废出库（流水 SERIAL_SCRAP + 凭证 + 档案 SCRAPPED）；
-- CONCEDE = 让步接收（档案放行、结论不变）。
-- 处置要动库存，所以表放 inventory 模块（前缀 inv_），不放进 base。

CREATE TABLE inv_serial_disposal (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT       NOT NULL,
    doc_no        VARCHAR(32)  NOT NULL,
    disposal_type VARCHAR(16)  NOT NULL,
    warehouse_id  BIGINT       NOT NULL,
    reason        VARCHAR(200) NOT NULL,
    status        VARCHAR(16)  NOT NULL,
    remark        VARCHAR(200),
    auditor_id    BIGINT,
    audit_time    TIMESTAMP,
    version       INT          NOT NULL DEFAULT 0,
    deleted       BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by    BIGINT,
    created_time  TIMESTAMP,
    updated_by    BIGINT,
    updated_time  TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_serial_disposal_doc_no
    ON inv_serial_disposal (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_inv_serial_disposal_status ON inv_serial_disposal (tenant_id, status);

CREATE TABLE inv_serial_disposal_item (
    id          BIGINT PRIMARY KEY,
    tenant_id   BIGINT      NOT NULL,
    -- doc_no / status 是 BaseEntity 的列：实体继承 BaseEntity，DDL 少一列 MyBatis-Plus 就会 Unknown column（坑 15）
    doc_no      VARCHAR(32),
    status      VARCHAR(16),
    disposal_id BIGINT      NOT NULL,
    material_id BIGINT      NOT NULL,
    serial_id   BIGINT      NOT NULL,
    serial_no   VARCHAR(64) NOT NULL,
    cost_amount DECIMAL(18,4),
    remark      VARCHAR(200),
    version     INT         NOT NULL DEFAULT 0,
    deleted     BOOLEAN     NOT NULL DEFAULT FALSE,
    created_by  BIGINT,
    created_time TIMESTAMP,
    updated_by  BIGINT,
    updated_time TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_serial_disposal_item
    ON inv_serial_disposal_item (tenant_id, disposal_id, material_id, serial_no) WHERE deleted = FALSE;
CREATE INDEX idx_inv_serial_disposal_item_serial ON inv_serial_disposal_item (tenant_id, serial_no);

COMMENT ON TABLE inv_serial_disposal IS '序列号处置单（M70）：SCRAP 报废 / CONCEDE 让步接收，只接受检验结论为 FAILED 的件';
COMMENT ON COLUMN inv_serial_disposal.disposal_type IS '处置方式：SCRAP 报废（逐件出库 SERIAL_SCRAP + 借6602/贷1405）/ CONCEDE 让步接收（档案放行，结论不变）';
COMMENT ON COLUMN inv_serial_disposal.reason IS '处置原因（必填）：报废或让步的责任说明';
COMMENT ON COLUMN inv_serial_disposal_item.cost_amount IS '审核时回填：报废出库流水的 cost_amount（正数）；让步接收为 NULL';

-- ---------------------------------------------------------------- 权限
-- 动态取号（坑 48/56：不写死 id，一条 INSERT 只插一行）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'inv:manage'),
       '序列号处置', 'inv:disposal', 'MENU', '/inventory/disposals', 8
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'inv:disposal');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'inv:disposal'),
       '处置单维护', 'inv:disposal:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'inv:disposal:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'inv:disposal'),
       '处置单审核', 'inv:disposal:audit', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'inv:disposal:audit');

-- ADMIN 授权（幂等）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.code LIKE 'inv:disposal%'
  AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
