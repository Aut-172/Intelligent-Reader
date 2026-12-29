WITH revision_bounds AS (
    SELECT account_id, count(*) AS entries, min(revision) AS earliest, max(revision) AS latest
    FROM identity_sync.account_change_log
    GROUP BY account_id
), latest_changes AS (
    SELECT DISTINCT ON (account_id, entity_type, entity_id)
        account_id, entity_type, entity_id, revision, deleted, payload
    FROM identity_sync.account_change_log
    ORDER BY account_id, entity_type, entity_id, revision DESC
)
SELECT
    (SELECT count(*) FROM identity_sync.account account
        LEFT JOIN revision_bounds bounds ON bounds.account_id = account.id
        WHERE account.revision <> coalesce(bounds.entries, 0)
           OR account.revision <> coalesce(bounds.latest, 0)
           OR (bounds.earliest IS NOT NULL AND bounds.earliest <> 1)) AS history_violations,
    (SELECT count(*) FROM latest_changes change
        FULL JOIN identity_sync.sync_state state USING (account_id, entity_type, entity_id)
        WHERE change.revision IS DISTINCT FROM state.revision
           OR change.deleted IS DISTINCT FROM state.deleted
           OR change.payload IS DISTINCT FROM state.payload) AS state_violations,
    (SELECT count(*) FROM identity_sync.sync_state state
        FULL JOIN identity_sync.tombstone tombstone USING (account_id, entity_type, entity_id)
        WHERE (state.deleted AND state.revision IS DISTINCT FROM tombstone.revision)
           OR (state.deleted IS DISTINCT FROM true AND tombstone.account_id IS NOT NULL)) AS tombstone_violations,
    (SELECT count(*) FROM identity_sync.account_change_log
        WHERE deleted AND payload <> '{}'::jsonb) AS deletion_payload_violations;
