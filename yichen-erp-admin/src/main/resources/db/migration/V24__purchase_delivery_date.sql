-- M12-D：采购交期与到货逾期提醒
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS lead_time_days INT DEFAULT 0;
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS delivery_date DATE;
ALTER TABLE purchase_order ADD COLUMN IF NOT EXISTS delivery_date DATE;

COMMENT ON COLUMN base_material.lead_time_days IS '采购提前期（天）：下单时按它推算预计到货日，0=未维护';
COMMENT ON COLUMN purchase_order_item.delivery_date IS '行级预计到货日（对标 SAP EINDT）';
COMMENT ON COLUMN purchase_order.delivery_date IS '头级冗余：明细最早交期，列表筛选逾期用';
