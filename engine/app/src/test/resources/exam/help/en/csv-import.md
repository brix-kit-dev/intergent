# Import people from a CSV file

Owners and administrators can add many people at once from **Members > Import CSV**. Start from the template you download there.

## Columns

| Column | Required | Notes |
|---|---|---|
| employee_id | Yes | Up to 20 letters and digits, unique in your company |
| last_name | Yes | |
| first_name | Yes | |
| email | No | Without it the person can only use a shared terminal |
| department | No | A new name creates the department |
| role | No | staff, manager, accounting or admin; empty means staff |
| join_date | Yes | YYYY-MM-DD |
| employment_type | No | full, part or contract |
| paid_leave_days | No | Current balance, in steps of 0.5 |
| ic_card_id | No | 16 hexadecimal characters |

You cannot create an owner by import.

## Limits

The file must be UTF-8 or Shift_JIS and no larger than 5 MB. Rows per file, not counting the header, are 100 on Free, 500 on Standard, 1,000 on Business and 2,000 on Enterprise.

## When it fails

One bad row rejects the whole file; nothing is partly imported.

| Code | Meaning |
|---|---|
| TMG-3001 | A required column is missing |
| TMG-3002 | Duplicate email address |
| TMG-3003 | Too many rows |
| TMG-3004 | Wrong date format |
| TMG-3005 | Your plan's user limit would be exceeded |
| TMG-3006 | Unsupported text encoding |

A row with an existing employee_id updates that person, and empty cells keep their old values. Importing does not email anyone: send invitations afterwards from the **Invited** tab.
