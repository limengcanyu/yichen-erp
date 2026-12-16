-- M12-F 请购单部分转单：行级已转数量（对标 SAP 采购申请「已分配数量」）
ALTER TABLE pur_requisition_item ADD COLUMN converted_qty DECIMAL(18,4) NOT NULL DEFAULT 0;

-- 历史单据回填：已经转过单（不论当前是已转单还是转单后关闭）的行视为全部已转，
-- 否则老单会显示「已转 0 / 请购 N」，看起来像没下过采购。
UPDATE pur_requisition_item i SET converted_qty = i.quantity
WHERE EXISTS (SELECT 1 FROM pur_requisition r
              WHERE r.id = i.requisition_id
                AND r.status IN ('CONVERTED', 'CLOSED')
                AND r.converted_order_id IS NOT NULL);
