package com.reservation.services;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Builds the links that go into emails. */
@Component
public class EmailLinks {
    public static final String ROOM = "BT-216";

    // Google Calendar's "basic" UTC timestamp, e.g. 20260115T173000Z
    private static final DateTimeFormatter CALENDAR_TIME =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    // Descriptions are free text of any length; the whole thing travels in a URL.
    private static final int MAX_DETAILS_LENGTH = 1000;

    private final String frontendBaseUrl;

    public EmailLinks(@Value("${app.frontend.base-url:}") String frontendBaseUrl) {
        this.frontendBaseUrl = frontendBaseUrl;
    }

    /**
     * Link that opens the event on the site (the frontend reads {@code ?eventID=}).
     * Returns null when no base URL is configured, so callers just omit the button.
     */
    public String eventUrl(Object eventId) {
        String calendar = calendarUrl();
        if (calendar == null || eventId == null) {
            return null;
        }

        String id = String.valueOf(eventId).trim();
        if (id.isEmpty()) {
            return null;
        }

        return calendar + "?eventID=" + encode(id);
    }

    /**
     * Link to the calendar page itself, for emails about an event that no longer
     * exists. Returns null when no base URL is configured.
     */
    public String calendarUrl() {
        if (frontendBaseUrl == null || frontendBaseUrl.isBlank()) {
            return null;
        }

        String base = frontendBaseUrl.trim().replaceAll("/+$", "");
        return base + "/index.html";
    }

    /**
     * "Add to Google Calendar" link with the event pre-filled. Returns null when
     * either time is missing.
     */
    public static String googleCalendarUrl(String title, Instant start, Instant end, String details) {
        if (start == null || end == null) {
            return null;
        }

        String safeDetails = details == null ? "" : details.trim();
        if (safeDetails.length() > MAX_DETAILS_LENGTH) {
            safeDetails = safeDetails.substring(0, MAX_DETAILS_LENGTH) + "...";
        }

        return "https://calendar.google.com/calendar/render?action=TEMPLATE"
            + "&text=" + encode(title == null ? "" : title.trim())
            + "&dates=" + CALENDAR_TIME.format(start) + "/" + CALENDAR_TIME.format(end)
            + "&details=" + encode(safeDetails)
            + "&location=" + encode(ROOM);
    }

    // URLEncoder does form encoding (space becomes "+"); %20 is unambiguous in
    // every part of a URL, so normalise to that.
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
