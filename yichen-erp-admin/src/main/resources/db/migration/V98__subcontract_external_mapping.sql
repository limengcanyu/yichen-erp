-- ============================================
-- M118 委外工序：委外加工单补跨系统映射位（V98）
--
-- 一张委外单 = MES 一个工单的一个委外工序。
-- external_no = MES 工单号，source_ref = 工序序号（如 030），
-- 两者组成业务键：同一工单同一工序永远只有一张委外单。
-- 只做普通索引不做唯一索引：逻辑删除会让唯一索引挡住重建（坑 17），查重在服务层。
-- ============================================

ALTER TABLE pur_subcontract ADD COLUMN external_no VARCHAR(64);
ALTER TABLE pur_subcontract ADD COLUMN source_type VARCHAR(32);
ALTER TABLE pur_subcontract ADD COLUMN source_ref  VARCHAR(64);

COMMENT ON COLUMN pur_subcontract.external_no IS '外部单号：MES 工单号（WOxxxx），跨系统反查锚点';
COMMENT ON COLUMN pur_subcontract.source_type IS '来源类型：MES_WO（MES 工单工序委外），手工开单为空';
COMMENT ON COLUMN pur_subcontract.source_ref  IS '来源定位：MES 工序序号（如 030），与 external_no 组成业务键';

CREATE INDEX idx_pur_subcontract_external ON pur_subcontract (tenant_id, external_no, source_ref);
