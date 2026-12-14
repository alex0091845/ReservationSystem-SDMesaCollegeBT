package com.reservation.services;

import java.util.List;

/**
 * One outgoing email. {@code textBody} and {@code htmlBody} are the two
 * alternatives of the same content; EmailLayout produces both.
 */
public record EmailMessage(List<String> to, String subject, String textBody, String htmlBody) {
}
