CREATE TABLE ai_stream_runs (
  owner_id BIGINT NOT NULL,
  conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status ENUM('ACTIVE','COMPLETED','FAILED','CANCELLED') NOT NULL DEFAULT 'ACTIVE',
  last_sequence INT NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (owner_id, conversation_id, run_id),
  CONSTRAINT fk_ai_stream_conversation FOREIGN KEY (conversation_id) REFERENCES ai_conversations(id),
  CONSTRAINT fk_ai_stream_owner FOREIGN KEY (owner_id) REFERENCES users(id)
) ENGINE=InnoDB;

CREATE TABLE ai_stream_events (
  owner_id BIGINT NOT NULL,
  conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  event_sequence INT NOT NULL,
  event_type VARCHAR(32) CHARACTER SET ascii NOT NULL,
  event_data JSON NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (owner_id, conversation_id, run_id, event_sequence),
  CONSTRAINT fk_ai_stream_event_run FOREIGN KEY (owner_id, conversation_id, run_id)
      REFERENCES ai_stream_runs(owner_id, conversation_id, run_id)
) ENGINE=InnoDB;
