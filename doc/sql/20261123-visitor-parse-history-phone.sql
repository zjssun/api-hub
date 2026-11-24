-- visitors 记录绑定用户（NULL=访客，登录过的设备打上最近登录手机号）
ALTER TABLE visitors ADD COLUMN user_phone VARCHAR(20) NULL COMMENT '绑定用户手机号，NULL=访客';

-- parse_history 记录操作用户（NULL=访客）
ALTER TABLE parse_history ADD COLUMN user_phone VARCHAR(20) NULL COMMENT '操作用户手机号，NULL=访客';
