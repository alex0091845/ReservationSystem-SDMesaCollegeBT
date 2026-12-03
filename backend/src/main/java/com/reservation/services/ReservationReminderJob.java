package com.reservation.services;

import com.reservation.config.SupabaseClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.TimeUnit;

/**
 * R8: emails the organizer of each reservation {@code mail.reminder.hours-before}
 * hours before it starts.
 *
 * What was sent is recorded in {@code event_reminders}, keyed by event and start
 * time, so a reservation moved to a new time gets a fresh reminder. Each reminder is
 * claimed (its row inserted) before it is sent and only a successful insert sends,
 * so a reminder goes out at most once, even if two backends run this job. A claim
 * whose email did not go out is released again, so the next run retries it.
 */
@Service
public class ReservationReminderJob {
    private static final Logger log = LoggerFactory.getLogger(ReservationReminderJob.class);

    // What the reminder email and the claim need, nothing more
    static final String EVENT_COLUMNS =
        "id,host_user_id,start_time,end_time,title,event_type,description,department,is_public";

    private final SupabaseClient supabase;
    private final EmailService emailService;
    private final ReservationEmailNotifier notifier;
    private final ObjectMapper objectMapper;
    private final Duration leadTime;
    private final Duration lookback;

    public ReservationReminderJob(
        SupabaseClient supabase,
        EmailService emailService,
        ReservationEmailNotifier notifier,
        ObjectMapper objectMapper,
        @Value("${mail.reminder.hours-before:24}") long hoursBefore,
        @Value("${mail.reminder.lookback-minutes:60}") long lookbackMinutes
    ) {
        this.supabase = supabase;
        this.emailService = emailService;
        this.notifier = notifier;
        this.objectMapper = objectMapper;
        this.leadTime = Duration.ofHours(hoursBefore);
        this.lookback = Duration.ofMinutes(lookbackMinutes);
    }

    @Scheduled(initialDelay = 1, fixedDelayString = "${mail.reminder.check-interval-minutes:5}",
        timeUnit = TimeUnit.MINUTES)
    public void sendDueReminders() {
        sendDueReminders(Instant.now());
    }

    // Never throws: an exception out of a @Scheduled method only logs a stack trace
    // every run, and the next run tries again anyway.
    void sendDueReminders(Instant now) {
        try {
            // With mail off, send() only logs. Claiming anyway would record reminders
            // as sent that nobody received, and they would never be retried.
            if (!emailService.canSend()) {
                return;
            }

            for (JsonNode event : dueReservations(now)) {
                Claim claim = claim(event);
                if (claim == Claim.STOP) {
                    return;
                }
                if (claim == Claim.SEND && !notifier.reservationReminder(event, now)) {
                    release(event);
                }
            }
        } catch (Exception error) {
            log.warn("Reservation reminders skipped this run: {}: {}",
                error.getClass().getSimpleName(), error.getMessage());
        }
    }

    // Active reservations starting in (now + lead − lookback, now + lead]. The lookback
    // lets a run catch up on reminders missed while the backend was down. Anything
    // booked later than that inside the lead time gets no reminder: its organizer has
    // only just had the confirmation.
    private JsonNode dueReservations(Instant now) {
        // Whole seconds in UTC ("...Z"): a "+00:00" offset would need URL-encoding
        Instant current = now.truncatedTo(ChronoUnit.SECONDS);
        Instant latestStart = current.plus(leadTime);
        Instant earliestStart = latestStart.minus(lookback);
        // Never "remind" about something that has already started
        if (earliestStart.isBefore(current)) {
            earliestStart = current;
        }

        JsonNode events = objectMapper.readTree(supabase.get(
            "events?is_closure=eq.false&cancelled_at=is.null"
                + "&start_time=gt." + earliestStart + "&start_time=lte." + latestStart
                + "&select=" + EVENT_COLUMNS + "&order=start_time.asc"
        ));

        if (events == null || !events.isArray()) {
            throw new IllegalStateException("Unexpected events response");
        }
        return events;
    }

    private enum Claim { SEND, SKIP, STOP }

    private Claim claim(JsonNode event) {
        Long eventId = ReservationEmailNotifier.positiveId(event.path("id"));
        Instant start = ReservationEmailNotifier.instant(event, "start_time");
        if (eventId == null || start == null) {
            return Claim.SKIP;
        }

        ObjectNode reminder = objectMapper.createObjectNode();
        reminder.put("event_id", eventId);
        reminder.put("start_time", start.toString());
        SupabaseClient.SupabaseResponse response = supabase.postResponse("event_reminders", reminder.toString());

        if (response.isSuccessful()) {
            return Claim.SEND;
        }
        // Already reminded (an earlier run or another instance claimed it first), or the
        // reservation was deleted after it was read
        if (response.isUniqueViolation() || response.isForeignKeyViolation()) {
            return Claim.SKIP;
        }

        // Most likely event_reminders doesn't exist yet. Every other claim would fail the
        // same way, so one warning and stop; the next run tries again.
        log.warn("Reservation reminders paused: a reminder could not be recorded (HTTP {}). "
            + "Has backend/sql/event_reminders.sql been applied?", response.statusCode());
        return Claim.STOP;
    }

    // The reminder was claimed but never went out (mail server down, organizer lookup
    // failed). Removing the claim lets the next run try again while the reservation is
    // still inside the window. If the claim can't be removed, the reminder is lost,
    // which is what happened to every failed reminder before this.
    private void release(JsonNode event) {
        try {
            Long eventId = ReservationEmailNotifier.positiveId(event.path("id"));
            Instant start = ReservationEmailNotifier.instant(event, "start_time");
            SupabaseClient.SupabaseResponse response = supabase.delete(
                "event_reminders?event_id=eq." + eventId + "&start_time=eq." + start);

            if (!response.isSuccessful()) {
                log.warn("A reminder that could not be sent will not be retried (HTTP {}). "
                    + "Has the latest backend/sql/event_reminders.sql been applied?", response.statusCode());
            }
        } catch (Exception error) {
            log.warn("A reminder that could not be sent will not be retried: {}",
                error.getClass().getSimpleName());
        }
    }
}
