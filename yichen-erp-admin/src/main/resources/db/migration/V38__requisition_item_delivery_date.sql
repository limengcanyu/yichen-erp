-- M24-F 请购单行需求到货日：MES 落单时按 MRP 需求日推，MRP 净需求据此把在途按时间分档。
-- 可空不默认：历史 PR 与手工急件本来没交期，凭空补「今天 + N 天」等于伪造业务事实。
ALTER TABLE pur_requisition_item ADD COLUMN delivery_date DATE;

COMMENT ON COLUMN pur_requisition_item.delivery_date IS '需求到货日（MES 落单按 MRP 需求日推）；为空表示未指定，MRP 侧按无日期供给处理';
