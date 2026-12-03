package com.reservation.services;

import java.util.List;
import java.util.Locale;

/**
 * Renders the one shared email design as an HTML body and a plain-text body.
 * Pure string building on purpose: no template engine, no Spring, no state.
 *
 * Every value in {@link Content} is treated as untrusted (event titles and
 * descriptions are typed by users), so everything is HTML-escaped here and
 * callers must pass raw, unescaped text.
 */
public final class EmailLayout {
    public static final String SITE_NAME = "BT-216 Events";
    public static final String FOOTER =
        "This is an automated message from the BT-216 reservation system.";

    // Project brand colours (contrast checked against WCAG AA).
    private static final String BRAND = "#0054a4";      // Mesa Blue
    private static final String TEXT = "#111827";
    private static final String MUTED = "#435660";
    private static final String PAGE_BACKGROUND = "#f3f4f6";
    private static final String BORDER = "#e5e7eb";

    // System fonts only: web fonts are stripped by most email clients.
    private static final String FONT =
        "-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif";

    private EmailLayout() {
    }

    /** A link rendered as a button. Dropped unless the URL is http(s). */
    public record Button(String label, String url) {
    }

    /** One "label: value" line, e.g. ("Host", "Dr. Smith"). */
    public record Detail(String label, String value) {
    }

    /** Everything is optional: null or blank parts are simply left out. */
    public record Content(
        String heading,
        String eventTitle,
        String whenLine,
        String intro,
        List<Detail> details,
        Button primary,
        Button secondary,
        Button calendar
    ) {
    }

    /** Renders both bodies and wraps them in a ready-to-send message. */
    public static EmailMessage toMessage(List<String> to, String subject, Content content) {
        return new EmailMessage(to, subject, renderText(content), renderHtml(content));
    }

    // Table layout and inline styles throughout: Outlook and Gmail ignore or strip
    // <style> blocks, flexbox and most modern CSS.
    public static String renderHtml(Content c) {
        StringBuilder card = new StringBuilder();

        if (hasText(c.heading())) {
            card.append("<h1 style=\"margin:0 0 24px;font-size:24px;line-height:32px;font-weight:700;")
                .append("text-align:center;color:").append(TEXT).append(";\">")
                .append(escape(c.heading())).append("</h1>\n");
        }

        if (hasText(c.eventTitle())) {
            card.append("<p style=\"margin:0 0 4px;font-size:18px;line-height:26px;font-weight:700;color:")
                .append(TEXT).append(";\">").append(escape(c.eventTitle())).append("</p>\n");
        }

        if (hasText(c.whenLine())) {
            card.append("<p style=\"margin:0 0 12px;font-size:15px;line-height:22px;color:")
                .append(MUTED).append(";\">").append(escape(c.whenLine())).append("</p>\n");
        }

        if (isUsable(c.calendar())) {
            card.append(smallButton(c.calendar()));
        }

        if (hasText(c.intro())) {
            card.append("<p style=\"margin:16px 0 0;font-size:16px;line-height:24px;color:")
                .append(TEXT).append(";\">").append(escapeMultiline(c.intro())).append("</p>\n");
        }

        card.append(detailTable(c.details()));

        if (isUsable(c.primary())) {
            card.append(wideButton(c.primary(), true));
        }
        if (isUsable(c.secondary())) {
            card.append(wideButton(c.secondary(), false));
        }

        return "<!DOCTYPE html>\n"
            + "<html lang=\"en\">\n<head>\n"
            + "<meta charset=\"UTF-8\">\n"
            + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
            + "<title>" + escape(hasText(c.heading()) ? c.heading() : SITE_NAME) + "</title>\n"
            + "</head>\n"
            + "<body style=\"margin:0;padding:0;background-color:" + PAGE_BACKGROUND + ";\">\n"
            + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" "
            + "bgcolor=\"" + PAGE_BACKGROUND + "\" style=\"background-color:" + PAGE_BACKGROUND
            + ";font-family:" + FONT + ";\">\n"
            + "<tr><td align=\"center\" style=\"padding:32px 16px;\">\n"
            + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" "
            + "style=\"max-width:600px;\">\n"
            + "<tr><td align=\"center\" style=\"padding:0 0 20px;font-family:" + FONT
            + ";font-size:20px;line-height:28px;font-weight:700;color:" + BRAND + ";\">"
            + SITE_NAME + "</td></tr>\n"
            + "<tr><td bgcolor=\"#ffffff\" style=\"background-color:#ffffff;border:1px solid " + BORDER
            + ";border-radius:12px;padding:32px 28px;font-family:" + FONT + ";\">\n"
            + card
            + "</td></tr>\n"
            + "<tr><td align=\"center\" style=\"padding:20px 8px 0;font-family:" + FONT
            + ";font-size:13px;line-height:20px;color:" + MUTED + ";\">" + FOOTER + "</td></tr>\n"
            + "</table>\n"
            + "</td></tr>\n"
            + "</table>\n"
            + "</body>\n</html>\n";
    }

