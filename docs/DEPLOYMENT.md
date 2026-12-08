# Deployment Workflow

## Overview

This document describes the current deployment workflow on the AWS stack, with CloudFront, S3, and EC2. Currently, there is no GitHub Actions pipeline running, but expect that to change soon. When it does, this document will be updated. 

These steps are only relevant to a configured and running stack, and are not first time setup instructions. 

**The architecture is not finalized yet. Expect that this document may go out of date with Terraform deployments or GitHub Actions pipelines.**

## Deployment Architecture

Updates to the frontend/backend are performed through EC2. Currently, the EC2 instance has an IAM role that allows it to update the S3 files. When the S3 Bucket is updated with new frontend files, CloudFront automatically serves them upon browser refresh. The backend Spring Boot architecture is running in a Docker container on EC2, which needs to be rebuilt and restarted manually. 

**All deploys are manual at the moment.**

### Accessing EC2

Access to the EC2 Instance is done by logging into the AWS Console with the login details provided via Teams. Upon first login, IAM user passwords are required to be changed. In the interest of obscurity, specific usernames and EC2 access processes are kept out of source control. 

IAM users have restricted permissions and cannot spin up new instances, edit files, or configure networking setup. Despite this, users can access EC2 and run all required deployment commands.

### Required Commands

On the EC2 instance, this GitHub repository is located at `~/ReservationSystem-SDMesaCollegeBT`. If the repository is not immediately visible, check that the user is correct (i.e., not `root`). 

#### Update Frontend

1. Change directory to the repository with `cd ~/ReservationSystem-SDMesaCollegeBT`
2. Update to the most current version of the repository with `git pull`.
3. Sync updated frontend files with `aws s3 sync ./frontend s3://bt-reservation`.

No further action is required at this point, as CloudFront will automatically serve the updated files.

#### Update Backend

Updating the backend is more complex than updating the frontend. The Spring Boot server is running in a Docker instance, which requires rebuilding and restarting to enable. As such, confirmation of successful build is necessary. 

**Switching to Docker Compose or an image repository will affect this workflow.**

1. Ensure that active working directory is the repository root. 
2. Rebuild/recompile new backend image with `docker build -t reservation-backend backend/.`
3. Confirm the name of the currently running Docker container with `docker ps -a`. Docker container names are structured as <adjective_mathmetician>. 
4. Stop currently running Docker container with  `docker stop <container-name> && docker rm <container-name>`. This frees up Port 8080 for the new image. 
5. Initiate new container with `docker run -d -p 8080:8080 --env-file /etc/reservation-backend.env reservation-backend`. A successful initiation results in a checksum to STDOUT. This uses the environment variables/secrets stored at `/etc/reservation-backend.env`, and will still build successfully if these are not properly configured. 
6. Confirm that the container was successfully launched with `docker ps -a`. 
7. Confirm that backend is configured and executing properly by running `curl <cloudfront-domain>/api/health`on another machine. If the backend is properly configured, this will return HTTP 200.

## Enabling Email

The backend can email a reservation's organizer when it is booked, changed or cancelled (R7), and send a reminder 24 hours before it starts (R8). How it works is in [`BACKEND.md`](BACKEND.md#email-notifications-r7-and-r8).

**Email is off until it is configured.** Deploying the backend without the variables below changes nothing for users: nothing is sent, each would-be confirmation email is only written to the container log, and reminders are skipped. Turning email on needs three things: an SMTP provider, the new variables in `/etc/reservation-backend.env`, and a one-time database script for reminders.

### Email Environment Variables

