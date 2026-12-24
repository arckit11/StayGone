package io.proofofdeletion.runner;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** Hashes IDs and removes values from anything that leaves the customer's network. */
public final class Redact {

    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s\"',()]+@[^@\\s\"',()]+");
    private static final Pattern MARKER = Pattern.compile("podm[0-9a-f]{20}");
    private static final int LONGEST = 500;

    private Redact() {
    }

    public static String hash(String id) {
        try {
            return "#" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(id.getBytes(StandardCharsets.UTF_8)), 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String ids(String text) {
        return ID.matcher(text).replaceAll(match -> hash(match.group()));
    }

    public static String clean(String text) {
        String cleaned = MARKER.matcher(ids(EMAIL.matcher(text).replaceAll("‹email›"))).replaceAll("‹value›");
        return cleaned.length() <= LONGEST ? cleaned : cleaned.substring(0, LONGEST) + "…";
    }
}
