ALTER TABLE ai_conversations ADD COLUMN title VARCHAR(100) NOT NULL DEFAULT '文档会话' AFTER scope;
