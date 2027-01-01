-- ============================================
-- V102: 客户价格协议（M135，设计见 docs/customer-price-agreement-design.md）
--
-- 动机：物料只有全局参考价 sale_price，同一客户复购同一物料时单价靠销售手填，
--       复购价漂移、报价单转订单无从核对。本表把「客户 × 物料 × 数量下界 × 生效区间」落成主数据。
--
-- 阶梯口径（设计 D2）：只存下界 min_qty，上界由同客户同物料的下一档隐式封顶。
--       不存 max_qty——否则第二档只能是 NULL(=+∞)，[1,+∞) 与 [100,+∞) 天然重叠，
--       按「区间重叠」判据会把一组正确的阶梯价判成冲突（AGENTS 坑 24 的反面用法）。
-- ============================================

CREATE TABLE sal_price_agreement (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),                              -- BaseEntity 列，本表不使用
    status       VARCHAR(16) NOT NULL DEFAULT 'ENABLED',   -- ENABLED / DISABLED（复用 BaseEntity.status）
    customer_id  BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    min_qty      DECIMAL(18,4) NOT NULL DEFAULT 1,          -- 本档数量下界
    price        DECIMAL(18,4) NOT NULL,
    valid_from   DATE,                                      -- NULL = 无起点（-∞）
    valid_to     DATE,                                      -- NULL = 无终点（+∞）
    version      INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);

COMMENT ON TABLE sal_price_agreement IS '客户价格协议（M135）：客户 × 物料 × 数量下界 × 生效区间 × 单价';
COMMENT ON COLUMN sal_price_agreement.min_qty IS '本档数量下界（含）。上界由同客户同物料的下一个档位隐式封顶，不存 max_qty';
COMMENT ON COLUMN sal_price_agreement.valid_to IS '生效截止日（含）。NULL = 无终点；valid_to < valid_from 由应用层拒绝';

-- 并发兜底：同一客户同物料同一档位同一生效起点只允许一条。
-- status 刻意不进索引——停用行仍占键，要替换就改这一行（设计 D5）
CREATE UNIQUE INDEX uk_sal_price_agreement
    ON sal_price_agreement (tenant_id, customer_id, material_id, min_qty,
                            COALESCE(valid_from, DATE '1900-01-01'))
    WHERE deleted = FALSE;

CREATE INDEX idx_sal_price_agreement_lookup
    ON sal_price_agreement (tenant_id, customer_id, material_id);

-- 价格来源留痕（设计 D6）：单据行记「这段价是怎么来的」，手工改价不拦但留协议价快照
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS price_source VARCHAR(16);
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS agreement_id BIGINT;
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS agreement_price DECIMAL(18,4);

ALTER TABLE sales_quotation_item ADD COLUMN IF NOT EXISTS price_source VARCHAR(16);
ALTER TABLE sales_quotation_item ADD COLUMN IF NOT EXISTS agreement_id BIGINT;
ALTER TABLE sales_quotation_item ADD COLUMN IF NOT EXISTS agreement_price DECIMAL(18,4);

COMMENT ON COLUMN sales_order_item.price_source IS '价格来源（M135）：AGREEMENT 协议价 / MATERIAL 物料参考价 / MANUAL 手工录入 / NONE 无价；历史行为 NULL';
COMMENT ON COLUMN sales_order_item.agreement_price IS '协议价快照（M135）：即使本行手工改价，也留下当时命中的协议价，供事后追溯';
COMMENT ON COLUMN sales_quotation_item.price_source IS '价格来源（M135）：口径同 sales_order_item.price_source（此处 price 是折扣前基价）';
COMMENT ON COLUMN sales_quotation_item.agreement_price IS '协议价快照（M135）：口径同 sales_order_item.agreement_price';

-- 权限：管理客户价格协议（取价接口复用销售组公共码 biz:sales，不新增）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '客户价格协议', 'sales:price', 'MENU', '/sales/price-agreements', 74
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:price' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code = 'sales:price'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
