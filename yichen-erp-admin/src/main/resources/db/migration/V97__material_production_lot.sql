-- M117：物料生产批量参数（最小生产量 + 生产舍入倍数）
--
-- 与 V96 的采购批量（min_order_qty / order_multiple）是两套语义：
--   采购批量 = 供应商侧约束（起订量、整箱/整托包装倍数）
--   生产批量 = 产线侧约束（一次最少干多少、按什么步长凑整）
-- 同一个物料会因「有没有生效 BOM」在自制/采购之间切换归类，两套字段各管一边、互不污染。
--
-- 取整顺序（两端代码写死同一个顺序）：先按生产舍入倍数向上取整，再抬到最小生产量。
-- 反序会越过一个步长（最小 60、舍入 10、需求 37：正序 60，反序 70）。
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS min_production_qty DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS production_rounding DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN base_material.min_production_qty IS '最小生产量（对标 SAP MARC-MINLOS 最小批量）：MES 自制件建议开工量不得低于此值；0 = 不设下限。只是建议依据，工单可改';
COMMENT ON COLUMN base_material.production_rounding IS '生产舍入倍数（对标 SAP MARC-LOSFX 舍入值）：MES 自制件建议开工量向上取整到该倍数；0 = 不取整。取整顺序固定为「先舍入、再抬到最小生产量」';
