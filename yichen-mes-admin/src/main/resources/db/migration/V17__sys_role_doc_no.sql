-- 角色继承 BaseEntity，但建表时漏了 doc_no：MyBatis-Plus 默认 SELECT 全列，
-- 角色列表/详情直接 500（column "doc_no" does not exist）。补齐即可，历史行留空。
ALTER TABLE sys_role ADD COLUMN IF NOT EXISTS doc_no VARCHAR(32);
