# Error code reference

Error codes start with TMG. Include the code and the time it appeared when you contact support.

## Sign-in and SSO

| Code | Meaning |
|---|---|
| TMG-2001 | Account locked after repeated wrong passwords or codes |
| TMG-2101 | SSO: no matching account |
| TMG-2102 | SSO: certificate problem |
| TMG-2103 | SSO: response too old |

## Importing people

TMG-3001 to TMG-3006 are explained in the CSV import article. The one seen most often is TMG-3005, the plan's user limit.

## Clocking in and corrections

| Code | Meaning | What to do |
|---|---|---|
| TMG-4012 | The month is already closed | Ask an administrator or the owner to reopen it |
| TMG-4013 | Date is more than 60 days old | Ask an administrator to edit it |
| TMG-4021 | Outside the allowed work location | Move inside the area |
| TMG-4022 | Location unavailable or too inaccurate | Allow location and turn on Wi-Fi |
| TMG-4031 | Same clock type repeated within 1 minute | Nothing; the first one was saved |

## Closing and API

| Code | Meaning |
|---|---|
| TMG-5002 | Month cannot be closed: missing clock-outs or pending requests remain |
| TMG-6001 | API token invalid or expired |
| TMG-6029 | API rate limit exceeded |

## If you see a code that is not listed

Reload the page or restart the app, check the status page at https://status.tsumugi.example.com, and then contact support.
