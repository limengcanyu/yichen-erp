-- ============================================
-- V57: 采购报价单（M49）
--
-- 补齐采购链路的询价前段：供应商报价 → （比价选优）→ 转采购订单。
-- 与 M48 销售报价单互为镜像，但有三处刻意不同（docs/purchase-quotation-design.md §4.3）：
--   ① 明细去重键是「物料 + 交期」而不是物料级——采购订单的校验就是 materialId@deliveryDate
--      （M24-F 为「请购拆行转单」改的），报价单作为源单必须不比目标单宽松，否则同物料分两批到货录不进来。
--   ② 一个供应商而非一个客户。
--   ③ 多一个横向比价只读接口（同物料、多供应商、按折后单价升序）。
--
-- 报价单不产生任何业务副作用：不进在途（在途 = 已审核 PO 未收 + 未转单 PR 两段）、
-- 不碰库存、不出应付与凭证、不进 MRP 供给池。唯一出口是「转 PO」。
--
-- 状态机: DRAFT -> SUBMITTED -> APPROVED -> CONVERTED（终态）
--         SUBMITTED -> REJECTED -> DRAFT；SUBMITTED/APPROVED -> CLOSED
-- 过期不落状态：由 valid_until < today 动态判定（不引定时任务）。
--
-- 金额口径与 M48 完全一致：unit_price = price × (1 - discount_rate/100) 保留 4 位 HALF_UP，
--          amount = unit_price × quantity 保留 4 位 HALF_UP。
--          转单时把 unit_price 原样写进 purchase_order_item.price，
--          于是「报价单金额 ≡ 转单后订单金额」恒等。
-- ============================================

-- 报价单头
CREATE TABLE pur_quotation (
    id                     BIGINT PRIMARY KEY,
    tenant_id              BIGINT NOT NULL DEFAULT 0,
    doc_no                 VARCHAR(32),
    version                INT DEFAULT 0,
    supplier_id            BIGINT NOT NULL,
    quotation_date         DATE NOT NULL,
    valid_until            DATE,                        -- NULL = 长期有效
    payment_days           INT,                         -- NULL = 转单时用供应商 credit_days
    total_amount           DECIMAL(18,4) DEFAULT 0,
    status                 VARCHAR(16) DEFAULT 'DRAFT',
    auditor_id             BIGINT,
    audit_time             TIMESTAMP,
    converted_order_id     BIGINT,                       -- 转成的采购订单（精确跳转）
    converted_order_no     VARCHAR(32),                  -- 订单号快照
    converted_time         TIMESTAMP,
    source_requisition_id  BIGINT,                       -- 可选来源请购单，纯展示不校验
    source_requisition_no  VARCHAR(32),
    created_by             BIGINT,
    created_time           TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by             BIGINT,
    updated_time           TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted                BOOLEAN DEFAULT FALSE,
    remark                 VARCHAR(500)
);
CREATE UNIQUE INDEX uk_pur_quotation_doc_no ON pur_quotation (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_pur_quotation_supplier ON pur_quotation (tenant_id, supplier_id);
CREATE INDEX idx_pur_quotation_status ON pur_quotation (tenant_id, status, valid_until);
COMMENT ON TABLE pur_quotation IS '采购报价单头（M49，对标 SAP 报价 ME47）';
COMMENT ON COLUMN pur_quotation.valid_until IS '报价有效期至，NULL = 长期有效；过期后不允许提交与转单';
COMMENT ON COLUMN pur_quotation.source_requisition_no IS '来源请购单号快照，仅追溯用，不参与任何校验';

ALTER TABLE pur_quotation DROP CONSTRAINT IF EXISTS ck_pur_quotation_status;
ALTER TABLE pur_quotation ADD CONSTRAINT ck_pur_quotation_status
    CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED', 'CONVERTED', 'CLOSED'));

-- 报价单明细
CREATE TABLE pur_quotation_item (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32),
    version       INT DEFAULT 0,
    quotation_id  BIGINT NOT NULL,
    material_id   BIGINT NOT NULL,
    quantity      DECIMAL(18,4) NOT NULL,
    price         DECIMAL(18,4) DEFAULT 0,          -- 供应商原价（不含税，本项目 PO 无税模型）
    discount_rate DECIMAL(5,2) DEFAULT 0,           -- 行折扣率 0~100
    unit_price    DECIMAL(18,4) DEFAULT 0,          -- 折后单价（物化，转单价源）
    amount        DECIMAL(18,4) DEFAULT 0,          -- unit_price × quantity
    delivery_date DATE,                             -- 供应商承诺交期；空 = 转单时按物料 lead_time_days 推算
    status        VARCHAR(16) DEFAULT 'ENABLED',    -- BaseEntity.status 映射（与 purchase_order_item 同构）
    created_by    BIGINT,
    created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by    BIGINT,
    updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted       BOOLEAN DEFAULT FALSE,
    remark        VARCHAR(500)
);
CREATE INDEX idx_pur_quotation_item_head ON pur_quotation_item (quotation_id);
CREATE INDEX idx_pur_quotation_item_material ON pur_quotation_item (tenant_id, material_id);
COMMENT ON TABLE pur_quotation_item IS '采购报价单明细（M49）';
COMMENT ON COLUMN pur_quotation_item.discount_rate IS '行折扣率 0~100，100 = 免费样品（0 金额行）';
COMMENT ON COLUMN pur_quotation_item.unit_price IS '折后单价 = price × (1 - discount_rate/100)，4 位 HALF_UP';

