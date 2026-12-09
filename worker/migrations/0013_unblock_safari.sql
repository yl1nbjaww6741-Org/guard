-- One-off, explicitly requested by the user on 2026-12-09: Safari was
-- blocked from the dashboard by accident and the user asked for the
-- 24h ratchet to be bypassed with a direct D1 write (after being told
-- it was a bypass). Not a pattern to reuse - every other loosening goes
-- through ratchet.ts.
--
-- Matches Safari's own Santa identifiers exactly (not a LIKE), so
-- Safari Technology Preview and other browser blocks are untouched.
-- Same effect as db.ts's applyLoosen: flip to REMOVE and clear synced_at
-- so the next Santa sync sends the removal.

UPDATE pending_loosen_requests
SET cancelled_at = CAST(strftime('%s', 'now') AS INTEGER) * 1000
WHERE applied_at IS NULL
  AND cancelled_at IS NULL
  AND rule_id IN (
    SELECT id FROM rules
    WHERE policy = 'BLOCKLIST'
      AND identifier IN ('platform:com.apple.Safari', 'com.apple.Safari')
  );

UPDATE rules
SET policy = 'REMOVE',
    synced_at = NULL,
    updated_at = CAST(strftime('%s', 'now') AS INTEGER) * 1000
WHERE policy = 'BLOCKLIST'
  AND identifier IN ('platform:com.apple.Safari', 'com.apple.Safari');

-- Shows in the workflow log what's left for Safari after the change.
SELECT id, identifier, rule_type, policy, device_id FROM rules
WHERE identifier LIKE '%Safari%';
