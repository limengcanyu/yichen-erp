-- ============================================
-- M60 委外加工（Subcontracting，V65）
--
-- 我方供料 → 供应商加工 → 收回成品付加工费。
-- 七张表：加工单（头 + 成品行 + 组件行）、发料（头 + 行）、收货（头 + 行）、退料（头 + 行）
-- 实际是 3 + 2 + 2 + 2 = 9 张，见下。
--
-- 记账：发料 借1408/贷1405；退料 借1405/贷1408；收货 借1405/贷1408+贷2202。
-- 口径见 docs/subcontracting-design.md §3 D1–D16。
-- 新增科目 1408 委外加工物资；新增权限码 purchase:subcontract*（动态取号，坑 48/56）。
-- ============================================

-- 1) 委外加工单头：一个供应商 + N 个成品行
CREATE TABLE pur_subcontract (
    id                          BIGINT PRIMARY KEY,
    tenant_id                   BIGINT        NOT NULL,
    doc_no                      VARCHAR(32)   NOT NULL,
    supplier_id                 BIGINT        NOT NULL,
    warehouse_id                BIGINT        NOT NULL,
    subcontract_date            DATE          NOT NULL,
    status                      VARCHAR(16)   NOT NULL DEFAULT 'DRAFT',
    total_processing_amount     DECIMAL(18,4) NOT NULL DEFAULT 0,
    auditor_id                  BIGINT,
    audit_time                  TIMESTAMP,
    reject_reason               VARCHAR(500),
    remark                      VARCHAR(500),
    version                     INTEGER       DEFAULT 0,
    created_by                  BIGINT,
    created_time                TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by                  BIGINT,
    updated_time                TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                     BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract IS '委外加工单（M60）：我方供料，供应商加工，付加工费';
COMMENT ON COLUMN pur_subcontract.warehouse_id IS '发料仓与收货仓（一张单一个仓，与采购退货同做法）；实物在供应商处，账在 1408';
COMMENT ON COLUMN pur_subcontract.status IS 'DRAFT 草稿 / SUBMITTED 待审批 / APPROVED 已批准 / REJECTED 已驳回 / CLOSED 已关单';
CREATE UNIQUE INDEX uk_pur_subcontract_doc_no ON pur_subcontract (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_pur_subcontract_supplier ON pur_subcontract (supplier_id);
CREATE INDEX idx_pur_subcontract_date ON pur_subcontract (subcontract_date);

-- 2) 成品行：加工出来的东西 + 加工费单价 + 累计收货量 + 累计已发料成本
CREATE TABLE pur_subcontract_item (
    id                        BIGINT PRIMARY KEY,
    tenant_id                 BIGINT        NOT NULL,
    subcontract_id            BIGINT        NOT NULL,
    line_no                   INTEGER       NOT NULL,
    doc_no                    VARCHAR(32),
    status                    VARCHAR(16)   DEFAULT 'NORMAL',
    material_id               BIGINT        NOT NULL,
    quantity                  DECIMAL(18,4) NOT NULL,
    unit_price                DECIMAL(18,4) NOT NULL DEFAULT 0,
    received_qty              DECIMAL(18,4) NOT NULL DEFAULT 0,
    issued_component_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,
    received_component_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    remark                    VARCHAR(500),
    version                   INTEGER       DEFAULT 0,
    created_by                BIGINT,
    created_time              TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by                BIGINT,
    updated_time              TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                   BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_item IS '委外加工成品行（M60）：quantity 订单数量、unit_price 加工费单价';
COMMENT ON COLUMN pur_subcontract_item.issued_component_amount IS '本行累计已发料成本（1408 借方归集），收货时按比例转出';
COMMENT ON COLUMN pur_subcontract_item.received_component_amount IS '本行累计已转出的组件成本（收货吸收）';
CREATE INDEX idx_pur_subcontract_item_parent ON pur_subcontract_item (subcontract_id);
CREATE INDEX idx_pur_subcontract_item_material ON pur_subcontract_item (material_id);

-- 3) 组件行：挂在成品行下，按「单位用量 × 订单数量」算应发量
CREATE TABLE pur_subcontract_component (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    subcontract_id  BIGINT        NOT NULL,
    doc_no          VARCHAR(32),
    line_no         INTEGER       NOT NULL,
    status          VARCHAR(16)   DEFAULT 'NORMAL',
    material_id     BIGINT        NOT NULL,
    qty_per_unit    DECIMAL(18,4) NOT NULL,
    required_qty    DECIMAL(18,4) NOT NULL,
    issued_qty      DECIMAL(18,4) NOT NULL DEFAULT 0,
    returned_qty    DECIMAL(18,4) NOT NULL DEFAULT 0,
    remark          VARCHAR(500),
    version         INTEGER       DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_component IS '委外组件行（M60）：应发量 = 单位用量 × 成品订单数量';
COMMENT ON COLUMN pur_subcontract_component.issued_qty IS '曾发出多少（事实），退料另立 returned_qty，净额在读取侧算（坑 51）';
CREATE INDEX idx_pur_subcontract_component_item ON pur_subcontract_component (item_id);
CREATE INDEX idx_pur_subcontract_component_parent ON pur_subcontract_component (subcontract_id);

-- 4) 发料单头：借 1408 / 贷 1405
CREATE TABLE pur_subcontract_issue (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL,
    doc_no            VARCHAR(32)   NOT NULL,
    subcontract_id    BIGINT        NOT NULL,
    issue_date        DATE          NOT NULL,
    status            VARCHAR(16)   NOT NULL DEFAULT 'POSTED',
    total_cost_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_no        VARCHAR(32),
    voucher_id        BIGINT,
    remark            VARCHAR(500),
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_issue IS '委外发料单（M60）：组件从库存转出到 1408 委外加工物资';
CREATE UNIQUE INDEX uk_pur_subcontract_issue_doc_no ON pur_subcontract_issue (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_pur_subcontract_issue_parent ON pur_subcontract_issue (subcontract_id);

CREATE TABLE pur_subcontract_issue_item (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT        NOT NULL,
    issue_id       BIGINT        NOT NULL,
    subcontract_id BIGINT        NOT NULL,
    doc_no         VARCHAR(32),
    line_no        INTEGER       NOT NULL,
    status         VARCHAR(16)   DEFAULT 'NORMAL',
    component_id   BIGINT        NOT NULL,
    material_id    BIGINT        NOT NULL,
    batch_no       VARCHAR(64),
    quantity       DECIMAL(18,4) NOT NULL,
    cost_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,
    unit_cost      DECIMAL(18,4) NOT NULL DEFAULT 0,
    remark         VARCHAR(500),
    version        INTEGER       DEFAULT 0,
    created_by     BIGINT,
    created_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT,
    updated_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_issue_item IS '委外发料明细（M60）：batch_no 为空表示按 FIFO 自动跨批，cost_amount 是实际出库成本';
CREATE INDEX idx_pur_subcontract_issue_item_head ON pur_subcontract_issue_item (issue_id);
CREATE INDEX idx_pur_subcontract_issue_item_component ON pur_subcontract_issue_item (component_id);

-- 5) 收货单头：借 1405 / 贷 1408 + 贷 2202（加工费）
CREATE TABLE pur_subcontract_receipt (
    id                      BIGINT PRIMARY KEY,
    tenant_id               BIGINT        NOT NULL,
    doc_no                  VARCHAR(32)   NOT NULL,
    subcontract_id          BIGINT        NOT NULL,
    receipt_date            DATE          NOT NULL,
    status                  VARCHAR(16)   NOT NULL DEFAULT 'POSTED',
    component_cost_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,
    processing_amount       DECIMAL(18,4) NOT NULL DEFAULT 0,
    total_amount            DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_no              VARCHAR(32),
    voucher_id              BIGINT,
    payable_id              BIGINT,
    remark                  VARCHAR(500),
    version                 INTEGER       DEFAULT 0,
    created_by              BIGINT,
    created_time            TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by              BIGINT,
    updated_time            TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                 BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_receipt IS '委外收货单（M60）：成品入库，成本 = 组件成本 + 加工费';
COMMENT ON COLUMN pur_subcontract_receipt.component_cost_amount IS '本次从 1408 转出的组件成本（按收货量比例，最后一次吸收尾差）';
COMMENT ON COLUMN pur_subcontract_receipt.processing_amount IS '本次加工费 = 收货量 × 行单价，据此生成应付';
CREATE UNIQUE INDEX uk_pur_subcontract_receipt_doc_no ON pur_subcontract_receipt (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_pur_subcontract_receipt_parent ON pur_subcontract_receipt (subcontract_id);

CREATE TABLE pur_subcontract_receipt_item (
    id                      BIGINT PRIMARY KEY,
    tenant_id               BIGINT        NOT NULL,
    receipt_id              BIGINT        NOT NULL,
    subcontract_id          BIGINT        NOT NULL,
    doc_no                  VARCHAR(32),
    line_no                 INTEGER       NOT NULL,
    status                  VARCHAR(16)   DEFAULT 'NORMAL',
    item_id                 BIGINT        NOT NULL,
    material_id             BIGINT        NOT NULL,
    batch_no                VARCHAR(64),
    quantity                DECIMAL(18,4) NOT NULL,
    component_cost_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,
    processing_amount       DECIMAL(18,4) NOT NULL DEFAULT 0,
    unit_cost               DECIMAL(18,4) NOT NULL DEFAULT 0,
    remark                  VARCHAR(500),
    version                 INTEGER       DEFAULT 0,
    created_by              BIGINT,
    created_time            TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by              BIGINT,
    updated_time            TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted                 BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_receipt_item IS '委外收货明细（M60）：unit_cost =（组件成本 + 加工费）÷ 数量，建批次用它';
CREATE INDEX idx_pur_subcontract_receipt_item_head ON pur_subcontract_receipt_item (receipt_id);
CREATE INDEX idx_pur_subcontract_receipt_item_item ON pur_subcontract_receipt_item (item_id);

-- 6) 退料单：借 1405 / 贷 1408
CREATE TABLE pur_subcontract_return (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL,
    doc_no            VARCHAR(32)   NOT NULL,
    subcontract_id    BIGINT        NOT NULL,
    return_date       DATE          NOT NULL,
    status            VARCHAR(16)   NOT NULL DEFAULT 'POSTED',
    total_cost_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_no        VARCHAR(32),
    voucher_id        BIGINT,
    remark            VARCHAR(500),
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_return IS '委外退料单（M60）：未用完的组件退回仓库，1408 反向转出';
CREATE UNIQUE INDEX uk_pur_subcontract_return_doc_no ON pur_subcontract_return (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_pur_subcontract_return_parent ON pur_subcontract_return (subcontract_id);

CREATE TABLE pur_subcontract_return_item (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT        NOT NULL,
    return_id      BIGINT        NOT NULL,
    subcontract_id BIGINT        NOT NULL,
    doc_no         VARCHAR(32),
    line_no        INTEGER       NOT NULL,
    status         VARCHAR(16)   DEFAULT 'NORMAL',
    component_id   BIGINT        NOT NULL,
    material_id    BIGINT        NOT NULL,
    batch_no       VARCHAR(64),
    quantity       DECIMAL(18,4) NOT NULL,
    cost_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,
    unit_cost      DECIMAL(18,4) NOT NULL DEFAULT 0,
    remark         VARCHAR(500),
    version        INTEGER       DEFAULT 0,
    created_by     BIGINT,
    created_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT,
    updated_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE pur_subcontract_return_item IS '委外退料明细（M60）：按原发料单位成本计价';
CREATE INDEX idx_pur_subcontract_return_item_head ON pur_subcontract_return_item (return_id);
CREATE INDEX idx_pur_subcontract_return_item_component ON pur_subcontract_return_item (component_id);

-- 7) 科目：1408 委外加工物资（ASSET，非现金科目）
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1408', '委外加工物资', 'ASSET', 'ENABLED', FALSE, 'OPERATING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1408' AND tenant_id = 1 AND deleted = FALSE);

-- 8) 权限：委外加工（菜单 + 6 个按钮，逐条动态取号——一条语句多行会算出同一个 id，坑 56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'biz:purchase' AND deleted = FALSE LIMIT 1),
       '委外加工', 'purchase:subcontract', 'MENU', '/purchase/subcontracts', 15
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:subcontract' AND deleted = FALSE LIMIT 1),
       '新增/修改委外单', 'purchase:subcontract:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:subcontract' AND deleted = FALSE LIMIT 1),
       '删除委外单', 'purchase:subcontract:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract:delete');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:subcontract' AND deleted = FALSE LIMIT 1),
       '提交审批', 'purchase:subcontract:submit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract:submit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:subcontract' AND deleted = FALSE LIMIT 1),
       '审批/驳回', 'purchase:subcontract:audit', 'BUTTON', NULL, 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract:audit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:subcontract' AND deleted = FALSE LIMIT 1),
       '委外发料', 'purchase:subcontract:issue', 'BUTTON', NULL, 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract:issue');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:subcontract' AND deleted = FALSE LIMIT 1),
       '委外收货/退料', 'purchase:subcontract:receive', 'BUTTON', NULL, 6
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:subcontract:receive');

-- ADMIN 角色获得新权限（幂等，坑 48）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'purchase:subcontract%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
