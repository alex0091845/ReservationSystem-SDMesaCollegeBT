package com.reservation.controller;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.reservation.config.SupabaseClient;
import com.reservation.services.AuthService;
import com.reservation.services.ReservationAvailabilityService;
import com.reservation.services.ReservationEmailNotifier;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/events")
public class ReservationController {

    private static final Logger log = LoggerFactory.getLogger(ReservationController.class);
    private static final ZoneId RESERVATION_TIME_ZONE = ZoneId.of("America/Los_Angeles");
    private static final LocalTime RESERVATION_DAY_END = LocalTime.of(17, 0);
    private static final String HAS_CHECK_INS_MESSAGE =
        "This reservation has check-ins, so it can't be deleted. Cancel it instead.";

    private final SupabaseClient supabase;
    private final ObjectMapper objectMapper;
    private final AuthService authService;
    private final ReservationAvailabilityService availability;
    private final ReservationEmailNotifier emailNotifier;

    public ReservationController(SupabaseClient supabase, ObjectMapper objectMapper, AuthService authService,
                                 ReservationAvailabilityService availability, ReservationEmailNotifier emailNotifier) {
        this.supabase = supabase;
        this.objectMapper = objectMapper;
        this.authService = authService;
        this.availability = availability;
        this.emailNotifier = emailNotifier;
    }

    @GetMapping
    public ResponseEntity<String> getAll(HttpServletRequest request) {
        return visibleEvents(supabase.get("events?select=*,users(first_name,last_name)"), request);
    }

    @GetMapping("/{id}")
    public ResponseEntity<String> getById(@PathVariable int id, HttpServletRequest request) {
        return visibleEvents(
            supabase.get("events?id=eq." + id + "&select=*,users(first_name,last_name)"), request
        );
    }

    @GetMapping("/by-user/{userId}")
    public ResponseEntity<String> getByUser(@PathVariable int userId, HttpServletRequest request) {
        return visibleEvents(
            supabase.get("events?host_user_id=eq." + userId + "&select=*,users(first_name,last_name)"), request
        );
    }

    @GetMapping("/public")
    public ResponseEntity<String> getPublic() {
        return ResponseEntity.ok(supabase.get(
            "events?is_public=eq.true&cancelled_at=is.null&select=*,users(first_name,last_name)"
        ));
    }

    private ResponseEntity<String> visibleEvents(String response, HttpServletRequest request) {
        JsonNode viewer = (JsonNode) request.getAttribute("currentUser");
        if (authService.isFacultyOrAdmin(viewer)) {
            return ResponseEntity.ok(response);
        }

        try {
            JsonNode events = objectMapper.readTree(response);
            if (!events.isArray()) {
                throw new IllegalStateException("Unexpected events response");
            }

            ArrayNode safeEvents = objectMapper.createArrayNode();
            for (JsonNode event : events) {
                // Cancelled reservations are only shown to faculty and admins
                if (isCancelled(event)) {
                    continue;
                }

                if (event.path("is_public").asBoolean(false)) {
                    safeEvents.add(event);
                    continue;
                }

                ObjectNode genericEvent = objectMapper.createObjectNode();
                genericEvent.set("id", event.get("id"));
                genericEvent.set("start_time", event.get("start_time"));
                genericEvent.set("end_time", event.get("end_time"));
                genericEvent.put("is_public", false);
                genericEvent.put("title", "Private event");
                safeEvents.add(genericEvent);
            }

            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(safeEvents.toString());
        } catch (Exception error) {
            throw new IllegalStateException("Could not safely prepare event response");
        }
    }

