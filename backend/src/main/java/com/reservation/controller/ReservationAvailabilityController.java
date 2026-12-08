package com.reservation.controller;

import com.reservation.services.ReservationAvailabilityService;
import com.reservation.services.ReservationEmailNotifier;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.Map;

@RestController
@RequestMapping("/api/reservation-availability")
public class ReservationAvailabilityController {
    private static final Logger log = LoggerFactory.getLogger(ReservationAvailabilityController.class);
    private final ReservationAvailabilityService availability;
    private final ReservationEmailNotifier emailNotifier;

    public ReservationAvailabilityController(ReservationAvailabilityService availability,
                                             ReservationEmailNotifier emailNotifier) {
        this.availability = availability;
        this.emailNotifier = emailNotifier;
    }

    @GetMapping
    public ResponseEntity<?> get() {
        try {
            return ResponseEntity.ok(availability.toJson(availability.get()));
        } catch (ResponseStatusException error) {
            return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", error.getReason()));
        }
    }

    @PatchMapping
    public ResponseEntity<?> save(@RequestBody JsonNode input, HttpServletRequest request) {
        try {
            ReservationAvailabilityService.Saved saved = availability.saveAndReport(input);
            notifyCancelled(saved, request);
            return ResponseEntity.ok(availability.toJson(saved.settings()));
        } catch (ReservationAvailabilityService.CancellationConfirmationRequired error) {
            return ResponseEntity.status(409).body(Map.of("error", error.getMessage(),
                "conflicting_reservations", error.reservations()));
        } catch (IllegalArgumentException error) {
            return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
        } catch (ResponseStatusException error) {
            return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", error.getReason()));
        }
    }

    // R7: closing a date cancels the reservations on it, and their organizers are
    // told like for any other cancellation. Best-effort: the settings are already
    // saved, so nothing here may turn that into an error response.
    private void notifyCancelled(ReservationAvailabilityService.Saved saved, HttpServletRequest request) {
        if (saved.cancelledReservations().isEmpty()) return;
        try {
            Object currentUser = request.getAttribute("currentUser");
            emailNotifier.reservationsCancelledByClosure(saved.cancelledReservations(),
                currentUser instanceof JsonNode ? (JsonNode) currentUser : null);
        } catch (Exception error) {
            log.warn("Cancellation emails could not be queued: {}", error.getClass().getSimpleName());
        }
    }
}
