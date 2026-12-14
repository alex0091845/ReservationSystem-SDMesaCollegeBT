package com.reservation.services;

import com.reservation.config.AsyncConfig;
import com.reservation.config.SupabaseClient;
import com.reservation.services.EmailLayout.Button;
import com.reservation.services.EmailLayout.Content;
import com.reservation.services.EmailLayout.Detail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * R7: the organizer of a reservation (its host, not whoever clicked) gets an email
 * when it is booked, changed or cancelled, so they have a record. R8: the organizer
 * also gets a reminder before it starts, sent by {@link ReservationReminderJob}.
 *
 * No public method ever throws. The R7 methods run on the mail executor: the
 * organizer lookup is a Supabase call, and neither its latency nor a failure in it
 * may reach the request that saved the reservation.
 */
@Service
public class ReservationEmailNotifier {
    private static final Logger log = LoggerFactory.getLogger(ReservationEmailNotifier.class);

    // Same zone the controller validates booking hours in
    private static final ZoneId TIME_ZONE = ZoneId.of("America/Los_Angeles");

    private static final int MAX_SUBJECT_TITLE_LENGTH = 100;

    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter SUBJECT_TIME = DateTimeFormatter.ofPattern("EEE, MMM d, h:mm a", Locale.US);
    private static final DateTimeFormatter SUBJECT_DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    // Every time in an email is Pacific time and says so: a reader elsewhere would
    // otherwise take "11:00 AM" for their own clock.
    private static final String ZONE_LABEL = " PT";

    private final SupabaseClient supabase;
    private final EmailService emailService;
    private final EmailLinks links;
    private final ObjectMapper objectMapper;

    public ReservationEmailNotifier(SupabaseClient supabase, EmailService emailService, EmailLinks links,
                                    ObjectMapper objectMapper) {
        this.supabase = supabase;
        this.emailService = emailService;
        this.links = links;
        this.objectMapper = objectMapper;
    }

    /** One reservation was created. {@code event} is the row Supabase returned. */
    @Async(AsyncConfig.MAIL_EXECUTOR)
    public void reservationBooked(JsonNode event) {
        try {
            Long hostId = notifiableHostId(event);
            if (hostId == null) {
                return;
            }

            User organizer = findUser(hostId);
            if (canReceive(organizer)) {
                sendBooked(organizer, event);
            }
        } catch (Exception error) {
            logFailure("booking", error);
        }
    }

    /**
     * Several reservations were created in one request (batch or recurring). Each
     * organizer gets one summary of their dates rather than one email per date.
     */
    @Async(AsyncConfig.MAIL_EXECUTOR)
    public void reservationSeriesBooked(List<JsonNode> events) {
        try {
            if (events == null) {
                return;
            }

            // An admin's batch can hold several hosts' reservations
            Map<Long, List<JsonNode>> byHost = new LinkedHashMap<>();
            for (JsonNode event : events) {
                Long hostId = notifiableHostId(event);
                if (hostId != null) {
                    byHost.computeIfAbsent(hostId, id -> new ArrayList<>()).add(event);
                }
            }

            for (Map.Entry<Long, List<JsonNode>> entry : byHost.entrySet()) {
                User organizer = findUser(entry.getKey());
                if (!canReceive(organizer)) {
                    continue;
                }

                if (entry.getValue().size() == 1) {
                    sendBooked(organizer, entry.getValue().get(0));
                } else {
                    sendSeries(organizer, entry.getValue());
                }
            }
        } catch (Exception error) {
            logFailure("series booking", error);
        }
    }

    /**
     * A reservation was edited. Sends nothing unless something the organizer cares
     * about changed. {@code before} is the row read before the update, {@code after}
     * the row Supabase returned.
     */
    @Async(AsyncConfig.MAIL_EXECUTOR)
    public void reservationChanged(JsonNode before, JsonNode after) {
        try {
            Long hostId = notifiableHostId(after);
            if (hostId == null || before == null || !before.isObject()) {
                return;
            }

            List<String> changes = changedFields(before, after);
            if (changes.isEmpty()) {
                return;
            }

            User organizer = findUser(hostId);
            Long previousHostId = positiveId(before.path("host_user_id"));
            User previousOrganizer = previousHostId == null || previousHostId.equals(hostId)
                ? null
                : findUser(previousHostId);

            if (canReceive(organizer)) {
                sendChanged(organizer, before, after, changes, organizer, previousOrganizer, false);
            }

            // Moving a reservation to another host must not make it vanish silently
            // from the previous host's record.
            if (previousOrganizer != null && canReceive(previousOrganizer) && !sameAddress(previousOrganizer, organizer)) {
                sendChanged(previousOrganizer, before, after, changes, organizer, previousOrganizer, true);
            }
        } catch (Exception error) {
            logFailure("change", error);
        }
    }

