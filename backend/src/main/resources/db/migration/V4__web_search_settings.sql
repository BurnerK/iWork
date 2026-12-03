CREATE TABLE web_search_settings (
    id INT PRIMARY KEY,
    revision BIGINT NOT NULL,
    provider VARCHAR(16) NOT NULL,
    instance_url VARCHAR(2048) NOT NULL,
    encrypted_key TEXT NULL
);
INSERT INTO web_search_settings (id, revision, provider, instance_url) VALUES (1, 0, '', '');
