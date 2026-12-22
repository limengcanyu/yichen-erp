-- ============================================
-- V56: 销售报价单（M48）
--
-- 补齐销售链路的商务前段：报价 → （客户确认）→ 转销售订单。
-- 报价单不产生任何业务副作用：不占信用额度、不进 MRP 待交行、不碰库存、不出应收与凭证。
--
-- 状态机: DRAFT -> SUBMITTED -> APPROVED -> CONVERTED（终态）
--         SUBMITTED -> REJECTED -> DRAFT；DRAFT/SUBMITTED/APPROVED -> CLOSED
-- 过期不落状态：由 valid_until < today 动态判定（不引定时任务）。
--
-- 金额口径：unit_price = price × (1 - discount_rate/100) 保留 4 位 HALF_UP，
--          amount = unit_price × quantity 保留 4 位 HALF_UP。
--          转单时把 unit_price 原样写进 sales_order_item.price，
--          于是「报价单金额 ≡ 转单后订单金额」恒等（设计 §5①）。
-- ============================================

-- 报价单头
CREATE TABLE sales_quotation (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT NOT NULL DEFAULT 0,
    doc_no             VARCHAR(32),
    version            INT DEFAULT 0,
    customer_id        BIGINT NOT NULL,
    quotation_date     DATE NOT NULL,
    valid_until        DATE,                        -- NULL = 长期有效（SAP VBAK-ANGDT 空同义）
    payment_days       INT,                         -- 报价含账期条件，转单继承；NULL = 用客户账期
    total_amount       DECIMAL(18,4) DEFAULT 0,
    status             VARCHAR(16) DEFAULT 'DRAFT',  -- DRAFT/SUBMITTED/APPROVED/REJECTED/CONVERTED/CLOSED
    auditor_id         BIGINT,
    audit_time         TIMESTAMP,
    converted_order_id BIGINT,                       -- 转成的销售订单（精确跳转）
    converted_order_no VARCHAR(32),                  -- 订单号快照（订单被删后仍可审计）
    converted_time     TIMESTAMP,
    created_by         BIGINT,
    created_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by         BIGINT,
    updated_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted            BOOLEAN DEFAULT FALSE,
    remark             VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sales_quotation_doc_no ON sales_quotation (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_sales_quotation_customer ON sales_quotation (tenant_id, customer_id);
CREATE INDEX idx_sales_quotation_status ON sales_quotation (tenant_id, status, valid_until);
COMMENT ON TABLE sales_quotation IS '销售报价单头（M48）';
COMMENT ON COLUMN sales_quotation.valid_until IS '报价有效期至，NULL = 长期有效；过期后不允许提交与转单';

ALTER TABLE sales_quotation DROP CONSTRAINT IF EXISTS ck_sales_quotation_status;
ALTER TABLE sales_quotation ADD CONSTRAINT ck_sales_quotation_status
    CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED', 'CONVERTED', 'CLOSED'));

-- 报价单明细
CREATE TABLE sales_quotation_item (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32),
    version       INT DEFAULT 0,
    quotation_id  BIGINT NOT NULL,
    material_id   BIGINT NOT NULL,
    quantity      DECIMAL(18,4) NOT NULL,
    price         DECIMAL(18,4) DEFAULT 0,          -- 标准单价（报价原价）
    discount_rate DECIMAL(5,2) DEFAULT 0,           -- 行折扣率 0~100
    unit_price    DECIMAL(18,4) DEFAULT 0,          -- 折后单价（物化，转单价源）
    amount        DECIMAL(18,4) DEFAULT 0,          -- unit_price × quantity
    delivery_date DATE,                             -- 预计交期，转单继承为订单行交期
    status        VARCHAR(16) DEFAULT 'ENABLED',    -- BaseEntity.status 映射（与 sales_order_item 同构）
    created_by    BIGINT,
    created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by    BIGINT,
    updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted       BOOLEAN DEFAULT FALSE,
    remark        VARCHAR(500)
);
CREATE INDEX idx_sales_quotation_item_head ON sales_quotation_item (quotation_id);
COMMENT ON TABLE sales_quotation_item IS '销售报价单明细（M48）';
COMMENT ON COLUMN sales_quotation_item.discount_rate IS '行折扣率 0~100，100 = 赠送（0 金额行）';
COMMENT ON COLUMN sales_quotation_item.unit_price IS '折后单价 = price × (1 - discount_rate/100)，4 位 HALF_UP';

ALTER TABLE sales_quotation_item DROP CONSTRAINT IF EXISTS ck_sales_quotation_item_discount;
ALTER TABLE sales_quotation_item ADD CONSTRAINT ck_sales_quotation_item_discount
    CHECK (discount_rate >= 0 AND discount_rate <= 100);

-- 订单的报价来源（双向留痕的另一半；实体字段必须同批加，坑 15）
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS source_quotation_id BIGINT;
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS source_quotation_no VARCHAR(32);
CREATE INDEX IF NOT EXISTS idx_sales_order_source_quotation ON sales_order (tenant_id, source_quotation_id);
COMMENT ON COLUMN sales_order.source_quotation_id IS '来源销售报价单（M48，转单生成时写入）';
COMMENT ON COLUMN sales_order.source_quotation_no IS '来源报价单号快照';

-- 权限（挂 biz:sales；id 动态取，坑 48：绝不写死号段）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'biz:sales' AND deleted = FALSE LIMIT 1),
       '销售报价单', 'sales:quotation', 'MENU', '/sales/quotations', 12
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:quotation' AND deleted = FALSE LIMIT 1),
       '新增/修改报价', 'sales:quotation:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:quotation' AND deleted = FALSE LIMIT 1),
       '提交报价', 'sales:quotation:submit', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation:submit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:quotation' AND deleted = FALSE LIMIT 1),
       '审核/驳回报价', 'sales:quotation:audit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation:audit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:quotation' AND deleted = FALSE LIMIT 1),
       '转销售订单', 'sales:quotation:convert', 'BUTTON', NULL, 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation:convert');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:quotation' AND deleted = FALSE LIMIT 1),
       '关闭报价', 'sales:quotation:close', 'BUTTON', NULL, 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation:close');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:quotation' AND deleted = FALSE LIMIT 1),
       '删除报价', 'sales:quotation:delete', 'BUTTON', NULL, 6
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:quotation:delete');

-- ADMIN 角色获得新权限（幂等；role_permission id 取当前最大值 + 行号）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'sales:quotation%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