    /**
     * A reservation was cancelled or deleted. {@code actingUser} is the signed-in
     * user who did it. When that is someone other than the organizer (an admin), they
     * get their own copy as well.
     */
    @Async(AsyncConfig.MAIL_EXECUTOR)
    public void reservationCancelled(JsonNode event, JsonNode actingUser) {
        try {
            Long hostId = notifiableHostId(event);
            if (hostId == null) {
                return;
            }

            User organizer = findUser(hostId);
            User actor = actingUser(actingUser);
            boolean byOrganizer = actor == null || actor.id() == hostId || sameAddress(actor, organizer);

            if (canReceive(organizer)) {
                sendCancelled(organizer.email(), event, cancelledIntro(byOrganizer, actor),
                    byOrganizer ? null : new Detail("Cancelled by", actor.name()));
            }

            // The admin's copy is their own record, so it does not depend on whether
            // the organizer's account can still receive mail.
            if (!byOrganizer && !actor.email().isBlank()) {
                String organizerName = organizer == null ? "the organizer" : organizer.name();
                sendCancelled(actor.email(), event,
                    "You cancelled " + organizerName + "'s reservation in " + EmailLinks.ROOM + ".",
                    new Detail("Host", organizerName));
            }
        } catch (Exception error) {
            logFailure("cancellation", error);
        }
    }

    /**
     * An admin closed dates (Bookable Dates) and these reservations were cancelled by
     * it. Each organizer gets one email per reservation. The admin gets no copy: they
     * confirmed the whole list on screen before saving.
     */
    @Async(AsyncConfig.MAIL_EXECUTOR)
    public void reservationsCancelledByClosure(List<JsonNode> events, JsonNode actingUser) {
        if (events == null) {
            return;
        }

        User actor = null;
        try {
            actor = actingUser(actingUser);
        } catch (Exception error) {
            logFailure("closure cancellation", error);
        }
        Map<Long, User> organizers = new HashMap<>();

        for (JsonNode event : events) {
            // One reservation that can't be mailed must not stop the rest
            try {
                Long hostId = notifiableHostId(event);
                if (hostId == null) {
                    continue;
                }
                if (!organizers.containsKey(hostId)) {
                    organizers.put(hostId, findUser(hostId));
                }

                User organizer = organizers.get(hostId);
                if (!canReceive(organizer)) {
                    continue;
                }

                boolean byOrganizer = actor == null || actor.id() == hostId || sameAddress(actor, organizer);
                sendCancelled(organizer.email(), event,
                    "Your reservation in " + EmailLinks.ROOM
                        + " has been cancelled because the room is no longer available for booking on that date.",
                    byOrganizer ? null : new Detail("Cancelled by", actor.name()));
            } catch (Exception error) {
                logFailure("closure cancellation", error);
            }
        }
    }

    /**
     * R8: reminds the organizer, and only the organizer, that a reservation is coming
     * up. {@code now} is when the reminder goes out; it decides whether the email
     * says "today" or "tomorrow". Runs on the caller's thread: the caller is the
     * reminder job, so there is no request waiting on the organizer lookup.
     *
     * Returns false when the reminder should have gone out but did not (the organizer
     * could not be looked up, or the mail server did not take the message), so the
     * job can try again. True when it was sent or there is nobody to send it to.
     */
    public boolean reservationReminder(JsonNode event, Instant now) {
        try {
            Long hostId = notifiableHostId(event);
            if (hostId == null) {
                return true;
            }

            User organizer = findUser(hostId);
            if (!canReceive(organizer)) {
                return true;
            }
            return sendReminder(organizer, event, now);
        } catch (Exception error) {
            logFailure("reminder", error);
            return false;
        }
    }

    // ── Emails ───────────────────────────────────────────────────────────────

    private void sendBooked(User organizer, JsonNode event) {
        String title = title(event);
        Instant start = instant(event, "start_time");
        Instant end = instant(event, "end_time");

        send(organizer.email(), subject("Reservation confirmed", title, start), new Content(
            "Reservation confirmed",
            title,
            whenLine(start, end, LONG_DATE),
            "Your reservation in " + EmailLinks.ROOM + " is booked.",
            eventDetails(event),
            viewReservation(event),
            null,
            addToCalendar(event, title, start, end)
        ));
    }

