-- ============================================
-- V103: 供应商价格协议（M136，设计见 docs/supplier-price-agreement-design.md）
--
-- 动机：物料只有全局参考价 purchase_price，年度框架价只能记在 Excel 里，
--       每次采购都要人工回查合同价；采购下单界面每条明细从 0 起手敲（PurchaseOrder.vue:443）。
--       本表把「供应商 × 物料 × 生效区间 × 单价」落成主数据，开单自动带价并记录来源。
--
-- 口径（设计 D1）：只做单一价，不做数量阶梯——采购谈的是年度框架价，量价差异走既有询价/比价（M49 采购报价单）。
--                 与 SAP 采购信息记录（EINA/EINE，ME11）的默认形态一致。
-- ============================================

CREATE TABLE pur_price_agreement (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),                              -- BaseEntity 列，本表不使用
    status       VARCHAR(16) NOT NULL DEFAULT 'ENABLED',   -- ENABLED / DISABLED（复用 BaseEntity.status）
    supplier_id  BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    price        DECIMAL(18,4) NOT NULL,                   -- 不含税单价（全线不含税，税额在发票侧算）
    valid_from   DATE,                                     -- NULL = 无起点（-∞）
    valid_to     DATE,                                     -- NULL = 无终点（+∞）
    version      INT DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);

COMMENT ON TABLE pur_price_agreement IS '供应商价格协议（M136）：供应商 × 物料 × 生效区间 × 不含税单价';
COMMENT ON COLUMN pur_price_agreement.price IS '不含税单价（设计 D7 风险对策）：含税/不含税口径混淆是最常见的错，字段与页面标签一律写「不含税」';
COMMENT ON COLUMN pur_price_agreement.valid_to IS '生效截止日（含）。NULL = 无终点；valid_to < valid_from 由应用层拒绝';

-- 并发兜底：同一供应商同物料同一生效起点只允许一条。
-- status 刻意不进索引——停用行仍占键，要替换就改这一行（与 M135 同口径，AGENTS 坑 240）
CREATE UNIQUE INDEX uk_pur_price_agreement
    ON pur_price_agreement (tenant_id, supplier_id, material_id,
                            COALESCE(valid_from, DATE '1900-01-01'))
    WHERE deleted = FALSE;

CREATE INDEX idx_pur_price_agreement_lookup
    ON pur_price_agreement (tenant_id, supplier_id, material_id);

-- 价格来源留痕（设计 D6）：采购订单行记「这段价是怎么来的」，手工议价不拦但留协议价快照
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS price_source VARCHAR(16);
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS agreement_id BIGINT;
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS agreement_price DECIMAL(18,4);

COMMENT ON COLUMN purchase_order_item.price_source IS '价格来源（M136）：AGREEMENT 协议价 / MATERIAL 物料参考进价 / MANUAL 手工录入 / NONE 无价；历史行为 NULL';
COMMENT ON COLUMN purchase_order_item.agreement_price IS '协议价快照（M136）：即使本行手工议价，也留下当时命中的协议价，供事后追溯';

-- 权限：管理供应商价格协议（取价接口复用采购组公共码 biz:purchase，不新增）
-- 一行一条 INSERT，id 动态取号（AGENTS 坑 48/56：写死 id 会撞已占号段且静默 0 行）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '供应商价格协议', 'purchase:price', 'MENU', '/purchase/price-agreements', 16
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'purchase:price' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code = 'purchase:price'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