    @PostMapping
    public ResponseEntity<String> create(@RequestBody String body, HttpServletRequest request) {
        try {
            ObjectNode eventBody = normalizeNewEventBody(body);

            if (!canSaveWithRequestedHost(request, eventBody)) {
                return jsonError(403, "You do not have permission to save this reservation for that host.");
            }

            availability.validateDates(List.of(reservationDate(eventBody)));
            SupabaseClient.SupabaseResponse saved = supabase.postResponse("events", objectMapper.writeValueAsString(eventBody));

            if (saved.isSuccessful()) {
                notifySafely(() -> writtenRows(saved).forEach(emailNotifier::reservationBooked));
            }
            return fromSupabase(saved);
        } catch (ResponseStatusException error) {
            return jsonError(error.getStatusCode().value(), error.getReason());
        } catch (IllegalArgumentException error) {
            return jsonError(400, error.getMessage());
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    @PostMapping("/batch")
    public ResponseEntity<String> createBatch(@RequestBody String body, HttpServletRequest request) {
        try {
            JsonNode input = objectMapper.readTree(body);
            JsonNode inputEvents = input.isArray() ? input : input.path("events");

            if (!inputEvents.isArray() || inputEvents.isEmpty()) {
                return jsonError(400, "At least one reservation is required.");
            }

            ArrayNode eventBodies = objectMapper.createArrayNode();

            for (int index = 0; index < inputEvents.size(); index++) {
                ObjectNode eventBody;

                try {
                    eventBody = normalizeNewEventInput(inputEvents.get(index));
                } catch (IllegalArgumentException error) {
                    return jsonError(400, "Reservation " + (index + 1) + ": " + error.getMessage());
                }

                if (!canSaveWithRequestedHost(request, eventBody)) {
                    return jsonError(403, "You do not have permission to save reservation " + (index + 1) + " for that host.");
                }

                eventBodies.add(eventBody);
            }

            validateAvailability(eventBodies);
            return saveSeries(eventBodies);
        } catch (ResponseStatusException error) {
            return jsonError(error.getStatusCode().value(), error.getReason());
        } catch (IllegalArgumentException error) {
            return jsonError(400, error.getMessage());
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    @PostMapping("/recurring")
    public ResponseEntity<String> createRecurring(@RequestBody String body, HttpServletRequest request) {
        try {
            JsonNode input = objectMapper.readTree(body);

            if (input == null || !input.isObject()) {
                return jsonError(400, "Recurring reservation body must be a JSON object.");
            }

            JsonNode eventTemplate = input.path("event");
            JsonNode ranges = input.path("ranges");

            if (!eventTemplate.isObject()) {
                return jsonError(400, "Recurring reservation event details are required.");
            }

            if (!ranges.isArray() || ranges.isEmpty()) {
                return jsonError(400, "At least one recurring reservation time range is required.");
            }

            ArrayNode eventBodies = objectMapper.createArrayNode();

            for (int rangeIndex = 0; rangeIndex < ranges.size(); rangeIndex++) {
                JsonNode range = ranges.get(rangeIndex);

                if (!range.isObject()) {
                    return jsonError(400, "Recurring reservation range " + (rangeIndex + 1) + " is invalid.");
                }

                ZonedDateTime baseStart = parseReservationDateTime(
                    requiredText(range, "start_time", "Recurring reservation start time is required."),
                    "start_time"
                );
                ZonedDateTime baseEnd = parseReservationDateTime(
                    requiredText(range, "end_time", "Recurring reservation end time is required."),
                    "end_time"
                );
                int weekCount = readWeekCount(range.path("week_count"));
                Set<Integer> excludedWeekOffsets = readExcludedWeekOffsets(
                    range.path("excluded_week_offsets"),
                    weekCount
                );

                for (int weekOffset = 0; weekOffset < weekCount; weekOffset++) {
                    if (excludedWeekOffsets.contains(weekOffset)) {
                        continue;
                    }

                    ObjectNode occurrenceInput = ((ObjectNode) eventTemplate).deepCopy();
                    occurrenceInput.put("start_time", baseStart.plusWeeks(weekOffset).toInstant().toString());
                    occurrenceInput.put("end_time", baseEnd.plusWeeks(weekOffset).toInstant().toString());

                    ObjectNode eventBody;

                    try {
                        eventBody = normalizeNewEventInput(occurrenceInput);
                    } catch (IllegalArgumentException error) {
                        return jsonError(
                            400,
                            "Recurring reservation range " + (rangeIndex + 1) +
                                ", week " + (weekOffset + 1) + ": " + error.getMessage()
                        );
                    }

                    if (!canSaveWithRequestedHost(request, eventBody)) {
                        return jsonError(403, "You do not have permission to save this recurring reservation for that host.");
                    }

                    eventBodies.add(eventBody);
                }
            }

            validateAvailability(eventBodies);
            return saveSeries(eventBodies);
        } catch (ResponseStatusException error) {
            return jsonError(error.getStatusCode().value(), error.getReason());
        } catch (IllegalArgumentException error) {
            return jsonError(400, error.getMessage());
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<String> update(@PathVariable int id, @RequestBody String body, HttpServletRequest request) {
        try {
            JsonNode existingEvent = getExistingEvent(id);

            if (existingEvent == null) {
                return jsonError(404, "Reservation not found.");
            }

            if (existingEvent.path("is_closure").asBoolean(false)) {
                return updateClosureDescription(id, body, request);
            }

            if (!canModifyExistingEvent(request, existingEvent)) {
                return jsonError(403, "You do not have permission to modify this reservation.");
            }

            if (isCancelled(existingEvent)) {
                return jsonError(409, "Cancelled reservations can't be edited.");
            }

            ObjectNode eventBody = normalizeEventBody(body);

            if (!canSaveWithRequestedHost(request, eventBody)) {
                return jsonError(403, "You do not have permission to save this reservation for that host.");
            }

            if (reservationTimesChanged(existingEvent, eventBody)) {
                // Once a reservation has started, its time is part of the record. Moving it
                // would also let a past reservation be shifted forward and then deleted.
                if (hasStarted(existingEvent)) {
                    return jsonError(409, "The time of a reservation that has already started can't be changed.");
                }

                // An upcoming reservation can be moved, but only to another future time
                validateStartsInFuture(eventBody);
                availability.validateDates(List.of(reservationDate(eventBody)));
            }
            SupabaseClient.SupabaseResponse saved =
                supabase.patchResponse("events?id=eq." + id, objectMapper.writeValueAsString(eventBody));

            if (saved.isSuccessful()) {
                notifySafely(() -> writtenRows(saved).forEach(
                    updated -> emailNotifier.reservationChanged(existingEvent, updated)
                ));
            }
            return fromSupabase(saved);
        } catch (ResponseStatusException error) {
            return jsonError(error.getStatusCode().value(), error.getReason());
        } catch (IllegalArgumentException error) {
            return jsonError(400, error.getMessage());
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable int id, HttpServletRequest request) {
        JsonNode existingEvent = getExistingEvent(id);

        if (existingEvent == null) {
            return jsonError(404, "Reservation not found.");
        }

        if (existingEvent.path("is_closure").asBoolean(false)) {
            return jsonError(403, "Manage unavailable dates in Bookable Dates.");
        }

        if (!canModifyExistingEvent(request, existingEvent)) {
            return jsonError(403, "You do not have permission to delete this reservation.");
        }

        String blockedReason = deletionBlockedReason(id, existingEvent);

        if (blockedReason != null) {
            return jsonError(409, blockedReason);
        }

        // Check-ins are never cleared here. attendees.event_id has no ON DELETE rule, so if
        // someone checks in after the check above, Postgres refuses the delete instead.
        SupabaseClient.SupabaseResponse deleted = supabase.delete("events?id=eq." + id);

        // Another request removed it first: nothing was deleted here, so no second email
        if (deleted.deletedNothing()) {
            return jsonError(404, "Reservation not found.");
        }
        if (deleted.isSuccessful()) {
            notifySafely(() -> emailNotifier.reservationCancelled(existingEvent, getCurrentUser(request)));
        }
        return DeleteOutcome.toResponse(deleted, HAS_CHECK_INS_MESSAGE);
    }

    // Cancelling gives the reservation's time back so others can book the room (C1 #71, R6 #100).
    // One that never happened (not started, nobody checked in) is removed entirely; anything
    // else is kept on record with its check-ins and marked cancelled.
    @PostMapping("/{id}/cancel")
    public ResponseEntity<String> cancel(@PathVariable int id, HttpServletRequest request) {
        JsonNode existingEvent = getExistingEvent(id);

        if (existingEvent == null) {
            return jsonError(404, "Reservation not found.");
        }

        if (existingEvent.path("is_closure").asBoolean(false)) {
            return jsonError(403, "Manage unavailable dates in Bookable Dates.");
        }

        if (!canModifyExistingEvent(request, existingEvent)) {
            return jsonError(403, "You do not have permission to cancel this reservation.");
        }

        if (isCancelled(existingEvent)) {
            return jsonError(409, "This reservation is already cancelled.");
        }

        if (hasEnded(existingEvent)) {
            return jsonError(409, "Past reservations can't be cancelled.");
        }

        if (deletionBlockedReason(id, existingEvent) == null) {
            SupabaseClient.SupabaseResponse deleted = supabase.delete("events?id=eq." + id);

            // Another request removed it first: nothing was deleted here, so no second email
            if (deleted.deletedNothing()) {
                return jsonError(404, "Reservation not found.");
            }
            if (deleted.isSuccessful()) {
                notifySafely(() -> emailNotifier.reservationCancelled(existingEvent, getCurrentUser(request)));
                return cancelOutcome("deleted", null);
            }

            // Anything but a check-in landing after the check above is a real failure.
            // A new check-in means the reservation must be kept, so cancel it instead.
            if (!deleted.isForeignKeyViolation()) {
                return jsonError(502, "The cancellation could not be completed. Please try again.");
            }
        }

        ObjectNode cancellation = objectMapper.createObjectNode();
        cancellation.put("cancelled_at", Instant.now().toString());

        // Only a row that is still active matches, so two cancels at once can't both apply
        SupabaseClient.SupabaseResponse response = supabase.patchResponse(
            "events?id=eq." + id + "&cancelled_at=is.null",
            cancellation.toString()
        );

        if (!response.isSuccessful()) {
            return fromSupabase(response);
        }

        JsonNode cancelledRows = objectMapper.readTree(response.body());

        if (!cancelledRows.isArray() || cancelledRows.isEmpty()) {
            return jsonError(409, "This reservation is already cancelled.");
        }

        notifySafely(() -> emailNotifier.reservationCancelled(cancelledRows.get(0), getCurrentUser(request)));
        return cancelOutcome("cancelled", cancelledRows.get(0).path("cancelled_at").asText());
    }

    // Batch and recurring creates insert every occurrence in one POST
    private ResponseEntity<String> saveSeries(ArrayNode eventBodies) {
        SupabaseClient.SupabaseResponse saved = supabase.postResponse("events", objectMapper.writeValueAsString(eventBodies));

        if (saved.isSuccessful()) {
            notifySafely(() -> emailNotifier.reservationSeriesBooked(writtenRows(saved)));
        }
        return fromSupabase(saved);
    }

    // R7 confirmation emails only follow a write Supabase confirmed. They are
    // best-effort, so even reading the saved rows for them is guarded: nothing here
    // may turn a saved reservation into an error response.
    private void notifySafely(Runnable notification) {
        try {
            notification.run();
        } catch (Exception error) {
            log.warn("Reservation email could not be queued: {}", error.getClass().getSimpleName());
        }
    }

    // Prefer: return=representation makes PostgREST answer a write with the rows it wrote
    private List<JsonNode> writtenRows(SupabaseClient.SupabaseResponse response) {
        JsonNode body = objectMapper.readTree(response.body());
        List<JsonNode> rows = new ArrayList<>();

        if (body != null && body.isArray()) {
            for (JsonNode row : body) {
                rows.add(row);
            }
        }
        return rows;
    }

    // Tells the page whether the reservation is gone or kept as cancelled
    private ResponseEntity<String> cancelOutcome(String outcome, String cancelledAt) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("outcome", outcome);

        if (cancelledAt != null) {
            body.put("cancelled_at", cancelledAt);
        }

        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body.toString());
    }

    // C1 (#71): only a reservation that hasn't started and has no check-ins can be deleted.
    // Anything else stays on record and can at most be cancelled. Returns null when the
    // delete may go ahead.
    private String deletionBlockedReason(int id, JsonNode existingEvent) {
        if (hasEnded(existingEvent)) {
            return "Past reservations can't be deleted.";
        }

        if (hasStarted(existingEvent)) {
            return "This reservation is in progress, so it can't be deleted. Cancel it instead.";
        }

        if (hasCheckIns(id)) {
            return HAS_CHECK_INS_MESSAGE;
        }

        return null;
    }

    private boolean hasCheckIns(int eventId) {
        JsonNode checkIns = objectMapper.readTree(
            supabase.get("attendees?event_id=eq." + eventId + "&select=id&limit=1")
        );

        if (!checkIns.isArray()) {
            throw new IllegalStateException("Could not check this reservation's check-ins.");
        }

        return !checkIns.isEmpty();
    }

    private boolean hasStarted(JsonNode event) {
        return !eventInstant(event, "start_time").isAfter(Instant.now());
    }

    private boolean hasEnded(JsonNode event) {
        return !eventInstant(event, "end_time").isAfter(Instant.now());
    }

    private Instant eventInstant(JsonNode event, String fieldName) {
        return parseReservationDateTime(event.path(fieldName).asText(), fieldName).toInstant();
    }

    private boolean isCancelled(JsonNode event) {
        return event.hasNonNull("cancelled_at");
    }

    // An unavailable date's reason is its event description. Admins can change that one field
    // here; everything else about a closure stays with the Bookable Dates save.
    private ResponseEntity<String> updateClosureDescription(int id, String body, HttpServletRequest request) {
        JsonNode currentUser = getCurrentUser(request);

        if (currentUser == null || !authService.isAdmin(currentUser)) {
            return jsonError(403, "Manage unavailable dates in Bookable Dates.");
        }

        JsonNode input;

        try {
            input = objectMapper.readTree(body);
        } catch (Exception error) {
            throw new IllegalArgumentException("Event body could not be parsed.");
        }

        if (!input.isObject() || input.size() != 1 || !input.has("description")) {
            return jsonError(403, "Manage unavailable dates in Bookable Dates.");
        }

        JsonNode description = input.get("description");

        if (!description.isNull() && !description.isTextual()) {
            throw new IllegalArgumentException("Description must be text.");
        }

        String reason = description.isNull() ? "" : description.asText().trim();
        ObjectNode closureBody = objectMapper.createObjectNode();

        if (reason.isEmpty()) {
            closureBody.putNull("description");
        } else {
            closureBody.put("description", reason);
        }

        return fromSupabase(supabase.patchResponse("events?id=eq." + id, objectMapper.writeValueAsString(closureBody)));
    }

    private ObjectNode normalizeEventBody(String body) {
        try {
            JsonNode input = objectMapper.readTree(body);

            return normalizeEventInput(input);
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("Event body could not be parsed.");
        }
    }

    // New reservations may not start in the past. Updates only apply this check when they
    // change the time, so an already-past reservation stays correctable (fixing a title,
    // host, or attendees).
    private ObjectNode normalizeNewEventBody(String body) {
        ObjectNode event = normalizeEventBody(body);

        validateStartsInFuture(event);

        return event;
    }

    private ObjectNode normalizeNewEventInput(JsonNode input) {
        ObjectNode event = normalizeEventInput(input);

        validateStartsInFuture(event);

        return event;
    }

    private ObjectNode normalizeEventInput(JsonNode input) {
        if (!input.isObject()) {
            throw new IllegalArgumentException("Event body must be a JSON object.");
        }

        if (input.path("is_closure").asBoolean(false)
            || "Unavailable".equalsIgnoreCase(input.path("event_type").asText())) {
            throw new IllegalArgumentException("Manage unavailable dates in Bookable Dates.");
        }

        ObjectNode event = objectMapper.createObjectNode();

        copyIntegerField(input, event, "host_user_id", "host_user_id", "user_id");
        copyField(input, event, "start_time", "start_time", "start");
        copyField(input, event, "end_time", "end_time", "end");
        copyField(input, event, "event_type", "event_type");
        copyField(input, event, "description", "description");
        copyField(input, event, "title", "title");
        copyField(input, event, "department", "department");
        copyBooleanField(input, event, "is_public", "is_public");
        copyField(input, event, "recurrence_group_id", "recurrence_group_id");

        validateEventBody(event);

        return event;
    }

    private String requiredText(JsonNode input, String fieldName, String message) {
        JsonNode value = input.get(fieldName);

        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(message);
        }

        return value.asText();
    }

    private int readWeekCount(JsonNode input) {
        if (!input.isIntegralNumber() || !input.canConvertToInt() || input.asInt() < 1) {
            throw new IllegalArgumentException("Recurring reservation week_count must be a positive whole number.");
        }

        return input.asInt();
    }

    private Set<Integer> readExcludedWeekOffsets(JsonNode input, int weekCount) {
        Set<Integer> weekOffsets = new LinkedHashSet<>();

        if (input.isMissingNode() || input.isNull()) {
            return weekOffsets;
        }

        if (!input.isArray()) {
            throw new IllegalArgumentException("Recurring reservation excluded week offsets must be an array.");
        }

        for (JsonNode value : input) {
            if (
                !value.isIntegralNumber() ||
                !value.canConvertToInt() ||
                value.asInt() < 0 ||
                value.asInt() >= weekCount
            ) {
                throw new IllegalArgumentException(
                    "Recurring reservation excluded week offsets must fall within the requested duration."
                );
            }

            weekOffsets.add(value.asInt());
        }

        if (weekOffsets.size() == weekCount) {
            throw new IllegalArgumentException("A recurring reservation cannot exclude every week.");
        }

        return weekOffsets;
    }

    private JsonNode getExistingEvent(int id) {
        try {
            // The descriptive columns let a confirmation email say what changed or was
            // cancelled; after a delete this row is the only copy left.
            String response = supabase.get(
                "events?id=eq." + id + "&select=id,host_user_id,start_time,end_time,is_closure,cancelled_at," +
                    "title,event_type,description,department,is_public"
            );
            JsonNode events = objectMapper.readTree(response);

            if (!events.isArray() || events.isEmpty()) {
                return null;
            }

            return events.get(0);
        } catch (Exception error) {
            throw new RuntimeException("Could not verify reservation ownership.");
        }
    }

    private boolean canModifyExistingEvent(HttpServletRequest request, JsonNode existingEvent) {
        JsonNode currentUser = getCurrentUser(request);

        if (currentUser == null) {
            return false;
        }

        if (authService.isAdmin(currentUser)) {
            return true;
        }

        return authService.isFacultyOrAdmin(currentUser) &&
            userOwnsHostId(currentUser, existingEvent.path("host_user_id"));
    }

    private boolean canSaveWithRequestedHost(HttpServletRequest request, ObjectNode eventBody) {
        JsonNode currentUser = getCurrentUser(request);

        if (currentUser == null) {
            return false;
        }

        if (authService.isAdmin(currentUser)) {
            return true;
        }

        return userOwnsHostId(currentUser, eventBody.path("host_user_id"));
    }

    private JsonNode getCurrentUser(HttpServletRequest request) {
        Object currentUser = request.getAttribute("currentUser");

        return currentUser instanceof JsonNode ? (JsonNode) currentUser : null;
    }

    private boolean userOwnsHostId(JsonNode currentUser, JsonNode hostUserId) {
        if (!hostUserId.canConvertToLong() || !currentUser.path("id").canConvertToLong()) {
            return false;
        }

        return hostUserId.asLong() == currentUser.path("id").asLong();
    }

    private void copyField(JsonNode input, ObjectNode output, String outputField, String... inputFields) {
        JsonNode value = firstValue(input, inputFields);

        if (value != null && !value.isNull()) {
            output.set(outputField, value);
        }
    }

    private void copyIntegerField(JsonNode input, ObjectNode output, String outputField, String... inputFields) {
        JsonNode value = firstValue(input, inputFields);

        if (value == null || value.isNull()) {
            return;
        }

        if (value.isInt() || value.isLong()) {
            output.put(outputField, value.asLong());
            return;
        }

        if (value.isTextual()) {
            try {
                output.put(outputField, Long.parseLong(value.asText()));
                return;
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException(outputField + " must be a number.");
            }
        }

        throw new IllegalArgumentException(outputField + " must be a number.");
    }

    private void copyBooleanField(JsonNode input, ObjectNode output, String outputField, String... inputFields) {
        JsonNode value = firstValue(input, inputFields);

        if (value == null || value.isNull()) {
            return;
        }

        if (value.isBoolean()) {
            output.put(outputField, value.asBoolean());
            return;
        }

        if (value.isTextual()) {
            output.put(outputField, Boolean.parseBoolean(value.asText()));
            return;
        }

        throw new IllegalArgumentException(outputField + " must be true or false.");
    }

    private JsonNode firstValue(JsonNode input, String... fieldNames) {
        for (String fieldName : fieldNames) {
            JsonNode value = input.get(fieldName);

            if (value != null && !value.isNull()) {
                return value;
            }
        }

        return null;
    }

    private void validateEventBody(ObjectNode event) {
        requireField(event, "host_user_id");
        requireField(event, "start_time");
        requireField(event, "end_time");
        requireField(event, "event_type");
        requireField(event, "description");
        requireField(event, "title");
        requireField(event, "department");
        requireField(event, "is_public");

        validateReservationTimeWindow(event);
    }

    private void validateReservationTimeWindow(ObjectNode event) {
        ZonedDateTime startTime = parseReservationDateTime(
            event.path("start_time").asText(),
            "start_time"
        );
        ZonedDateTime endTime = parseReservationDateTime(
            event.path("end_time").asText(),
            "end_time"
        );

        if (!endTime.isAfter(startTime)) {
            throw new IllegalArgumentException("End time must be after start time.");
        }

        if (!startTime.toLocalDate().equals(endTime.toLocalDate())) {
            throw new IllegalArgumentException("Reservations must start and end on the same day.");
        }

        if (!startTime.toLocalTime().isBefore(RESERVATION_DAY_END)) {
            throw new IllegalArgumentException("Start time must be before 5:00 PM.");
        }

        if (endTime.toLocalTime().isAfter(RESERVATION_DAY_END)) {
            throw new IllegalArgumentException("Reservations must end by 5:00 PM.");
        }

        event.put("start_time", startTime.toInstant().toString());
        event.put("end_time", endTime.toInstant().toString());
    }

    private void validateStartsInFuture(ObjectNode event) {
        ZonedDateTime startTime = parseReservationDateTime(
            event.path("start_time").asText(),
            "start_time"
        );

        if (!startTime.isAfter(ZonedDateTime.now(RESERVATION_TIME_ZONE))) {
            throw new IllegalArgumentException("Reservations cannot be scheduled in the past.");
        }
    }

    private LocalDate reservationDate(JsonNode event) {
        return parseReservationDateTime(event.path("start_time").asText(), "start_time").toLocalDate();
    }

    private void validateAvailability(ArrayNode events) {
        List<LocalDate> dates = new ArrayList<>();
        for (JsonNode event : events) {
            dates.add(reservationDate(event));
        }
        availability.validateDates(dates);
    }

    private boolean reservationTimesChanged(JsonNode existing, JsonNode updated) {
        for (String field : List.of("start_time", "end_time")) {
            if (!existing.hasNonNull(field) || !parseReservationDateTime(existing.path(field).asText(), field).toInstant()
                .equals(parseReservationDateTime(updated.path(field).asText(), field).toInstant())) {
                return true;
            }
        }
        return false;
    }

    private ZonedDateTime parseReservationDateTime(String value, String fieldName) {
        try {
            return Instant.parse(value).atZone(RESERVATION_TIME_ZONE);
        } catch (DateTimeParseException ignored) {
            // Try a broader set of accepted timestamp shapes below.
        }

        try {
            return OffsetDateTime.parse(value).atZoneSameInstant(RESERVATION_TIME_ZONE);
        } catch (DateTimeParseException ignored) {
            // Try local date-time as a final fallback.
        }

        try {
            return LocalDateTime.parse(value).atZone(RESERVATION_TIME_ZONE);
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException(fieldName + " must be a valid date and time.");
        }
    }

    private void requireField(ObjectNode event, String fieldName) {
        JsonNode value = event.get(fieldName);

        if (value == null || value.isNull() || (value.isTextual() && value.asText().isBlank())) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
    }

    private ResponseEntity<String> fromSupabase(SupabaseClient.SupabaseResponse response) {
        if (!response.isSuccessful()) {
            try {
                String code = objectMapper.readTree(response.body()).path("code").asText();
                if ("23P01".equals(code)) {
                    return jsonError(409, "This time overlaps an existing reservation. Choose a different time.");
                }
                if ("40P01".equals(code) || "40001".equals(code)) {
                    return jsonError(409, "Another reservation changed while saving. Please try again.");
                }
            } catch (Exception ignored) {
                // Keep unexpected database responses private
            }
            return jsonError(502, "The database could not complete this request.");
        }
        return ResponseEntity.status(response.statusCode())
            .contentType(MediaType.APPLICATION_JSON)
            .body(response.body());
    }

    private ResponseEntity<String> jsonError(int status, String message) {
        ObjectNode error = objectMapper.createObjectNode();
        error.put("error", message);

        return ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_JSON)
            .body(error.toString());
    }
}