    private void sendSeries(User organizer, List<JsonNode> events) {
        List<JsonNode> sorted = new ArrayList<>(events);
        sorted.sort(Comparator.comparing(event -> instant(event, "start_time"),
            Comparator.nullsLast(Comparator.naturalOrder())));

        String sharedTitle = shared(sorted, ReservationEmailNotifier::title);
        Instant first = instant(sorted.get(0), "start_time");
        Instant last = instant(sorted.get(sorted.size() - 1), "start_time");
        int count = sorted.size();

        String subject = "Reservations confirmed: "
            + (sharedTitle == null ? count + " reservations" : forSubject(sharedTitle) + " — " + count + " dates")
            + (first == null ? "" : " starting " + SUBJECT_DAY.format(first.atZone(TIME_ZONE)));
        String range = first == null || last == null ? null
            : SHORT_DATE.format(first.atZone(TIME_ZONE)) + " to " + SHORT_DATE.format(last.atZone(TIME_ZONE));

        List<Detail> details = new ArrayList<>();
        details.add(new Detail("Room", EmailLinks.ROOM));
        details.add(new Detail("Event type", shared(sorted, event -> text(event, "event_type"))));
        details.add(new Detail("Department", shared(sorted, event -> text(event, "department"))));
        details.add(new Detail("Visibility", shared(sorted, ReservationEmailNotifier::visibility)));

        for (int index = 0; index < count; index++) {
            JsonNode event = sorted.get(index);
            String when = whenLine(instant(event, "start_time"), instant(event, "end_time"), SHORT_DATE);
            String row = sharedTitle == null ? title(event) + " — " + when : when;
            details.add(new Detail(index == 0 ? "Dates" : null, row));
        }

        // No calendar button: a Google Calendar link holds a single occurrence
        send(organizer.email(), subject, new Content(
            "Reservations confirmed",
            sharedTitle == null ? count + " reservations" : sharedTitle,
            range == null ? count + " dates" : count + " dates · " + range,
            "Your " + count + " reservations in " + EmailLinks.ROOM + " are booked. Every date is listed below.",
            details,
            viewCalendar(),
            null,
            null
        ));
    }

    private void sendChanged(User recipient, JsonNode before, JsonNode after, List<String> changes,
                             User organizer, User previousOrganizer, boolean forPreviousHost) {
        String title = title(after);
        Instant start = instant(after, "start_time");
        Instant end = instant(after, "end_time");

        List<Detail> details = new ArrayList<>();
        details.add(new Detail("Changed", capitalize(String.join(", ", changes))));
        if (changes.contains("title")) {
            details.add(new Detail("Previous title", title(before)));
        }
        if (changes.contains("time")) {
            details.add(new Detail("New time", whenLine(start, end, LONG_DATE)));
            details.add(new Detail("Previous time",
                whenLine(instant(before, "start_time"), instant(before, "end_time"), LONG_DATE)));
        }
        if (changes.contains("host")) {
            details.add(new Detail("Host", organizer == null ? null : organizer.name()));
            details.add(new Detail("Previous host", previousOrganizer == null ? null : previousOrganizer.name()));
        }
        details.addAll(eventDetails(after));

        String intro;
        if (forPreviousHost) {
            intro = "This reservation in " + EmailLinks.ROOM + " has been moved to "
                + (organizer == null ? "another host" : organizer.name()) + " and is no longer under your name.";
        } else if (changes.contains("host")) {
            intro = "This reservation in " + EmailLinks.ROOM + " has been moved to your name.";
        } else {
            intro = "Your reservation in " + EmailLinks.ROOM + " has been updated.";
        }

        send(recipient.email(), subject("Reservation updated", title, start), new Content(
            "Reservation updated",
            title,
            whenLine(start, end, LONG_DATE),
            intro,
            details,
            viewReservation(after),
            null,
            forPreviousHost ? null : addToCalendar(after, title, start, end)
        ));
    }

    // A deleted event has no page to link to, so the button opens the calendar
    private void sendCancelled(String to, JsonNode event, String intro, Detail actorDetail) {
        String title = title(event);
        Instant start = instant(event, "start_time");

        List<Detail> details = new ArrayList<>();
        details.add(actorDetail);
        details.addAll(eventDetails(event));

        send(to, subject("Reservation cancelled", title, start), new Content(
            "Reservation cancelled",
            title,
            whenLine(start, instant(event, "end_time"), LONG_DATE),
            intro,
            details,
            viewCalendar(),
            null,
            null
        ));
    }

