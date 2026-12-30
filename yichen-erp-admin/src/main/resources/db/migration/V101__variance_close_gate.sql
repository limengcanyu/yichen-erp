-- M127：5002 差异结转的口径闸门（design: docs/variance-close-gate-design.md D2）
--
-- 账面余额被「重估凭证多记 / 完工未拆行 / 口径订正」三块污染时，直接结转会把非差异摊进存货。
-- 闸门默认拦住；强制放行必须留痕，这两列就是「谁在什么情况下强推了」。
ALTER TABLE inv_cost_variance_close ADD COLUMN IF NOT EXISTS forced BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE inv_cost_variance_close ADD COLUMN IF NOT EXISTS force_reason VARCHAR(500);

COMMENT ON COLUMN inv_cost_variance_close.forced IS 'M127：余额含非差异（污染）时强制结转的标记，TRUE 表示这张结转单摊过不可信金额';
COMMENT ON COLUMN inv_cost_variance_close.force_reason IS 'M127：强制结转的原因（页面勾选框 + 用户填写），false 时为空';
