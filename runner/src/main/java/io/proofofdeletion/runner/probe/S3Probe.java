package io.proofofdeletion.runner.probe;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.ObjectStorage;
import io.proofofdeletion.runner.Parallel;
import io.proofofdeletion.runner.Redact;

/**
 * Every version of every object in every bucket. Old versions count: in a versioned bucket a plain delete only adds
 * a marker, and the data can still be read.
 */
public class S3Probe implements Probe {

    private final String url;

    public S3Probe(String url) {
        this.url = url;
    }

    @Override
    public String store() {
        return "s3";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var records = new ConcurrentHashMap<String, String>();
        try (var s3 = ObjectStorage.open(url)) {
            var versions = new ArrayList<ObjectStorage.Version>();
            for (String bucket : s3.buckets()) {
                versions.addAll(s3.versions(bucket));
            }
            Parallel.forEach(versions, 16, version -> {
                byte[] body = s3.read(version).orElse(null);
                if (body == null) {
                    return;   // deleted between being listed and being read
                }
                String content = version.key() + " " + new String(body, StandardCharsets.UTF_8);
                String location = "bucket " + version.bucket() + ", object " + Redact.ids(version.key());
                records.put(Probe.record(location, content), content);
            });
        }
        var found = Probe.empty();
        records.forEach((record, content) -> Probe.file(found, markers, content, record));
        return found;
    }
}
