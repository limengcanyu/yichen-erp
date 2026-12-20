-- M28 销售承诺日：MES 交期承诺（ATP/CTP）算出的「我方答应哪天交」写回销售订单行。
-- 与 delivery_date（客户要求日）并存：承诺日可晚于/早于要求日，且**不参与 MRP 需求日**——
-- 用承诺日当需求日会让缺口被自己的承诺抹平，越算越松。
-- 可空不默认：NULL 表示「还没承诺过」，空值本身是有语义的，不能用订单日期兜底填上。
ALTER TABLE sales_order_item ADD COLUMN promised_date DATE;

COMMENT ON COLUMN sales_order_item.promised_date IS '承诺交货日（MES ATP/CTP 算完回写，或后续人工维护）；为空表示尚未承诺';

CREATE INDEX idx_so_item_promised ON sales_order_item (promised_date);