ALTER TABLE pur_quotation_item DROP CONSTRAINT IF EXISTS ck_pur_quotation_item_discount;
ALTER TABLE pur_quotation_item ADD CONSTRAINT ck_pur_quotation_item_discount
    CHECK (discount_rate >= 0 AND discount_rate <= 100);

-- 采购订单的报价来源（与既有 source_pr_id/source_pr_no 同构；实体字段必须同批加，坑 15）
ALTER TABLE purchase_order ADD COLUMN IF NOT EXISTS source_quotation_id BIGINT;
ALTER TABLE purchase_order ADD COLUMN IF NOT EXISTS source_quotation_no VARCHAR(32);
CREATE INDEX IF NOT EXISTS idx_purchase_order_source_quotation ON purchase_order (tenant_id, source_quotation_id);
COMMENT ON COLUMN purchase_order.source_quotation_id IS '来源采购报价单（M49，转单生成时写入）';
COMMENT ON COLUMN purchase_order.source_quotation_no IS '来源报价单号快照';

-- 权限（挂 biz:purchase；id 动态取，坑 48：绝不写死号段；一条一行，坑 56）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'biz:purchase' AND deleted = FALSE LIMIT 1),
       '采购报价单', 'purchase:quotation', 'MENU', '/purchase/quotations', 14
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:quotation' AND deleted = FALSE LIMIT 1),
       '新增/修改报价', 'purchase:quotation:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:quotation' AND deleted = FALSE LIMIT 1),
       '提交报价', 'purchase:quotation:submit', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation:submit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:quotation' AND deleted = FALSE LIMIT 1),
       '审核/驳回报价', 'purchase:quotation:audit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation:audit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:quotation' AND deleted = FALSE LIMIT 1),
       '转采购订单', 'purchase:quotation:convert', 'BUTTON', NULL, 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation:convert');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:quotation' AND deleted = FALSE LIMIT 1),
       '关闭报价', 'purchase:quotation:close', 'BUTTON', NULL, 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation:close');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'purchase:quotation' AND deleted = FALSE LIMIT 1),
       '删除报价', 'purchase:quotation:delete', 'BUTTON', NULL, 6
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:quotation:delete');

-- ADMIN 角色获得新权限（幂等）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'purchase:quotation%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
