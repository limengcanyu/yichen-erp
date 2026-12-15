-- sys_org 补齐 BaseEntity 的 doc_no 字段
-- 与 V2 给 sys_role 补 doc_no 同因：实体继承 BaseEntity 后，默认查询会 SELECT 全部映射列，
-- 缺列会直接 500（Unknown column）。组织默认不走单据编号，因此保持可空、不写值。
ALTER TABLE sys_org ADD COLUMN IF NOT EXISTS doc_no VARCHAR(32);
