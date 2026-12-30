# O02/O03 offline sync-gate preflight

This is a bounded check of a **sanitized declaration**, not a deployment probe, recovery approval, or proof of actual runtime behavior. It reads one local JSON file (at most 64 KiB), makes no network calls, reads no environment variables or database credentials, and never changes configuration. Do not supply a real `.env`, Spring config, secret store export, or connection string. Prepare a sync-only projection after reviewing all deployment config sources and all planned instances; omission or an unreported override cannot be detected by this tool.

From the repository root, create a local synthetic example (outside the repository) containing only:

```json
{
  "schema_version": 1,
  "instances": [
    {
      "name": "api-a",
      "env": {"READER_SYNC_ENABLED": "false"},
      "property_overrides": {}
    },
    {
      "name": "api-b",
      "env": {"READER_SYNC_ENABLED": "false"},
      "property_overrides": {"reader.sync.enabled": "false"}
    }
  ]
}
```

Run `python -B product/server/ops/sync_gate_preflight.py path/to/sanitized.json`. Exit 0 reports only that each declared instance explicitly has `READER_SYNC_ENABLED` set to the string `false`, with no enabled `reader.sync.enabled` override. Exit 1 rejects missing/unknown fields, duplicate keys or names, malformed/oversized data, and any enabled, omitted, or ambiguous env setting or declared override. The schema admits no credential fields. Names are constrained to 1–64 ASCII letters/digits/underscores/hyphens; 1–50 instances are accepted. Outputs never print manifest values.

This check does **not** inspect effective Spring property precedence, other property sources, route isolation, response codes, database state, or recovery evidence. A passing result is not a reason to turn sync on. For an isolated recovery, follow [sync-recovery.md](sync-recovery.md), including independent deletion/epoch evidence, the read-only SQL check, HTTP `503 SYNC_UNAVAILABLE` verification, and manual sign-off. Sync remains disabled until that separate process is complete.

Run synthetic tests with `python -B -m unittest discover -s product/server/ops -p 'test_*.py' -v`. No server or database is required.
