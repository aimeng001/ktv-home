-- Internal persistent watermarks for one-time / scan-gated startup work.
-- Deliberately isolated from the user-editable settings table (AGENTS.md §4).
CREATE TABLE IF NOT EXISTS runtime_bootstrap_watermarks (
    watermark_key VARCHAR(64) PRIMARY KEY,
    scan_generation BIGINT NOT NULL DEFAULT -1,
    metadata_policy_version INTEGER NOT NULL DEFAULT 0,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