    // Sent on this thread, not queued: the reminder job needs to know whether it went out
    private boolean sendReminder(User organizer, JsonNode event, Instant now) {
        String title = title(event);
        Instant start = instant(event, "start_time");
        Instant end = instant(event, "end_time");
        String startsAt = relativeStart(start, now);

        return emailService.sendNow(EmailLayout.toMessage(List.of(organizer.email()),
            reminderSubject(title, start, startsAt), new Content(
            "Your reservation is coming up",
            title,
            whenLine(start, end, LONG_DATE),
            "Just a reminder that your reservation in " + EmailLinks.ROOM
                + (startsAt == null ? " is coming up." : " starts " + startsAt + "."),
            eventDetails(event),
            viewReservation(event),
            viewCalendar(),
            addToCalendar(event, title, start, end)
        )));
    }

    private static String cancelledIntro(boolean byOrganizer, User actor) {
        if (byOrganizer) {
            return "Your reservation in " + EmailLinks.ROOM + " has been cancelled.";
        }
        return actor.name() + " cancelled your reservation in " + EmailLinks.ROOM + ".";
    }

    // One recipient per message: everyone on a message shares the To header
    private void send(String to, String subject, Content content) {
        emailService.send(EmailLayout.toMessage(List.of(to), subject, content));
    }

    private static List<Detail> eventDetails(JsonNode event) {
        return List.of(
            new Detail("Room", EmailLinks.ROOM),
            new Detail("Event type", text(event, "event_type")),
            new Detail("Department", text(event, "department")),
            new Detail("Visibility", visibility(event))
        );
    }

    private Button viewReservation(JsonNode event) {
        return new Button("View reservation", links.eventUrl(positiveId(event.path("id"))));
    }

    private Button viewCalendar() {
        return new Button("View calendar", links.calendarUrl());
    }

    private static Button addToCalendar(JsonNode event, String title, Instant start, Instant end) {
        return new Button("Add to Google Calendar",
            EmailLinks.googleCalendarUrl(title, start, end, text(event, "description")));
    }

    // ── Change detection ─────────────────────────────────────────────────────

    // Only what the organizer would notice. A field the "before" row doesn't carry
    // is unknown rather than changed, so a partial row can't trigger a false email.
    private static List<String> changedFields(JsonNode before, JsonNode after) {
        List<String> changes = new ArrayList<>();

        if (before.has("title") && !title(before).equals(title(after))) {
            changes.add("title");
        }
        if ((before.has("start_time") && !Objects.equals(instant(before, "start_time"), instant(after, "start_time")))
            || (before.has("end_time") && !Objects.equals(instant(before, "end_time"), instant(after, "end_time")))) {
            changes.add("time");
        }
        for (String field : List.of("event_type", "description", "department")) {
            if (before.has(field) && !Objects.equals(text(before, field), text(after, field))) {
                changes.add(field.replace('_', ' '));
            }
        }
        if (before.has("is_public") && !Objects.equals(visibility(before), visibility(after))) {
            changes.add("visibility");
        }
        if (before.has("host_user_id")
            && !Objects.equals(positiveId(before.path("host_user_id")), positiveId(after.path("host_user_id")))) {
            changes.add("host");
        }

        return changes;
    }

    // ── Users ────────────────────────────────────────────────────────────────

    private record User(long id, String email, String name, boolean enabled) {
    }

    private static boolean canReceive(User user) {
        return user != null && user.enabled() && !user.email().isBlank();
    }

    private static boolean sameAddress(User first, User second) {
        return first != null && second != null && !first.email().isBlank()
            && first.email().equalsIgnoreCase(second.email());
    }

    // Closures (unavailable dates) and host-less rows have nobody to tell
    private static Long notifiableHostId(JsonNode event) {
        if (event == null || !event.isObject() || event.path("is_closure").asBoolean(false)) {
            return null;
        }
        return positiveId(event.path("host_user_id"));
    }

    private User findUser(long id) {
        // Only what an email needs; password_hash is never selected
        JsonNode users = objectMapper.readTree(
            supabase.get("users?id=eq." + id + "&select=id,email,first_name,last_name,enabled")
        );

        if (users == null || !users.isArray() || users.isEmpty()) {
            return null;
        }

        JsonNode user = users.get(0);
        String email = text(user, "email");
        return new User(id, email == null ? "" : email, displayName(user), user.path("enabled").asBoolean(false));
    }

    // The session user is already loaded, so this needs no lookup
    private static User actingUser(JsonNode user) {
        if (user == null || !user.isObject()) {
            return null;
        }

        Long id = positiveId(user.path("id"));
        if (id == null) {
            return null;
        }

        String email = text(user, "email");
        return new User(id, email == null ? "" : email, displayName(user), true);
    }

