# Reports projection rebuild

CRM sends a JSON text request to `reports.rebuild` using a temporary `JMSReplyTo` destination and a unique `JMSCorrelationID`. The optional `transactionId` JMS property carries the internal UUID for tracing. CRM captures its trainer profiles, active classes, and highest committed outbox sequence in one MySQL transaction. It supplies a stable `rebuildId` for the captured cutoff.

```json
{
  "rebuildId": "f94ecdd5-c875-40cc-ab96-dcd50fbda64e",
  "cutoff": 12,
  "snapshot": {
    "trainers": [
      {
        "trainerUsername": "Ana.Rojas",
        "profile": {
          "trainerFirstName": "Ana",
          "trainerLastName": "Rojas",
          "isActive": true,
          "revision": 12
        }
      }
    ],
    "trainings": [
      {
        "trainingId": 41,
        "trainerUsername": "Ana.Rojas",
        "trainingDate": "2026-10-20",
        "trainingDuration": 45
      }
    ]
  }
}
```

Both arrays are required and can be empty. Trainer usernames and positive training IDs must be unique in the snapshot. Each training references a snapshot trainer and carries its original date and positive duration in minutes. Profile revision equals the nonnegative cutoff. Invalid data yields status `400` and leaves the projection intact.

For rejected rebuilds, Reports logs the reply status and a stable reason. An unreadable JSON payload yields `INVALID_JSON`, invalid fields or types yield `INVALID_FIELDS`, and a projection conflict yields `CONFLICT`. Logs include the validated rebuild UUID when available and the validated transaction UUID in the logging context.

The reply copies the request's correlation ID. CRM checks both fields in the body before closing covered outbox rows.

```json
{"status":200,"body":{"rebuildId":"f94ecdd5-c875-40cc-ab96-dcd50fbda64e","cutoff":12}}
```

- Reports acknowledges a successfully committed rebuild again when the same ID, cutoff, and snapshot are retried. Array order is immaterial. The acknowledgement also survives a Reports restart.
- A new rebuild with a cutoff preceding the latest applied change, a different rebuild ID for an already applied cutoff, or a changed snapshot under an existing ID yields `409`. The reply body for a rejection is `null`.
- Valid v2 changes at or below the cutoff are acknowledged as already covered. Higher sequences continue through the normal idempotency and conflict checks. A rebuild initializes ownership from the active classes in the snapshot. New operations and cancellation markers are recorded from that cutoff forward.
- Reports commits the trainer summaries, global identity records, applied cutoff, and rebuild receipt in one MongoDB transaction. An interrupted write leaves the last committed projection visible. The acknowledgement is sent after that commit.

Reports requires a MongoDB replica set. The provided Compose service initializes a single-node replica set and is suitable for local operation and integration testing. Reports can start with a fresh replica set and apply valid v2 changes immediately. For preexisting data, capture an authoritative CRM snapshot to establish the cutoff. Earlier summary documents do not contain historical outbox sequence numbers.
