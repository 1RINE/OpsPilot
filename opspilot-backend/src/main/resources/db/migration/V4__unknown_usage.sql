ALTER TABLE llm_token_usage
 MODIFY input_tokens BIGINT NULL,
 MODIFY output_tokens BIGINT NULL,
 MODIFY cache_creation_tokens BIGINT NULL,
 MODIFY cache_read_tokens BIGINT NULL;
UPDATE llm_token_usage SET cache_creation_tokens=NULL, cache_read_tokens=NULL;
