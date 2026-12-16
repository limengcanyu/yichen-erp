-- ============================================
-- V26: 采购订单记来源请购单（M12-H）
-- 转单生成的 PO 记录来源；手工/开放平台创建的保持为空
-- ============================================

ALTER TABLE purchase_order ADD COLUMN source_pr_id BIGINT;
ALTER TABLE purchase_order ADD COLUMN source_pr_no VARCHAR(32);
CREATE INDEX idx_purchase_order_source_pr ON purchase_order (tenant_id, source_pr_no);

COMMENT ON COLUMN purchase_order.source_pr_id IS '来源请购单 id（转单生成时写入）';
COMMENT ON COLUMN purchase_order.source_pr_no IS '来源请购单号（列表展示与筛选）';

-- 历史数据回填：老订单的来源只写在备注里，按备注精确匹配补齐
UPDATE purchase_order po
SET source_pr_id = pr.id, source_pr_no = pr.doc_no
FROM pur_requisition pr
WHERE po.deleted = FALSE AND pr.deleted = FALSE
  AND po.source_pr_no IS NULL
  AND po.remark = '由请购单 ' || pr.doc_no || ' 转入';
