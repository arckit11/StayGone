package io.proofofdeletion.runner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.probe.Probe;

/** What every store held at one moment: store, then user, then records. */
public record Snapshot(Map<String, Map<Integer, Set<String>>> stores) {

    public static Snapshot take(List<Probe> probes, Markers markers) {
        var stores = new LinkedHashMap<String, Map<Integer, Set<String>>>();
        probes.forEach(probe -> stores.put(probe.store(), probe.read(markers)));
        return new Snapshot(stores);
    }

    public boolean holds(String store, int user) {
        return stores.getOrDefault(store, Map.of()).containsKey(user);
    }

    public Set<String> records(String store, int user) {
        return stores.getOrDefault(store, Map.of()).getOrDefault(user, Set.of());
    }
}
