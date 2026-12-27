-- ============================================
-- V96: 物料采购批量参数（M114，设计见 docs/material-purchase-lot-design.md）
-- 真值只在 ERP，MES 通过物料增量同步（/open/v1/base/materials）落只读镜像
-- 存量行取 0 = 不约束，与上线前行为完全一致，无需回填
-- ============================================

ALTER TABLE base_material ADD COLUMN IF NOT EXISTS min_order_qty DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS order_multiple DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN base_material.min_order_qty IS '最小起订量（MOQ，对标 SAP MARC-MINBM / Odoo reordering rule min qty）：建议采购量不得低于此值；0 = 不设下限';
COMMENT ON COLUMN base_material.order_multiple IS '整箱/整托倍数（对标 SAP MARC-BSTRF rounding value）：建议采购量向上取整到该倍数；0 = 不取整。取整顺序固定为「先取整、再抬到 MOQ」';