Add these to `/etc/reservation-backend.env` (editing it needs `sudo`, e.g. `sudo nano /etc/reservation-backend.env`). Docker reads `--env-file` only when a container is **created**, so afterwards repeat steps 4 and 5 of [Update Backend](#update-backend). `docker restart` is not enough.

| Name | Purpose | Default |
|---|---|---|
| `MAIL_ENABLED` | Master switch. Nothing is sent unless this is `true`. | `false` |
| `MAIL_HOST` | Host name of the SMTP server. | empty (nothing is sent) |
| `MAIL_PORT` | SMTP port. The backend requires STARTTLS and logs in, which is what port 587 expects. | `587` |
| `MAIL_USERNAME` | SMTP username from the provider. | empty |
| `MAIL_PASSWORD` | SMTP password from the provider. **A secret**, same care as `SUPABASE_API_KEY`. | empty |
| `MAIL_FROM` | Sender address, either `reservations@example.com` or `BT-216 Events <reservations@example.com>`. Must be an address the provider allows you to send from. | empty (nothing is sent) |
| `APP_FRONTEND_BASE_URL` | Public address the site is served from, e.g. `https://<cloudfront-domain>` (the backend adds `/index.html`). Used for the "View reservation" and "View calendar" buttons. Without it those buttons are left out. | empty |
| `MAIL_REMINDER_HOURS_BEFORE` | How many whole hours before the start the reminder goes out. | `24` |
| `MAIL_REMINDER_LOOKBACK_MINUTES` | How late a missed reminder may still go out, e.g. after a restart. Keep it above the check interval. | `60` |
| `MAIL_REMINDER_CHECK_INTERVAL_MINUTES` | How often the backend looks for reservations that are due a reminder. | `5` |

The last three can normally be left out. The lines you add look like this, with every `<...>` replaced by the real value:

```ini
MAIL_ENABLED=true
MAIL_HOST=<smtp host from the provider>
MAIL_PORT=587
MAIL_USERNAME=<smtp username from the provider>
MAIL_PASSWORD=<smtp password from the provider>
MAIL_FROM=BT-216 Events <reservations@example.com>
APP_FRONTEND_BASE_URL=https://<cloudfront-domain>
```

Things to know:
- **Don't put quotes around values.** `docker run --env-file` keeps quotes as part of the value, and a quoted `MAIL_FROM` is not a valid address, so nothing would be sent. Spaces inside a value (as in `MAIL_FROM` above) are fine.
- Never commit this file or paste the SMTP password into chat, tickets or docs.

### Choosing an SMTP Provider

Any SMTP service works: the backend only needs a host, a port, a username and a password. Use the provider's **port 587 / STARTTLS** settings. A provider that only offers port 465 (TLS from the first byte) will not work with the current settings.

**AWS SES** is the natural choice on this stack. Its SMTP host is `email-smtp.<region>.amazonaws.com` on port 587. It needs setup that only the **AWS account admin** can do; the restricted IAM users used for deploys cannot:

1. **Verify a sender identity** in SES, in the same region as the SMTP host: either the single address used in `MAIL_FROM` (SES emails it a confirmation link) or a whole domain (needs DNS records added by whoever manages that domain). A verified domain with DKIM is less likely to land in spam.
2. **Request production access.** A new SES account is in the "sandbox", where it can only send to addresses that are themselves verified. Until production access is granted, faculty would not receive their emails.
3. **Create SMTP credentials** (SES console, SMTP settings). This creates an IAM user, which is why it needs the account admin. The SMTP username and password are **not** the same as normal AWS access keys. Put them in `MAIL_USERNAME` and `MAIL_PASSWORD`.

### One-Time Database Step for Reminders

Run [`backend/sql/event_reminders.sql`](../backend/sql/event_reminders.sql) **once** in the production Supabase project's SQL editor (open a new query, paste the whole file, run it). It is safe to run again. Do not run the whole `erd.sql` against the existing database.

The script creates the `event_reminders` table, where the backend records each reminder it sends so none goes out twice. If the table was created with an earlier version of the script, run it again: it now also grants the `DELETE` the backend needs to retry a reminder that could not be sent. Reservations and confirmation emails work without it. Only reminders wait for it: while email is on and the table is missing, the log shows

```
Reservation reminders paused: a reminder could not be recorded (HTTP ...). Has backend/sql/event_reminders.sql been applied?
```

whenever a check finds a reservation due for a reminder. The order doesn't matter: the script can be run before or after email is turned on.

### Verifying After Deploy

1. Check the backend is up as in [Update Backend](#update-backend) (`docker ps -a`, then `curl <cloudfront-domain>/api/health`).
2. Sign in with an account whose inbox you can read and book a test reservation with **yourself as the host**. The "Reservation confirmed" email should arrive within a minute or so.
3. Read the email lines in the log:

   ```bash
   docker logs <container-name> 2>&1 | grep -iE "email|reminder|mail queue"
   ```

   | Log line | Meaning |
   |---|---|
   | `Email sent: recipients=1` | Working. Subjects are not logged, because they carry event titles. |
   | `Email not sent (enabled=false, ...)` | `MAIL_ENABLED` isn't `true` inside the container. Was the container recreated? |
   | `Email not sent (enabled=true, configured=false)` | `MAIL_HOST` is empty, or `MAIL_FROM` is missing or not a valid address (check for quotes). |
   | `Email not sent (enabled=true, configured=true)` | Mail is set up, but the recipient's address in their user account isn't a valid email address. |
   | `Reservation booking email skipped: ...` (or `series booking`, `change`, `cancellation`, `reminder`) | Preparing the email failed, usually the organizer lookup in Supabase. The reservation itself was saved. |
   | `Email could not be sent: MailAuthenticationException: ...` | The SMTP username or password is wrong. |
   | `Email could not be sent: MailSendException: ...` | The server refused or couldn't be reached. The text after it says why, e.g. a wrong host or port, an unverified sender, or SES still in the sandbox. |
   | `Reservation reminders paused: ...` | `backend/sql/event_reminders.sql` hasn't been run (see above). |
   | `A reminder that could not be sent will not be retried ...` | The table is from an earlier version of the script. Run `backend/sql/event_reminders.sql` again. |

4. Edit the test reservation's title (expect "Reservation updated"), then cancel it (expect "Reservation cancelled").
5. To check reminders, book a reservation that starts a little more than 24 hours from now, for example tomorrow, 30 minutes later than the current time (it still has to be on a bookable date, between 8 AM and 5 PM). The reminder should arrive roughly 30 minutes later. In the Supabase SQL editor, `select event_id, start_time, sent_at from public.event_reminders order by sent_at desc limit 5;` shows what was sent. Cancel the test reservation afterwards.
6. Check that the "View reservation" button in an email opens that reservation on the site. If there is no button, `APP_FRONTEND_BASE_URL` is missing.

**Known gap:** reservations cancelled by saving **Bookable Dates** don't send an email. That is expected, not a deploy problem.
