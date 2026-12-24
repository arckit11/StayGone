package io.proofofdeletion.runner;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Unique strings planted in every field of every fake user, so that a match in any store is exact. They depend
 * only on the seed, the user and the field.
 */
public class Markers {

    private static final Pattern MARKER = Pattern.compile("podm[0-9a-f]{20}");

    private final String seed;
    private final Map<String, Integer> owners = new ConcurrentHashMap<>();

    public Markers(long seed) {
        this.seed = Long.toString(seed);
    }

    /** @param run makes the markers of this run unlike those of any other with the same seed */
    public Markers(long seed, String run) {
        this.seed = seed + ":" + run;
    }

    /** Creates the marker for one field of one user, and remembers whose it is. */
    public String plant(int user, String field) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((seed + ":" + user + ":" + field).getBytes(StandardCharsets.UTF_8));
            String marker = "podm" + HexFormat.of().formatHex(digest, 0, 10);
            owners.put(marker, user);
            return marker;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The users whose markers appear anywhere in the text. */
    public Set<Integer> usersIn(String text) {
        var users = new TreeSet<Integer>();
        var matcher = MARKER.matcher(text);
        while (matcher.find()) {
            Integer owner = owners.get(matcher.group());
            if (owner != null) {
                users.add(owner);
            }
        }
        return users;
    }
}
