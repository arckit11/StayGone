package io.proofofdeletion.runner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.probe.ChromaProbe;
import io.proofofdeletion.runner.probe.ElasticsearchProbe;
import io.proofofdeletion.runner.probe.KafkaProbe;
import io.proofofdeletion.runner.probe.MongoProbe;
import io.proofofdeletion.runner.probe.PostgresProbe;
import io.proofofdeletion.runner.probe.Probe;
import io.proofofdeletion.runner.probe.QdrantProbe;
import io.proofofdeletion.runner.probe.RedisProbe;
import io.proofofdeletion.runner.probe.S3Probe;
import io.proofofdeletion.runner.probe.SealedEvents;

/** One probe for each place the stack under test can hold a user's data. */
final class Probes {

    private Probes() {
    }

    /** @param broken a store whose probe is to find nothing, to show that a blind probe cannot produce a pass */
    static List<Probe> of(Settings settings, String broken) {
        var probes = new ArrayList<Probe>();
        var sealed = new SealedEvents(settings.guardDbUrl(), settings.dbUser(), settings.dbPassword(),
                settings.masterKey());
        probes.add(PostgresProbe.records(settings.appDbUrl(), settings.dbUser(), settings.dbPassword(), sealed));
        probes.add(PostgresProbe.everything("guard-db", settings.guardDbUrl(), settings.dbUser(),
                settings.dbPassword(), sealed));
        probes.add(PostgresProbe.deadLetters(settings.appDbUrl(), settings.dbUser(), settings.dbPassword(), sealed));
        probes.add(new RedisProbe(settings.redisHost(), settings.redisPort()));
        probes.add(new QdrantProbe(settings.qdrantUrl()));
        probes.add(new KafkaProbe(settings.kafka(), sealed));
        if (settings.uses("pgvector")) {
            probes.add(PostgresProbe.pgVector(settings.appDbUrl(), settings.dbUser(), settings.dbPassword(), sealed));
        }
        if (settings.uses("mongodb")) {
            probes.add(new MongoProbe(settings.mongoUrl()));
        }
        if (settings.uses("elasticsearch")) {
            probes.add(new ElasticsearchProbe(settings.elasticsearchUrl()));
        }
        if (settings.uses("s3")) {
            probes.add(new S3Probe(settings.s3Url()));
        }
        if (settings.uses("chroma")) {
            probes.add(new ChromaProbe(settings.chromaUrl()));
        }
        if (broken != null && probes.stream().noneMatch(probe -> probe.store().equals(broken))) {
            throw new IllegalArgumentException("No probe for " + broken);
        }
        return probes.stream().map(probe -> probe.store().equals(broken) ? blind(broken) : probe).toList();
    }

    private static Probe blind(String store) {
        return new Probe() {
            @Override
            public String store() {
                return store;
            }

            @Override
            public Map<Integer, Set<String>> read(Markers markers) {
                return Probe.empty();
            }
        };
    }
}
