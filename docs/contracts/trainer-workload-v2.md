# Trainer Workload Event Contract Version 2

CRM publishes a UTF-8 JSON `TextMessage` to the ActiveMQ Classic queue
`trainer.workload` with at-least-once delivery. The CRM producer, Reports
consumer, and DLQ operator use v2 in the current deployment.

## Identity and JMS properties

| JMS property | Type | Value |
| --- | --- | --- |
| `_type` | String | `trainer-workload-v2` |
| `operationId` | String | Canonical lowercase UUID. Equals the body `eventId` and the CRM outbox operation ID. |
| `sequence` | Long | Positive CRM outbox row ID. Equals the body `sequence`. |
| `transactionId` | String | Canonical lowercase UUID. Equals the body `transactionId` and the internal CRM log identifier. |
| `trainingId` | Long | Positive CRM training row ID. Required for both training actions and equals the body `trainingId`. Omit for a profile event. |

CRM preserves these values when resending an outbox row. Each event has its own
operation ID. The add and cancellation for the same class share its training ID.
Sequence identifies the outbox row and determines whether an applied rebuild
already covers the event. Reports acknowledges valid events at or below the
cutoff without changing the projection. It evaluates events above the cutoff
as they arrive, including out-of-order events. `JMSCorrelationID` matches query
replies to their requests. [Rebuild contract](reports-rebuild.md) · [Query contract](reports-query.md)

## JSON body

| Field | Required for | Type and constraints |
| --- | --- | --- |
| `eventId` | All | Canonical lowercase UUID. |
| `eventType` | All | `TRAINING_ADDED`, `TRAINING_CANCELLED` or `TRAINER_STATUS_CHANGED`. |
| `sequence` | All | Positive 64-bit integer. |
| `transactionId` | All | Canonical lowercase UUID. |
| `trainerUsername` | All | Nonblank string. Stable identity of the trainer. |
| `trainerFirstName`, `trainerLastName` | All | Nonblank strings. |
| `trainerStatus` | All | `ACTIVE` or `INACTIVE`. |
| `trainingId` | Add, cancel | Positive 64-bit integer. |
| `trainingDate` | Add, cancel | Original calendar date in `YYYY-MM-DD` format, year 1–9999. |
| `trainingDuration` | Add, cancel | Original duration in positive 32-bit integer minutes. |
| `profileRevision` | Profile | Positive 64-bit integer equal to `sequence`. |

Omit inapplicable body fields or set them to `null`. Omit passwords, addresses,
dates of birth and trainee information. UUIDs and enums are JSON strings and
integers are JSON numbers. Optional future fields are ignored by this consumer.

```json
{
  "eventId": "dd515481-70bc-4daf-88b0-8a930f9bef18",
  "eventType": "TRAINING_CANCELLED",
  "sequence": 42,
  "transactionId": "6761fc8d-e698-46bc-a6dd-1ff85cd365e4",
  "trainerUsername": "ana.rojas",
  "trainerFirstName": "Ana",
  "trainerLastName": "Rojas",
  "trainerStatus": "ACTIVE",
  "trainingId": 17,
  "trainingDate": "2026-10-20",
  "trainingDuration": 45
}
```

## Projection and idempotency

- A trainer document stores class contributions, monthly totals in 64-bit
  minutes, the profile status as a BSON boolean, and processed v2 operation IDs
  with fingerprints. Reports updates the summary and global identity records
  in one MongoDB transaction. The username has a unique index.
- Repeating the same operation with the same declared fields leaves the
  projection unchanged. Reusing its ID with different declared values is a
  conflict within the current projection.
- The first add for a class increments the month. A cancellation of an active
  class subtracts its stored minutes from that month and preserves a zero total
  after the last class is cancelled. A cancellation arriving first records a
  cancelled class without creating a period. Further operations for the same
  class and original details leave the total unchanged. A different date or
  duration for that class is a conflict.
- A training event can initialize a missing trainer profile. Profile events
  update names and status at a higher revision and leave monthly totals intact.
  Older profile revisions are acknowledged. Different profiles at the same
  revision are a conflict.

## Rejection and recovery

Invalid messages leave the stored summary unchanged. Reports sends them to
`DLQ.trainer.workload` in the JMS transaction that acknowledges the original.

| `failureReason` | Condition |
| --- | --- |
| `INVALID_TYPE` | Missing text body or missing or unsupported `_type`, including v1. |
| `INVALID_JSON` | Malformed JSON, duplicate properties, trailing content or a body that is not an object. |
| `INVALID_FIELDS` | Missing, mistyped or invalid required properties or fields, or an out-of-range total. |
| `IDENTITY_MISMATCH` | Valid identity values disagree between the JMS properties and JSON body. |
| `CONFLICT` | Contradictory data for a stored operation, class or profile revision. |

The quarantine message carries the original text, `_type` when available,
`originalQueue`, `originalMessageId`, `originalDeliveryCount` and `failureReason`.
It retains syntactically valid identity properties, preferring the incoming JMS
values and falling back to individually valid JSON fields when available. These
values are recovery evidence. Before replay the operator must verify version,
operation, class identity and corrected values against CRM's outbox or agenda.
Any disagreement that prevents verification keeps the message in the DLQ.
Transient infrastructure failures roll back delivery for broker redelivery.

Existing v1 reports can still be read. Their totals lack class identities and
require a coordinated rebuild from the CRM agenda before use as a v2 projection.
Use a clean MongoDB database and broker for the v2 rollout test.

## Rebuild and global identities

Operation and training identities are checked across all trainers in the current projection. For a training ID, the trainer, original date, and duration are immutable. Conflicts go to the DLQ with reason `CONFLICT` and leave the totals intact. A successful rebuild replaces the projection and covers changes with sequence numbers up to and including its cutoff. See [Reports projection rebuild](reports-rebuild.md).
