-- R8 reminder emails. Rerunnable; nothing else depends on it, so reservations keep
-- working (without reminders) until it has been applied.
BEGIN;

-- One row per reminder sent. The backend inserts the row before it sends the email and
-- only sends when the insert succeeds; a duplicate key (23505) means "already reminded".
-- The key includes start_time, so a reservation moved to a new time gets a new reminder.
--
-- ON DELETE CASCADE is required. ReservationController.cancel reads a foreign-key
-- violation (23503) on deleting an event as "this event has check-ins, keep it as
-- cancelled". Without the cascade, a reminder row would refuse that delete the same way
-- and a reservation nobody attended would be kept as cancelled instead of removed.
CREATE TABLE IF NOT EXISTS public.event_reminders (
  event_id integer NOT NULL,
  start_time timestamp with time zone NOT NULL,
  sent_at timestamp with time zone NOT NULL DEFAULT now(),
  CONSTRAINT event_reminders_pkey PRIMARY KEY (event_id, start_time),
  CONSTRAINT event_reminders_event_id_fkey FOREIGN KEY (event_id) REFERENCES public.events(id) ON DELETE CASCADE
);

-- Backend only, like the other application tables. The backend's key acts as
-- service_role, which bypasses RLS; direct anon and authenticated access is denied.
ALTER TABLE public.event_reminders ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS deny_direct_api_access ON public.event_reminders;
CREATE POLICY deny_direct_api_access ON public.event_reminders
  AS RESTRICTIVE FOR ALL TO anon, authenticated USING (false) WITH CHECK (false);
REVOKE ALL ON public.event_reminders FROM PUBLIC, anon, authenticated;
-- INSERT claims a reminder; SELECT lets PostgREST return the inserted row; DELETE lets
-- the backend release a claim whose email could not be sent, so the next run retries it.
-- (The cascade runs as the table owner, so deleting an event does not rely on this.)
GRANT SELECT, INSERT, DELETE ON public.event_reminders TO service_role;

NOTIFY pgrst, 'reload schema';
COMMIT;
