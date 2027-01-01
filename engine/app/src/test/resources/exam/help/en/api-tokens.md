# API tokens and rate limits

The API is available on Standard, Business and Enterprise. The base address is https://api.tsumugi.example.com/v1.

## Creating a token

1. As owner or administrator, open **Company settings > API**.
2. Select **New token**, name it, and choose Read only or Read and write.
3. Set an expiry of up to 365 days.
4. Copy the token. It is shown only once.

Send it in the header `Authorization: Bearer <token>`. We email administrators 14 days before a token expires. A lost token cannot be recovered; delete it and create another.

## Limits

| Plan | Tokens | Requests per minute |
|---|---|---|
| Standard | 5 | 60 |
| Business | 20 | 300 |
| Enterprise | 50 | 1,000 |

The request limit applies to the whole company, not to each token, so adding tokens does not give you more throughput.

## Going over the limit

The API answers HTTP 429 with error TMG-6029 and a `Retry-After` header in seconds. Wait that long before trying again. Rejected requests are not queued.

## Paging and writing

Lists return 100 items per page by default, 500 at most. Writing a clock-in into a closed month fails with TMG-4012. To send retries safely, include an `Idempotency-Key` header; we remember a key for 24 hours.
