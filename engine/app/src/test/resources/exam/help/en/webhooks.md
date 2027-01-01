# Webhooks

Webhooks tell your own system when something happens in Tsumugi, so you do not need to poll the API. Endpoints per company: 2 on Standard, 10 on Business, 50 on Enterprise.

## Events

| Event | When it is sent |
|---|---|
| clock.created | A clock-in or clock-out is recorded |
| clock.corrected | A correction is approved or an administrator edits a time |
| leave.approved | The last approval stage approves leave |
| shift.published | A schedule is published |
| closing.completed | A month is closed |
| closing.reopened | A closed month is reopened |

## Adding an endpoint

Go to **Company settings > API > Webhooks**, enter an HTTPS address, choose events, and save. Send a test event to check it.

## Verifying a delivery

Each request has the header `X-Tsumugi-Signature`, an HMAC-SHA256 of the raw body using your endpoint's signing secret. Reject requests whose signature does not match.

## Delivery and retries

- Answer with a 2xx status within 10 seconds.
- A failed delivery is retried up to 5 times over 24 hours.
- An endpoint that fails continuously for 3 days is disabled, and administrators get an email. Turn it back on by hand; events from the disabled period are not resent.
- Events may arrive more than once or out of order. Use the event `id` to skip duplicates.

Clock-ins made offline are sent when the device syncs, so compare `recorded_at` with `synced_at`.
