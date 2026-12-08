package com.reservation.services;

import com.reservation.config.AsyncConfig;
import jakarta.mail.Message;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
public class EmailService {
    private static final Logger log = LoggerFactory.getLogger(EmailService.class);
    private static final String UTF_8 = StandardCharsets.UTF_8.name();

    // ObjectProvider rather than JavaMailSender directly: Spring Boot only creates
    // the sender bean when spring.mail.host is defined, and a missing bean must not
    // stop the application from starting.
    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final boolean enabled;
    private final String from;
    private final String smtpHost;

    public EmailService(
        ObjectProvider<JavaMailSender> mailSenderProvider,
        @Value("${mail.enabled:false}") boolean enabled,
        @Value("${mail.from:}") String from,
        @Value("${spring.mail.host:}") String smtpHost
    ) {
        this.mailSenderProvider = mailSenderProvider;
        this.enabled = enabled;
        this.from = from;
        this.smtpHost = smtpHost;
    }

    /**
     * Whether {@link #send} would actually hand mail to an SMTP server: mail is
     * enabled and fully configured. For callers that record what they sent (the
     * reminder job), so they don't mark mail as sent while it is only being logged.
     */
    public boolean canSend() {
        return enabled && isConfigured(mailSenderProvider.getIfAvailable(), parseFrom());
    }

    /**
     * Sends the message on the mail executor. Email is best-effort: this method
     * never throws, so a mail outage can never fail the request that triggered it.
     */
    @Async(AsyncConfig.MAIL_EXECUTOR)
    public void send(EmailMessage message) {
        sendNow(message);
    }

    /**
     * Sends the message on the caller's thread and reports whether the SMTP server
     * accepted it. For callers that need the outcome (the reminder job retries a
     * reminder that did not go out). Never throws.
     */
    public boolean sendNow(EmailMessage message) {
        try {
            if (message == null) {
                return false;
            }

            List<String> recipients = cleanRecipients(message.to());
            String subject = cleanSubject(message.subject());
            JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
            InternetAddress fromAddress = parseFrom();
            boolean configured = isConfigured(mailSender, fromAddress);

            if (!enabled || !configured || recipients.isEmpty()) {
                // Neither the body nor the subject is logged: both can carry the
                // title of a private event.
                log.info("Email not sent (enabled={}, configured={}): recipients={}",
                    enabled, configured, recipients.size());
                return false;
            }

            MimeMessage mime = mailSender.createMimeMessage();
            mime.setFrom(fromAddress);
            for (String recipient : recipients) {
                mime.addRecipient(Message.RecipientType.TO, new InternetAddress(recipient));
            }
            mime.setSubject(subject, UTF_8);
            mime.setContent(buildBody(message));

            mailSender.send(mime);
            log.info("Email sent: recipients={}", recipients.size());
            return true;
        } catch (Exception e) {
            // Only the exception type and message: no body, no credentials.
            log.warn("Email could not be sent: {}: {}", e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }

    // An empty MAIL_HOST still yields a sender bean (pointed at nothing),
    // so the host is checked as well as the bean.
    private boolean isConfigured(JavaMailSender mailSender, InternetAddress fromAddress) {
        return mailSender != null && fromAddress != null && smtpHost != null && !smtpHost.isBlank();
    }

    // multipart/alternative with the plain text first: clients show the last part
    // they can render, so HTML wins where it is supported.
    private MimeMultipart buildBody(EmailMessage message) throws Exception {
        MimeMultipart alternative = new MimeMultipart("alternative");

        MimeBodyPart text = new MimeBodyPart();
        text.setText(message.textBody() == null ? "" : message.textBody(), UTF_8, "plain");
        alternative.addBodyPart(text);

        if (message.htmlBody() != null && !message.htmlBody().isBlank()) {
            MimeBodyPart html = new MimeBodyPart();
            html.setText(message.htmlBody(), UTF_8, "html");
            alternative.addBodyPart(html);
        }

        return alternative;
    }

    // Drops blank, malformed and duplicate (case-insensitive) addresses. An address
    // containing CR or LF is rejected outright rather than repaired: a line break
    // there is an attempt to inject extra headers, not a typo.
    private List<String> cleanRecipients(List<String> to) {
        List<String> cleaned = new ArrayList<>();
        if (to == null) {
            return cleaned;
        }

        Set<String> seen = new HashSet<>();
        for (String raw : to) {
            if (raw == null || raw.isBlank() || hasLineBreak(raw)) {
                continue;
            }

            String address = raw.trim();
            try {
                InternetAddress parsed = new InternetAddress(address);
                parsed.validate();
                address = parsed.getAddress();
            } catch (Exception e) {
                continue;
            }

            if (seen.add(address.toLowerCase(Locale.ROOT))) {
                cleaned.add(address);
            }
        }
        return cleaned;
    }

    // Titles are user input and end up in the subject, so line breaks are
    // flattened to spaces before they can start a new header.
    private String cleanSubject(String subject) {
        if (subject == null) {
            return "";
        }
        return subject.replaceAll("[\\r\\n]+", " ").trim();
    }

    // Accepts "addr" or "Name <addr>". Returns null when unset or unusable.
    private InternetAddress parseFrom() {
        if (from == null || from.isBlank() || hasLineBreak(from)) {
            return null;
        }
        try {
            InternetAddress parsed = new InternetAddress(from.trim());
            parsed.validate();
            if (parsed.getPersonal() != null) {
                // Re-set with a charset so a non-ASCII display name is encoded.
                parsed.setPersonal(parsed.getPersonal(), UTF_8);
            }
            return parsed;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean hasLineBreak(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }
}
