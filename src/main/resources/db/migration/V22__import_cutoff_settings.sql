CREATE TABLE IF NOT EXISTS import_cutoff_settings (
    id INT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    cutoff_date DATE,
    apply_to_document_date BOOLEAN NOT NULL DEFAULT FALSE
);

INSERT INTO import_cutoff_settings (id, cutoff_date, apply_to_document_date)
VALUES (1, NULL, FALSE)
ON CONFLICT (id) DO NOTHING;