    private static String displayName(JsonNode user) {
        String first = text(user, "first_name");
        String last = text(user, "last_name");
        String name = ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();

        if (!name.isEmpty()) {
            return name;
        }
        String email = text(user, "email");
        return email == null ? "the organizer" : email;
    }

    // Ids end up in a query string, so only a positive whole number is accepted
    static Long positiveId(JsonNode value) {
        if (value == null) {
            return null;
        }

        long id;
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            id = value.asLong();
        } else if (value.isString() && value.asString().trim().matches("\\d{1,18}")) {
            id = Long.parseLong(value.asString().trim());
        } else {
            return null;
        }

        return id > 0 ? id : null;
    }

    // ── Formatting ───────────────────────────────────────────────────────────

    private static String subject(String prefix, String title, Instant start) {
        return prefix + ": " + forSubject(title)
            + (start == null ? "" : " — " + SUBJECT_TIME.format(start.atZone(TIME_ZONE)) + ZONE_LABEL);
    }

    // "Reminder: Office Hours — tomorrow at 11:00 AM PT", or the date when it is further out
    private static String reminderSubject(String title, Instant start, String startsAt) {
        if (startsAt == null) {
            return subject("Reminder", title, start);
        }
        return "Reminder: " + forSubject(title) + " — " + startsAt;
    }

    // "today at 11:00 AM PT" or "tomorrow at 11:00 AM PT" by the Pacific calendar (a UTC
    // date would say "today" on the evening before); null when it is neither.
    private static String relativeStart(Instant start, Instant now) {
        if (start == null || now == null) {
            return null;
        }

        ZonedDateTime from = start.atZone(TIME_ZONE);
        LocalDate today = now.atZone(TIME_ZONE).toLocalDate();
        String day;
        if (from.toLocalDate().equals(today)) {
            day = "today";
        } else if (from.toLocalDate().equals(today.plusDays(1))) {
            day = "tomorrow";
        } else {
            return null;
        }
        return day + " at " + TIME.format(from) + ZONE_LABEL;
    }

    private static String forSubject(String title) {
        return title.length() <= MAX_SUBJECT_TITLE_LENGTH ? title : title.substring(0, MAX_SUBJECT_TITLE_LENGTH).trim() + "…";
    }

    // Titles are typed by users and go into the subject line, so line breaks and
    // other control characters are flattened before they could start a header.
    private static String title(JsonNode event) {
        String title = text(event, "title");
        if (title == null) {
            return "Reservation";
        }

        String flat = title.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").replaceAll("\\s{2,}", " ").trim();
        return flat.isEmpty() ? "Reservation" : flat;
    }

    // e.g. "Thursday, November 26, 2026 · 11:00 AM – 12:00 PM PT"
    private static String whenLine(Instant start, Instant end, DateTimeFormatter dateFormat) {
        if (start == null) {
            return null;
        }

        ZonedDateTime from = start.atZone(TIME_ZONE);
        String line = dateFormat.format(from) + " · " + TIME.format(from);
        if (end == null) {
            return line + ZONE_LABEL;
        }

        ZonedDateTime to = end.atZone(TIME_ZONE);
        return line + " – " + (to.toLocalDate().equals(from.toLocalDate())
            ? TIME.format(to)
            : dateFormat.format(to) + " · " + TIME.format(to)) + ZONE_LABEL;
    }

    private static String visibility(JsonNode event) {
        JsonNode value = event.path("is_public");
        if (!value.isBoolean()) {
            return null;
        }
        return value.asBoolean() ? "Public" : "Private";
    }

    // The value every event shares, or null when they differ
    private static String shared(List<JsonNode> events, Function<JsonNode, String> field) {
        String value = field.apply(events.get(0));
        for (JsonNode event : events) {
            if (!Objects.equals(value, field.apply(event))) {
                return null;
            }
        }
        return value;
    }

    private static String capitalize(String value) {
        return value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    // Trimmed text, or null when missing, JSON null or blank
    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.isContainer()) {
            return null;
        }

        String text = value.asString().trim();
        return text.isEmpty() ? null : text;
    }

    // Supabase returns "2026-11-26T19:00:00+00:00"; the controller writes "...Z".
    // Same lenient order as the controller's parser.
    static Instant instant(JsonNode event, String field) {
        String value = text(event, field);
        if (value == null) {
            return null;
        }

        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            // Try the next shape
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ignored) {
            // Try the next shape
        }
        try {
            return LocalDateTime.parse(value).atZone(TIME_ZONE).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static void logFailure(String kind, Exception error) {
        // Type and message only: never the body or recipient
        log.warn("Reservation {} email skipped: {}: {}", kind, error.getClass().getSimpleName(), error.getMessage());
    }
}
