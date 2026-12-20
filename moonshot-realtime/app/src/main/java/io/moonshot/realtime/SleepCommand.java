package io.moonshot.realtime;

import java.util.Locale;
import java.util.regex.Pattern;

final class SleepCommand {
    private static final String ONE = "(?:(?:hey|okay|ok|alexa|moonshot|please|thanks|thank you|now|just|can you|could you) )*"
            + "(?:go (?:back )?(?:to |too |2 )?sleep|end (?:the |this )?call|stop (?:the |this )?conversation|गो टू स्लीप)"
            + "(?: (?:now|please|alexa|moonshot|thanks|thank you))*+";
    private static final Pattern COMMAND = Pattern.compile(ONE + "(?: " + ONE + ")*");

    static boolean matches(String text) {
        String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{M}\\p{N}]+", " ").trim();
        return normalized.length() <= 160 && COMMAND.matcher(normalized).matches();
    }

    // Each transport can deliver the same turn. Never concatenate across transports.
    private String joined = "", spaced = "";
    private long last;
    boolean append(String part, long now) {
        if (now - last > 1800) clear();
        last = now;
        if (joined.length() > 256 || part.length() > 256) {
            joined = "x".repeat(257);
            spaced = "";
            return false;
        }
        joined += part;
        spaced += " " + part;
        return matches(joined) || matches(spaced);
    }
    void clear() { joined = spaced = ""; }
}
