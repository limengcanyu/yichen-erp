-- 销售订单交期（M24-A）：行级真值 + 头级冗余（对标 SAP 销售订单行 EDATU、采购 M12-D 的同构做法）
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS delivery_date DATE;
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS delivery_date DATE;

COMMENT ON COLUMN sales_order_item.delivery_date IS '行级交货期（客户要求到货日；空 = 建单时取订单日期）';
COMMENT ON COLUMN sales_order.delivery_date IS '头级冗余：明细最早交期，列表筛选与 MRP 取需求日用；真值在行';

-- 历史单回填：行取订单日期，头取行最早
UPDATE sales_order_item i
   SET delivery_date = o.order_date
  FROM sales_order o
 WHERE o.id = i.order_id
   AND i.delivery_date IS NULL;

UPDATE sales_order o
   SET delivery_date = (SELECT MIN(i.delivery_date) FROM sales_order_item i WHERE i.order_id = o.id)
 WHERE o.delivery_date IS NULL;

CREATE INDEX IF NOT EXISTS idx_sales_order_delivery ON sales_order (tenant_id, delivery_date);
CREATE INDEX IF NOT EXISTS idx_sales_order_item_delivery ON sales_order_item (delivery_date);
