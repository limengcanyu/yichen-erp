-- M29 销售承诺达成率：按订单行回查「最后一批出库日」。
-- 达成率与承诺日预警的核心取数就是「给一批 order_item_id，取出库行 + 出库单日期」，
-- 而 sales_delivery_item 原来只有 (delivery_id) 单列索引，按 order_item_id 过滤会退化成顺序扫描。
CREATE INDEX IF NOT EXISTS idx_sales_delivery_item_order
    ON sales_delivery_item (tenant_id, order_item_id);

COMMENT ON INDEX idx_sales_delivery_item_order IS 'M29 承诺达成率：按订单行聚合最后出库日';
