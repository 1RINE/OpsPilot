ALTER TABLE tool_approval ADD risk_level VARCHAR(16) NOT NULL DEFAULT 'LOW',
 ADD matched_rules_json LONGTEXT NULL,
 ADD tool_version VARCHAR(16) NOT NULL DEFAULT '1',
 ADD execution_username VARCHAR(100) NULL,
 ADD target_hostname VARCHAR(253) NULL,
 ADD target_port INT NULL,
 ADD host_fingerprint VARCHAR(64) NULL;
UPDATE tool_approval SET risk_level='HIGH',matched_rules_json='["configuration-write"]' WHERE probe_id='write_remote_file';
