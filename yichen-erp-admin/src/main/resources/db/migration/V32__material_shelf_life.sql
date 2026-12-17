-- M17 物料保质期：M16-C 的批次效期只有「手工填」一个来源，MES 完工带来的成品批次永远没有失效日期。
-- 保质期属于物料主数据（对标 SAP MHDHB），入库只需给生产日期，由 ERP 按物料保质期推算失效日期。
-- 0 或空 = 不按效期管控（与 M16-C「不知道效期就不做效期管控」的保守语义一致）。

ALTER TABLE base_material ADD COLUMN IF NOT EXISTS shelf_life_days INTEGER;

COMMENT ON COLUMN base_material.shelf_life_days IS '保质期天数（SAP MHDHB）：0 或空 = 不按效期管控';
