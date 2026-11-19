CREATE TABLE ai_index_jobs (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  state ENUM('PENDING','RUNNING','SUCCEEDED','FAILED','CANCELLED') NOT NULL DEFAULT 'PENDING',
  attempts INT NOT NULL DEFAULT 0,
  ready_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
  lease_until DATETIME(6),
  error_code VARCHAR(48),
  chunk_count INT,
  index_version VARCHAR(80),
  UNIQUE KEY uq_ai_file_version (owner_id, file_id, version),
  KEY ix_ai_job_ready (state, ready_at, id),
  KEY ix_ai_job_lease (state, lease_until),
  CONSTRAINT fk_ai_index_owned_file FOREIGN KEY (owner_id, file_id) REFERENCES user_files(owner_id, id)
) ENGINE=InnoDB;

CREATE TABLE ai_conversations (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  scope JSON NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  deleted_at DATETIME(6),
  KEY ix_ai_conversations (owner_id, deleted_at, created_at, id),
  CONSTRAINT fk_ai_conversations_owner FOREIGN KEY (owner_id) REFERENCES users(id)
) ENGINE=InnoDB;
