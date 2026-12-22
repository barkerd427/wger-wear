# Heart-rate adapter contract

How heart-rate samples are stored in wger, so every producer (this watch app, and later
Gadgetbridge, FIT imports or a Health Connect sync on the phone) writes the same rows and readers
need only one query. The code form is `core/.../hr/HrContract.kt`; this page and that object must
agree.

## One row per sample

Each sample is one wger measurement (`measurements_measurement`):

| Field | Value |
|---|---|
| `category` | the user's category with `metric_type = "heart_rate"` (unit `bpm`), found or created once |
| `source` | `"device"` (needs a wger server that has the `device` measurement source) |
| `date` | the sample instant, ISO 8601 in UTC (`2026-11-01T22:00:05Z`) |
| `value` | an integer bpm, 30 to 250 inclusive; anything outside is dropped, never clamped |
| `external_id` | a UUIDv7 per stored sample, minted once when the sample is stored and never changed |
| `extra_data` | compact JSON, at most 1000 UTF-8 bytes (see below) |
| `notes` | empty |

`extra_data`:

```json
{"v":1,"vendor":"Google","model":"Pixel Watch 3","app":"wger-wear/0.1.0","kind":"workout","session":"<wger workout session uuid>"}
```

- `v` is the contract version (1).
- `kind` is `workout` (during a gym session) or `talk_test` (the talk-test recording). There are no
  other kinds.
- `session` is the wger workout session id the samples belong to, or `null` (talk test).
- If the object would be over 1000 bytes, `model` is shortened first, then `vendor`, then `app`.
  `v`, `kind` and `session` are never shortened.

## Density

- Workouts store one sample per 5 s: the median bpm of each 5 s bucket (rounded half up), stamped
  with the bucket start. Buckets are aligned to whole UTC multiples of 5 s. About 720 rows per hour.
- The talk test stores one sample per second (the median of that second), because the coach needs
  30 or more distinct seconds in a 60 s window.
- Producers with sparser data (e.g. one reading a minute) store what they have; readers must not
  assume a fixed rate.

## Dedupe and idempotency

- wger has a unique constraint on `(category, source, external_id)` when `external_id` is set.
- A producer mints `external_id` when it stores a sample locally and sends the same value on every
  retry, including after a crash or reinstall of the queue. A retry can never create a second row.
- The watch also keeps the measurement row `id` (a UUIDv7) stable per sample. Re-sending the same
  `id` answers `{"status": "ok!"}` but changes nothing: the server keeps the row it already has
  (it is not an upsert). A new `id` with a known `external_id` is refused with the duplicate answer
  below, which the producer must treat as **accepted**.

## Writing the rows

### Over PowerSync's upload endpoint (what the watch does)

One request per sample, independent of the PowerSync CRUD queue that carries sessions and logs:

```
PUT /api/v2/upload-powersync-data
Authorization: Bearer <access token>
{"table":"measurements_measurement","op":"PUT","id":"<row uuid>",
 "data":{"id":"<row uuid>","category":5,"date":"2026-11-01T22:00:05Z","value":121,"source":"device",
         "external_id":"<uuid7>","extra_data":"{\"v\":1,...}"}}
```

`extra_data` is sent as a JSON string; the server decodes it. Answers recorded on wger 2.7.0 (with and
without the `device` source; family-assistant `scripts/watch-e2e/README.md`):

| Answer | Meaning | Producer action |
|---|---|---|
| 200 `{"status": "ok!"}` | stored (a resend of the same `id` gets this too; the existing row is left unchanged) | done, drop the local row |
| 200 `{"error": "Validation failed", "details": {"non_field_errors": ["The fields category, source, external_id must make a unique set."]}}` | already stored under this `external_id` | **accepted**, drop the local row |
| 200 `{"error": "Validation failed", "details": {"source": ["\"device\" is not a valid choice."]}}` | the server has no `device` source | refused: park the row, count it, never retry |
| 200 `{"error": ..., "details": {"category": [...]}}` | the cached category was deleted or recreated | forget the cached category id, stop, keep the rows; look the category up again next time |
| any other 200 `{"error": ...}` | permanent refusal | park, count, never retry |
| any 4xx other than 401 and 403 (400, 404, 405, 410, 413, 422 included), or a 3xx | not an answer about this row (the upload view writes none of them) | keep the row, retry later |
| 401 or 403 | token expired or revoked (wger answers 403 to an unauthenticated upload) | refresh once and retry; a second 401/403 means sign in again; keep the rows |
| 408, 409, 425, 429 | timeout, conflict, rate limit | transient: keep the row, retry later |
| a 2xx that is not a JSON object (HTML from a proxy, empty body) | not an answer from wger | keep the row, retry later |
| 5xx, timeout, no network | transient | keep the row, retry later |

A refused or stuck heart-rate row must never hold up session and log uploads. The watch keeps
pending rows while they can still be sent, but no row older than 30 days: parked and pending rows
(also while the upload is paused for a sign-in) are purged then, and the count is logged.

### Over REST (other adapters)

```
POST /api/v2/measurement/
{"category":5,"date":"2026-11-01T22:00:05Z","value":121,"source":"device",
 "external_id":"<uuid7>","extra_data":{"v":1,"vendor":"...","model":"...","app":"<adapter>/<version>","kind":"workout","session":null}}
```

`extra_data` is a JSON object here. A 201 is stored. The same serializer validates both paths, so a
known `external_id` comes back as a 400 whose `non_field_errors` say the fields "must make a unique
set": treat it as accepted. (The REST answers are inferred from the shared serializer and were not
probed separately.) Bulk creation is not available; send one request per sample.

### The category

`GET /api/v2/measurement-category/?metric_type=heart_rate` (filter present in wger 2.7). Without a
result, `POST /api/v2/measurement-category/` with `{"name":"Heart rate","unit":"bpm","metric_type":"heart_rate"}`.
A user can have only one `heart_rate` category, so a 400 `{"metric_type":["You already have a heart_rate category"]}`
means another producer created it meanwhile: GET again. Cache the id.

## Reading

`GET /api/v2/measurement/?category=<id>&date__gte=...&date__lte=...` returns every producer's rows.
`source=device` filters to device rows on servers that have the source (it is a 400 on stock 2.7.0).
`extra_data.kind` and `extra_data.session` tie samples to a workout or talk test.
