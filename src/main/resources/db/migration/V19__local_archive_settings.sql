CREATE TABLE IF NOT EXISTS local_archive_settings (
    id INT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    directory_path TEXT NOT NULL DEFAULT ''
);

INSERT INTO local_archive_settings (id, enabled, directory_path)
VALUES (1, FALSE, '')
ON CONFLICT (id) DO NOTHING;
