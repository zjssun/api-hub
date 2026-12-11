-- 账号体系恢复邮箱注册：users 加回 email 列（新注册账号），phone 保留且改为可空（存量手机号账号）
-- 登录兼容双通道：邮箱账号 email 非空 / 手机号账号 phone 非空，两者互斥其一为 NULL
ALTER TABLE users ADD COLUMN email VARCHAR(100) NULL AFTER id;
ALTER TABLE users MODIFY COLUMN phone VARCHAR(20) NULL;

-- MySQL 唯一索引允许多个 NULL：邮箱账号 phone=NULL、手机账号 email=NULL 互不冲突
ALTER TABLE users ADD UNIQUE KEY uk_users_email (email);

-- 注意：phone 列的唯一索引取决于建表时的原始定义（20261115 迁移由 email 改名而来，索引应已跟随）。
-- 请执行 SHOW INDEX FROM users; 确认 phone 列存在唯一索引，若无则补：
-- ALTER TABLE users ADD UNIQUE KEY uk_users_phone (phone);
-- （注册侧应用层另有查重兜底，索引是防并发的最后防线）

-- visitors/parse_history 的 user_phone 语义泛化为"账号标识"（邮箱或手机号），加宽容纳邮箱
ALTER TABLE visitors MODIFY COLUMN user_phone VARCHAR(100) NULL COMMENT '绑定用户账号(邮箱或手机号)，NULL=访客';
ALTER TABLE parse_history MODIFY COLUMN user_phone VARCHAR(100) NULL COMMENT '操作用户账号(邮箱或手机号)，NULL=访客';
