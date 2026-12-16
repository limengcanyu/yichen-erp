-- M12-C：物料默认供应商 + 请购单拆单转单后的多单回链
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS default_supplier_id BIGINT;

ALTER TABLE pur_requisition ADD COLUMN IF NOT EXISTS converted_order_nos VARCHAR(500);

COMMENT ON COLUMN base_material.default_supplier_id IS '默认供应商：请购单按默认供应商自动转采购订单时使用';
COMMENT ON COLUMN pur_requisition.converted_order_nos IS '转单生成的全部采购订单号（按供应商拆单，逗号分隔）；converted_order_id/no 记首张';
