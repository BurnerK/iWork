ALTER TABLE tasks
    ADD COLUMN parts_snapshot JSON NULL,
    ADD COLUMN parts_revision BIGINT NOT NULL DEFAULT 0;
