-- M59-A 完工入库成本分项与退料识别（见 docs/production-cost-accounting-design.md）
--
-- 背景：M22-C 起 MES 已把「材料 / 人工 / 制造费用」三项随完工入库推给 ERP，但 ERP 只把它们
-- 加起来算单价，分项写进 remark 文本——报表读不到，也没法按工单解释成本构成。
-- 另外：完工入库与退料入库在流水里长得一模一样（都是 MES_IN + MES_WORK_ORDER），
-- MES 退料会带 sourceBizNo（原领料单号），但 ERP 一直没落库，导致分不出退料。
--
-- 全部可空：V63 之前的历史流水没有这些值，报表按「-」显示，不视为 0（0 与「没归集」是两回事）。

ALTER TABLE inv_transaction ADD COLUMN material_cost_amount DECIMAL(18,4);
ALTER TABLE inv_transaction ADD COLUMN labor_cost_amount DECIMAL(18,4);
ALTER TABLE inv_transaction ADD COLUMN overhead_cost_amount DECIMAL(18,4);
ALTER TABLE inv_transaction ADD COLUMN labor_minutes INTEGER;
ALTER TABLE inv_transaction ADD COLUMN source_biz_no VARCHAR(64);

COMMENT ON COLUMN inv_transaction.material_cost_amount IS '完工入库成本-材料分项（MES 推送，可空：历史行为 NULL）';
COMMENT ON COLUMN inv_transaction.labor_cost_amount IS '完工入库成本-人工分项（MES 推送，可空）';
COMMENT ON COLUMN inv_transaction.overhead_cost_amount IS '完工入库成本-制造费用分项（MES 附加率，可空）';
COMMENT ON COLUMN inv_transaction.labor_minutes IS '工单累计报工工时（分钟，MES 推送，可空）';
COMMENT ON COLUMN inv_transaction.source_biz_no IS '来源业务单号：MES 退料=原领料单号（非空即退料）；完工入库为空';

CREATE INDEX idx_inv_transaction_source_biz_no ON inv_transaction (source_biz_no);
