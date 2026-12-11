# Reports JMS queries

When `gym-crm` receives a request for a trainer's workload report, it sends a JSON `TextMessage` to `reports.queries`. Reports reads the stored monthly totals and replies to the temporary destination in `JMSReplyTo`, copying the request's UUID from `JMSCorrelationID` so CRM can match the reply to the request.

CRM copies the internal HTTP trace UUID into the optional JMS property `transactionId`. Reports accepts a canonical lowercase UUID for logging, processes requests with missing or invalid trace properties, and clears the logging context after each delivery.

## Request fields

| Field | Requirement |
| --- | --- |
| `trainerUsername` | Required and nonblank. |
| `year` | Optional integer from 1 to 9999. |
| `month` | Optional integer from 1 to 12. Requires `year`. |

With both filters omitted, Reports returns all recorded months for the trainer.

```json
{"trainerUsername": "ana.rojas", "year": 2026, "month": 10}
```

## Replies

| Status | Meaning |
| --- | --- |
| `200` | The report is in `body`. If the trainer exists and the filters match no months, `periods` is `[]`. |
| `400` | The request body or filters are invalid. |
| `404` | Reports has no record for the trainer. |
| `503` | Reports cannot read the totals from MongoDB. |

An error reply has `body: null`. Successful replies include integer minutes in
`trainingDuration` and `trainingHours` rounded to two decimals with `HALF_UP`.
Trainer status remains `ACTIVE` or `INACTIVE`. Periods retain a zero total when
the last active training in that month is cancelled.

```json
{
  "status": 200,
  "body": {
    "trainerUsername": "ana.rojas",
    "firstName": "Ana",
    "lastName": "Rojas",
    "status": "ACTIVE",
    "unit": "MINUTES",
    "periods": [{"year": 2026, "month": 10, "trainingDuration": 165, "trainingHours": 2.75}]
  }
}
```

See the [event contract](trainer-workload-v2.md) for the events that update these totals and the reasons an event can be sent to the DLQ.
