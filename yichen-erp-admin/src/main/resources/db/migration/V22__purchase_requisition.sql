-- ============================================
-- V22: 采购申请（请购单）
-- 状态机: DRAFT -> SUBMITTED -> APPROVED / REJECTED
--         REJECTED -> DRAFT; APPROVED -> CONVERTED -> CLOSED
-- 对标 SAP EBAN（采购申请）→ PO；MES 净需求通过开放平台推送
-- ============================================

CREATE TABLE pur_requisition (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT NOT NULL DEFAULT 0,
    doc_no             VARCHAR(32),
    version            INT DEFAULT 0,
    status             VARCHAR(16) DEFAULT 'DRAFT',   -- DRAFT/SUBMITTED/APPROVED/REJECTED/CONVERTED/CLOSED
    source_type        VARCHAR(16) DEFAULT 'MANUAL',  -- MANUAL 人工 / MES 系统推送
    external_no        VARCHAR(64),                   -- 外部单号（MES 需求批次号）
    request_date       DATE NOT NULL,
    requested_by       BIGINT,
    total_amount       DECIMAL(18,4) DEFAULT 0,
    auditor_id         BIGINT,
    audit_time         TIMESTAMP,
    converted_order_id BIGINT,
    converted_order_no VARCHAR(32),
    convert_time       TIMESTAMP,
    created_by         BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by         BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted            BOOLEAN DEFAULT FALSE,
    remark             VARCHAR(500)
);
CREATE UNIQUE INDEX uk_pur_requisition_doc_no ON pur_requisition (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_pur_requisition_status ON pur_requisition (tenant_id, status);
CREATE INDEX idx_pur_requisition_external ON pur_requisition (tenant_id, external_no);
COMMENT ON TABLE pur_requisition IS '采购申请头（请购单）';
COMMENT ON COLUMN pur_requisition.source_type IS 'MANUAL 人工 / MES 系统推送';
COMMENT ON COLUMN pur_requisition.external_no IS '外部单号：MES 需求批次号，用于跨系统反查';

CREATE TABLE pur_requisition_item (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),
    version        INT DEFAULT 0,
    requisition_id BIGINT NOT NULL,
    line_no        INT NOT NULL,
    material_id    BIGINT NOT NULL,
    quantity       DECIMAL(18,4) NOT NULL,
    price          DECIMAL(18,4) DEFAULT 0,
    amount         DECIMAL(18,4) DEFAULT 0,
    status         VARCHAR(16) DEFAULT 'ENABLED',
    created_by     BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN DEFAULT FALSE,
    remark         VARCHAR(500)
);
CREATE INDEX idx_pur_requisition_item_req ON pur_requisition_item (requisition_id);
CREATE INDEX idx_pur_requisition_item_material ON pur_requisition_item (material_id);
COMMENT ON TABLE pur_requisition_item IS '采购申请明细';

-- 菜单权限（挂在 22 采购管理下）；用 NOT EXISTS 兜住重复执行
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 116, 22, '采购申请', 'purchase:requisition', 'MENU', '/purchase/requisitions', 0
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 116 OR code = 'purchase:requisition');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 117, 116, '新增/修改申请', 'purchase:requisition:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 117 OR code = 'purchase:requisition:edit');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 118, 116, '删除申请', 'purchase:requisition:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 118 OR code = 'purchase:requisition:delete');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 119, 116, '提交申请', 'purchase:requisition:submit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 119 OR code = 'purchase:requisition:submit');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 120, 116, '审批/驳回', 'purchase:requisition:audit', 'BUTTON', NULL, 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 120 OR code = 'purchase:requisition:audit');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 121, 116, '转采购订单/关闭', 'purchase:requisition:convert', 'BUTTON', NULL, 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 121 OR code = 'purchase:requisition:convert');

-- ADMIN 角色自动获得（幂等；id 取当前最大值递增，避免与其它迁移撞号）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 116 AND 121
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
