package io.proofofdeletion.runner.probe;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import io.proofofdeletion.runner.Markers;

/** Reads one store directly, with the runner's own client. */
public interface Probe {

    String store();

    /** Separates a record's location, which may be reported, from its content, which may not. */
    char CONTENT = '\0';

    static String record(String location, String content) {
        return location + CONTENT + content;
    }

    /** Every record holding a planted marker, by the user it belongs to. */
    Map<Integer, Set<String>> read(Markers markers);

    /** Files one record under each user whose marker is in the searched text. */
    static void file(Map<Integer, Set<String>> found, Markers markers, String searched, String record) {
        for (int user : markers.usersIn(searched)) {
            found.computeIfAbsent(user, key -> new TreeSet<>()).add(record);
        }
    }

    static Map<Integer, Set<String>> empty() {
        return new HashMap<>();
    }
}
