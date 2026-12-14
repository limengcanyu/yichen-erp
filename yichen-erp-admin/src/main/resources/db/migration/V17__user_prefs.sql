-- ============================================
-- V17: 用户界面偏好（配色 / 密度 / 圆角）
--      与前端 tokens.css 的 data-theme / data-density / data-radius 一一对应，
--      登录后随 /auth/me 下发，实现「换电脑也跟着走」。
--      存三列而非一个 JSON：口径明确、能加约束，后续按部门下发默认值也方便。
-- ============================================

ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS pref_theme   VARCHAR(32) DEFAULT 'forest';
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS pref_density VARCHAR(16) DEFAULT 'standard';
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS pref_radius  VARCHAR(16) DEFAULT 'standard';

COMMENT ON COLUMN sys_user.pref_theme   IS '界面配色主题（forest/indigo/teal/amber/violet/wine/cyan/dark）';
COMMENT ON COLUMN sys_user.pref_density IS '界面信息密度（compact/standard/loose）';
COMMENT ON COLUMN sys_user.pref_radius  IS '界面圆角风格（sharp/standard/round）';