    /** Plain-text version of the same content, with button URLs written out. */
    public static String renderText(Content c) {
        StringBuilder text = new StringBuilder();
        text.append(SITE_NAME).append("\n\n");

        if (hasText(c.heading())) {
            text.append(c.heading().trim()).append("\n\n");
        }

        if (hasText(c.eventTitle())) {
            text.append(c.eventTitle().trim()).append("\n");
        }
        if (hasText(c.whenLine())) {
            text.append(c.whenLine().trim()).append("\n");
        }
        if (isUsable(c.calendar())) {
            text.append(textLink(c.calendar()));
        }
        if (hasText(c.eventTitle()) || hasText(c.whenLine()) || isUsable(c.calendar())) {
            text.append("\n");
        }

        if (hasText(c.intro())) {
            text.append(c.intro().trim()).append("\n\n");
        }

        boolean anyDetail = false;
        if (c.details() != null) {
            for (Detail detail : c.details()) {
                if (detail != null && hasText(detail.value())) {
                    if (hasText(detail.label())) {
                        text.append(detail.label().trim()).append(": ");
                    }
                    text.append(detail.value().trim()).append("\n");
                    anyDetail = true;
                }
            }
        }
        if (anyDetail) {
            text.append("\n");
        }

        if (isUsable(c.primary())) {
            text.append(textLink(c.primary()));
        }
        if (isUsable(c.secondary())) {
            text.append(textLink(c.secondary()));
        }
        if (isUsable(c.primary()) || isUsable(c.secondary())) {
            text.append("\n");
        }

        text.append("--\n").append(FOOTER).append("\n");
        return text.toString();
    }

    private static String detailTable(List<Detail> details) {
        StringBuilder rows = new StringBuilder();
        if (details != null) {
            for (Detail detail : details) {
                if (detail == null || !hasText(detail.value())) {
                    continue;
                }
                rows.append("<tr>")
                    .append("<td valign=\"top\" style=\"padding:6px 16px 6px 0;font-size:14px;line-height:20px;")
                    .append("white-space:nowrap;color:").append(MUTED).append(";\">")
                    .append(hasText(detail.label()) ? escape(detail.label()) : "&nbsp;").append("</td>")
                    // width:100% keeps the label column only as wide as its longest label
                    .append("<td valign=\"top\" width=\"100%\" style=\"padding:6px 0;font-size:14px;line-height:20px;color:")
                    .append(TEXT).append(";\">").append(escapeMultiline(detail.value())).append("</td>")
                    .append("</tr>\n");
            }
        }

        if (rows.length() == 0) {
            return "";
        }
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" "
            + "style=\"margin:20px 0 0;border-top:1px solid " + BORDER + ";padding-top:8px;\">\n"
            + rows + "</table>\n";
    }

    // The colour sits on the table cell (bgcolor) as well as the link, because
    // Outlook ignores padding and background on a bare <a>.
    private static String wideButton(Button button, boolean filled) {
        String background = filled ? BRAND : "#ffffff";
        String foreground = filled ? "#ffffff" : BRAND;
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" "
            + "style=\"margin:" + (filled ? "28px" : "12px") + " 0 0;\">\n"
            + "<tr><td align=\"center\" bgcolor=\"" + background + "\" style=\"background-color:" + background
            + ";border:2px solid " + BRAND + ";border-radius:8px;\">"
            + "<a href=\"" + escape(button.url().trim()) + "\" target=\"_blank\" rel=\"noopener noreferrer\" "
            + "style=\"display:block;padding:12px 20px;font-family:" + FONT
            + ";font-size:16px;line-height:24px;font-weight:700;text-decoration:none;color:" + foreground + ";\">"
            + escape(button.label()) + "</a></td></tr>\n"
            + "</table>\n";
    }

    private static String smallButton(Button button) {
        return "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:0;\">\n"
            + "<tr><td bgcolor=\"#ffffff\" style=\"background-color:#ffffff;border:1px solid " + BRAND
            + ";border-radius:6px;\">"
            + "<a href=\"" + escape(button.url().trim()) + "\" target=\"_blank\" rel=\"noopener noreferrer\" "
            + "style=\"display:inline-block;padding:6px 12px;font-family:" + FONT
            + ";font-size:13px;line-height:18px;font-weight:600;text-decoration:none;color:" + BRAND + ";\">"
            + escape(button.label()) + "</a></td></tr>\n"
            + "</table>\n";
    }

    private static String textLink(Button button) {
        return button.label().trim() + ": " + button.url().trim() + "\n";
    }

    // Only absolute http(s) links become buttons. This is what keeps a
    // "javascript:" or "data:" URL built from user input out of an href.
    private static boolean isUsable(Button button) {
        if (button == null || !hasText(button.label()) || !hasText(button.url())) {
            return false;
        }
        String url = button.url().trim();
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        return url.chars().noneMatch(ch -> Character.isWhitespace(ch) || Character.isISOControl(ch));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    // Escapes for both element content and double- or single-quoted attributes.
    static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    // Escape first, then turn the user's own line breaks into <br>.
    private static String escapeMultiline(String value) {
        return escape(value.trim()).replace("\r\n", "\n").replace("\r", "\n").replace("\n", "<br>");
    }
}
