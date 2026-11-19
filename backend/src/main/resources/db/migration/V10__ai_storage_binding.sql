CREATE TABLE ai_storage_binding (
  singleton TINYINT NOT NULL PRIMARY KEY CHECK (singleton = 1),
  storage_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
) ENGINE=InnoDB;
