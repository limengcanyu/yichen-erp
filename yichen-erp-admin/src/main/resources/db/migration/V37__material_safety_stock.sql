-- 物料安全库存（M24-D）：MRP 净需求按「毛需求 + 安全库存 − 供给」计算
-- 对标 SAP MARC-EISBE（Safety Stock）。真值只在 ERP，MES 通过物料增量同步落只读镜像（md_material.safety_stock）。
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS safety_stock DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN base_material.safety_stock IS '安全库存（SAP MARC-EISBE）：MRP 净需求按「毛需求 + 安全库存 - 供给」计算，0 = 不设安全库存';
