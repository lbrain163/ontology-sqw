-- 仅增加可分配的业务角色。旧访客账号须在更换公开口令后单独授权。
INSERT INTO sys_role (code, name, menus, data_scope, scope_level, description)
VALUES ('demo_operator', '演示操作员', '全部业务菜单', '全部', '全部', '可操作全部业务模块，不含系统管理');
