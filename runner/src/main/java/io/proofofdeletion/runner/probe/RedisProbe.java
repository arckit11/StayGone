package io.proofofdeletion.runner.probe;

import java.net.URI;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.Redact;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.params.ScanParams;

/** Every key and value in Redis. */
public class RedisProbe implements Probe {

    private final URI url;

    public RedisProbe(String host, int port) {
        this(URI.create("redis://" + host + ":" + port));
    }

    /** @param url redis://[user:password@]host:port[/database] */
    public RedisProbe(URI url) {
        this.url = url;
    }

    @Override
    public String store() {
        return "redis";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        try (var redis = new Jedis(url)) {
            var all = new ScanParams().count(500);
            String cursor = ScanParams.SCAN_POINTER_START;
            do {
                var page = redis.scan(cursor, all);
                for (String key : page.getResult()) {
                    String record = key + " " + value(redis, key);
                    Probe.file(found, markers, record, Probe.record("key " + Redact.ids(key), record));
                }
                cursor = page.getCursor();
            } while (!cursor.equals(ScanParams.SCAN_POINTER_START));
        }
        return found;
    }

    private static String value(Jedis redis, String key) {
        return switch (redis.type(key)) {
            case "string" -> String.valueOf(redis.get(key));
            case "hash" -> new java.util.TreeMap<>(redis.hgetAll(key)).toString();
            case "list" -> redis.lrange(key, 0, -1).toString();
            case "set" -> new java.util.TreeSet<>(redis.smembers(key)).toString();
            case "zset" -> redis.zrange(key, 0, -1).toString();
            case "none" -> "";   // expired between the scan and the read
            default -> throw new IllegalStateException("A Redis type this probe cannot read, at key " + key);
        };
    }
}
