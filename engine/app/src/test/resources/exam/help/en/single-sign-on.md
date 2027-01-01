# Setting up single sign-on (SSO)

SSO lets people sign in to Tsumugi with your company's identity provider. It uses SAML 2.0 and is available on the Business and Enterprise plans. Only the owner or an administrator can set it up.

## Setup

1. Open **Company settings > Security > Single sign-on**.
2. Copy the ACS URL and entity ID into your identity provider.
3. Upload the provider's metadata file, or paste the sign-in URL and certificate.
4. Map the NameID to each person's email address in Tsumugi.
5. Select **Test**. The test must succeed before you can turn SSO on.

## Optional or required

| Mode | What members can use |
|---|---|
| Optional | SSO or email and password |
| Required | SSO only |

Even in Required mode, the owner can still sign in with a password, so the company is not locked out when the provider fails. People without an email address keep using their PIN at shared terminals.

## Things to know

- Tsumugi does not ask for its own verification code during SSO sign-in.
- Accounts are not created automatically. Invite or import people first.
- Signing out of your provider does not end an existing Tsumugi session.
- We email administrators 30 days and again 7 days before the certificate expires.

## Errors

| Code | Cause | Fix |
|---|---|---|
| TMG-2101 | No Tsumugi account matches the NameID | Check the email on the Members page |
| TMG-2102 | Certificate expired or wrong | Upload the new certificate |
| TMG-2103 | Response too old | Check the clock on the provider's server; more than 5 minutes of drift is rejected |
