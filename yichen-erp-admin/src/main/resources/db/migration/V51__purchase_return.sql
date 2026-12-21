-- M43 采购退货单：单据、可退数量、权限
-- 设计见 docs/purchase-return-design.md

-- 1. 采购退货单头（表名对齐既有 purchase_* 前缀）
CREATE TABLE purchase_return (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32),
    status        VARCHAR(16) DEFAULT 'DRAFT',   -- DRAFT / SUBMITTED / APPROVED / REJECTED
    supplier_id   BIGINT NOT NULL,               -- 一张退货单只有一个供应商
    warehouse_id  BIGINT NOT NULL,               -- 必须等于来源入库单的仓（审核时校验）
    return_date   DATE NOT NULL,
    return_reason VARCHAR(32),                   -- QUALITY / OVER_DELIVERY / WRONG_ITEM / PRICE / OTHER
    total_qty     DECIMAL(18,4) DEFAULT 0,
    total_amount  DECIMAL(18,4) DEFAULT 0,
    auditor_id    BIGINT,
    audit_time    TIMESTAMP,
    reject_reason VARCHAR(500),
    version       INT DEFAULT 0,
    created_by    BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by    BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted       BOOLEAN DEFAULT FALSE,
    remark        VARCHAR(500)
);
CREATE UNIQUE INDEX uk_purchase_return_doc_no ON purchase_return (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_purchase_return_supplier ON purchase_return (supplier_id);
CREATE INDEX idx_purchase_return_status ON purchase_return (tenant_id, status);
COMMENT ON TABLE purchase_return IS '采购退货单头（M43）：引用原入库行、按原价原批次退货';

-- 2. 采购退货单行：必须引用原入库行
CREATE TABLE purchase_return_item (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    version         INT DEFAULT 0,
    return_id       BIGINT NOT NULL,
    receive_item_id BIGINT NOT NULL,             -- 来源入库行（必填，价格与批次从它继承）
    receive_id      BIGINT NOT NULL,             -- 来源入库单（冗余：应付冲减与凭证要用）
    order_item_id   BIGINT,                      -- 可空：无订单的入库
    material_id     BIGINT NOT NULL,
    batch_no        VARCHAR(64),                 -- 从入库行继承，退货必须同批
    quantity        DECIMAL(18,4) NOT NULL,
    price           DECIMAL(18,4) NOT NULL,      -- 原入库单价，服务端强制取
    amount          DECIMAL(18,4) NOT NULL,      -- quantity * price
    row_status      VARCHAR(16) DEFAULT 'NORMAL',
    status          VARCHAR(16) DEFAULT 'ENABLED',
    created_by      BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN DEFAULT FALSE,
    remark          VARCHAR(500)
);
CREATE INDEX idx_purchase_return_item_head ON purchase_return_item (return_id);
CREATE INDEX idx_purchase_return_item_receive_item ON purchase_return_item (receive_item_id);
COMMENT ON TABLE purchase_return_item IS '采购退货单行（M43）';

-- 3. 入库行补「已退数量」：可退 = quantity - returned_qty
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0;

-- 4. 权限（挂 22 采购管理，排在采购入库之后）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 137, 22, '采购退货', 'purchase:return', 'MENU', '/purchase/returns', 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 137 OR code = 'purchase:return');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 138, 137, '新增/修改退货', 'purchase:return:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 138 OR code = 'purchase:return:edit');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 139, 137, '删除退货', 'purchase:return:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 139 OR code = 'purchase:return:delete');
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 140, 137, '审核退货', 'purchase:return:audit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 140 OR code = 'purchase:return:audit');

-- 5. ADMIN 角色获得新权限（幂等；id 取当前最大值递增，避免与其它迁移撞号）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND (p.id BETWEEN 137 AND 140 OR p.code LIKE 'purchase:return%')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
