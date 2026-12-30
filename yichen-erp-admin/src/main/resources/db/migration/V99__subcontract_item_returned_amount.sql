-- ============================================
-- M121 委外退料：订单行补「已退料金额」（V99）
--
-- 退货时 reduceItemIssued 会把 issued_component_amount 减掉（1408 余额必须同步减少），
-- 但收货摊料钱的分母是「订单数量」——直接拿净额摊，退 2 件后再收 4 件只会摊 4/6，
-- 剩 1/3 永久挂在 1408（真机：发 6 退 2 收 4，料钱只摊 14.9549，应摊 22.4324）。
--
-- 因此另立一列累计退料金额：分摊基数 = issued + returned（按订单量应摊的总料钱），
-- 转出上限仍取 issued − received（1408 的真实余额），两者分开，账才不会虚增。
-- ============================================

ALTER TABLE pur_subcontract_item
    ADD COLUMN IF NOT EXISTS returned_component_amount DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN pur_subcontract_item.returned_component_amount IS '本行累计已退料金额（M121）；分摊基数 = issued_component_amount + 本列';
