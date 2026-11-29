ALTER TABLE ssh_host ADD agent_host_id BIGINT NULL;
ALTER TABLE ssh_host ADD CONSTRAINT fk_agent_host FOREIGN KEY(agent_host_id) REFERENCES ssh_host(id);
