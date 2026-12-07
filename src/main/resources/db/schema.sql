CREATE TABLE IF NOT EXISTS documents (
    id TEXT PRIMARY KEY,
    supplier_id TEXT NOT NULL,
    filename TEXT NOT NULL,
    file_sha256 TEXT NOT NULL,
    file_size_bytes INTEGER NOT NULL,
    storage_path TEXT NOT NULL,
    page_count INTEGER,
    created_at TEXT NOT NULL,
    UNIQUE (supplier_id, file_sha256)
);

CREATE TABLE IF NOT EXISTS jobs (
    id TEXT PRIMARY KEY,
    document_id TEXT NOT NULL UNIQUE REFERENCES documents(id),
    workflow_id TEXT NOT NULL UNIQUE,
    status TEXT NOT NULL,
    review_version INTEGER NOT NULL DEFAULT 0,
    failure_reason TEXT,
    parsed_artifact_path TEXT,
    candidate_json TEXT,
    issues_json TEXT NOT NULL DEFAULT '[]',
    batch_id TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS quote_batches (
    id TEXT PRIMARY KEY,
    source_document_id TEXT NOT NULL UNIQUE REFERENCES documents(id),
    job_id TEXT NOT NULL UNIQUE REFERENCES jobs(id),
    supplier_id TEXT NOT NULL,
    quote_number TEXT,
    quote_date TEXT,
    default_currency TEXT,
    item_count INTEGER NOT NULL,
    ingested_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS quote_items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL REFERENCES quote_batches(id) ON DELETE CASCADE,
    line_no INTEGER NOT NULL,
    sku TEXT NOT NULL,
    item_name TEXT NOT NULL,
    quantity TEXT NOT NULL,
    unit TEXT NOT NULL,
    canonical_unit TEXT NOT NULL,
    unit_price TEXT NOT NULL,
    currency TEXT NOT NULL,
    line_subtotal TEXT,
    evidence_page_no INTEGER NOT NULL,
    evidence_quote TEXT NOT NULL,
    override_subtotal_mismatch INTEGER NOT NULL DEFAULT 0,
    override_reason TEXT,
    UNIQUE (batch_id, line_no)
);

CREATE TABLE IF NOT EXISTS review_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id TEXT NOT NULL REFERENCES jobs(id),
    review_version INTEGER NOT NULL,
    request_id TEXT NOT NULL,
    action TEXT NOT NULL,
    reviewer TEXT NOT NULL,
    reason TEXT NOT NULL,
    before_candidate_json TEXT,
    after_candidate_json TEXT,
    validation_passed INTEGER NOT NULL,
    issues_after_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    UNIQUE (job_id, review_version, request_id)
);

CREATE INDEX IF NOT EXISTS idx_jobs_status ON jobs(status);
CREATE INDEX IF NOT EXISTS idx_quote_items_sku ON quote_items(sku);
CREATE INDEX IF NOT EXISTS idx_review_records_job ON review_records(job_id, created_at);
