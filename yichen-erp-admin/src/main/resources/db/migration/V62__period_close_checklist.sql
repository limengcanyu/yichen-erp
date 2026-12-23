-- M58 关账前检查清单：放行留痕
-- force_reason/force_by/force_time：谁在什么时候以什么理由放行了关账例外
-- check_snapshot：放行当时的清单摘要 JSON（审计要看的是「他当时看到的是什么」）
ALTER TABLE fin_period ADD COLUMN IF NOT EXISTS force_reason VARCHAR(255);
ALTER TABLE fin_period ADD COLUMN IF NOT EXISTS force_by BIGINT;
ALTER TABLE fin_period ADD COLUMN IF NOT EXISTS force_time TIMESTAMP;
ALTER TABLE fin_period ADD COLUMN IF NOT EXISTS check_snapshot TEXT;

COMMENT ON COLUMN fin_period.force_reason IS '关账例外放行原因（有 WARN 项且放行时必填）';
COMMENT ON COLUMN fin_period.force_by IS '放行人';
COMMENT ON COLUMN fin_period.force_time IS '放行时间';
COMMENT ON COLUMN fin_period.check_snapshot IS '放行当时的关账检查清单摘要（JSON）';
