package io.proofofdeletion.runner.connect;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * How to reach an app and its stores, read from a YAML file that stays on this machine. docs/connect.md describes
 * every key. A misspelt key is an error: ignoring it could mean a store quietly not being read.
 */
public record AppConfig(String name, App app, List<Store> stores, Restore restore, Watch watch, Path file) {

    public static final Set<String> STORE_TYPES = Set.of("postgres", "redis", "mongodb", "elasticsearch", "s3",
            "qdrant", "chroma", "kafka");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private static final YAMLMapper YAML = YAMLMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public record App(String url, String health, Auth auth, Map<String, String> headers, List<Call> create,
                      Call delete, Status status, Call write) {
    }

    public record Auth(String user, String password, String bearer) {
    }

    /** @param id for the first create call, where the new user's ID is in the reply, as a JSON pointer */
    public record Call(String method, String path, JsonNode body, String id) {
    }

    /** @param gone the response codes by which the app says there is no such user */
    public record Status(String method, String path, List<Integer> gone) {
    }

    /**
     * @param references for postgres, "table.column" holding a user's ID, whose rows carry no marker of their own
     * @param partial    true if not every user is expected in this store, as with a cache
     */
    public record Store(String type, String url, String user, String password, List<String> references,
                        Boolean partial) {

        public boolean notEveryUser() {
            return Boolean.TRUE.equals(partial);
        }
    }

    /** @param stop and start: commands run in the config file's directory, around the restore */
    public record Restore(String store, List<String> stop, List<String> start, String image) {
    }

    public record Watch(String keep, List<Find> find) {
    }

    /**
     * Where one store would hold a user, by one of the identifiers given to watch mode.
     *
     * @param by which identifier to look for there, such as id or email. It has no default: looking for an ID in a
     *           column of email addresses would find nothing and report everyone gone
     */
    public record Find(String store, String table, String column, String key, String collection, String field,
                       String index, String bucket, String prefix, String by) {

        /** Where to look, for a report: names of places, never an identifier. */
        public String place() {
            return switch (store) {
                case "postgres" -> "postgres " + table + "." + column;
                case "redis" -> "redis " + key;
                case "mongodb" -> "mongodb " + collection + "." + field;
                case "elasticsearch" -> "elasticsearch " + index + "." + field;
                case "s3" -> "s3 " + bucket + "/" + prefix;
                default -> store + " " + collection + "." + field;
            };
        }
    }

    private record Document(String name, App app, List<Store> stores, Restore restore, Watch watch) {
    }

    public static AppConfig load(Path file) {
        return load(file, System::getenv);
    }

    static AppConfig load(Path file, UnaryOperator<String> environment) {
        JsonNode tree;
        try {
            tree = YAML.readTree(Files.readString(file));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        var document = YAML.treeToValue(substitute(tree, environment), Document.class);
        var config = new AppConfig(document.name(), document.app(), document.stores(), document.restore(),
                document.watch(), file.toAbsolutePath());
        config.check();
        return config;
    }

    /** Passwords belong in the environment, not in the file: "${NAME}" is replaced by the variable's value. */
    private static JsonNode substitute(JsonNode node, UnaryOperator<String> environment) {
        if (node.isString()) {
            var text = VARIABLE.matcher(node.asString()).replaceAll(match -> {
                String value = environment.apply(match.group(1));
                if (value == null) {
                    throw new IllegalArgumentException("The environment variable " + match.group(1) + " is not set");
                }
                return java.util.regex.Matcher.quoteReplacement(value);
            });
            return StringNode.valueOf(text);
        }
        if (node instanceof ObjectNode object) {
            var copy = object.objectNode();
            object.properties().forEach(entry -> copy.set(entry.getKey(), substitute(entry.getValue(), environment)));
            return copy;
        }
        if (node instanceof ArrayNode array) {
            var copy = array.arrayNode();
            array.forEach(item -> copy.add(substitute(item, environment)));
            return copy;
        }
        return node;
    }

    private void check() {
        require(name != null && name.matches("[A-Za-z0-9_-]{1,40}"), "name: letters, digits, - and _ only");
        require(app != null && app.url() != null, "app.url is missing");
        require(app.create() != null && !app.create().isEmpty(), "app.create needs at least one call");
        require(app.create().getFirst().id() != null, "the first app.create call needs id, the pointer to the new ID");
        require(app.delete() != null, "app.delete is missing");
        require(app.status() == null || app.status().path() != null && app.status().gone() != null
                && !app.status().gone().isEmpty(), "app.status needs path, and gone: the codes that mean no such user");
        require(stores != null && !stores.isEmpty(), "stores is empty, so nothing would be read");
        for (var store : stores) {
            require(STORE_TYPES.contains(store.type()), "unknown store type " + store.type() + "; known: "
                    + STORE_TYPES);
            require(store.url() != null, "store " + store.type() + " has no url");
            for (String reference : store.references() == null ? List.<String>of() : store.references()) {
                require(store.type().equals("postgres") && reference.matches("[A-Za-z0-9_.]+\\.[A-Za-z0-9_]+"),
                        "references are postgres only, written table.column: " + reference);
            }
        }
        require(stores.stream().map(Store::type).distinct().count() == stores.size(),
                "only one store of each type is supported");
        require(restore == null || store(restore.store()) != null && restore.store().equals("postgres"),
                "restore.store must be the postgres store");
        if (watch != null) {
            require(watch.find() != null && !watch.find().isEmpty(), "watch.find is empty");
            watch.find().forEach(this::checkFind);
            keepFor();
        }
    }

    private void checkFind(Find find) {
        require(store(find.store()) != null, "watch.find names a store that is not listed: " + find.store());
        require(find.by() != null, "watch.find for " + find.store() + " needs by: the identifier to look for there");
        boolean complete = switch (find.store()) {
            case "postgres" -> plain(find.table()) && plain(find.column());
            case "redis" -> find.key() != null && find.key().contains("{" + find.by() + "}");
            case "mongodb" -> find.collection() != null && find.collection().contains(".") && find.field() != null;
            case "elasticsearch" -> plain(find.index()) && find.field() != null;
            case "s3" -> find.bucket() != null && find.prefix() != null
                    && find.prefix().contains("{" + find.by() + "}");
            case "qdrant", "chroma" -> plain(find.collection()) && find.field() != null;
            default -> false;   // a log keeps what was written to it until retention ends, so there is nothing to watch
        };
        require(complete, "watch.find for " + find.store() + " is incomplete (see docs/connect.md)");
    }

    private static boolean plain(String name) {
        return name != null && name.matches("[A-Za-z0-9_.-]+");
    }

    private void require(boolean holds, String why) {
        if (!holds) {
            throw new IllegalArgumentException((file == null ? "" : file.getFileName() + ": ") + why);
        }
    }

    public Store store(String type) {
        return stores.stream().filter(store -> store.type().equals(type)).findFirst().orElse(null);
    }

    /** How long an erased user stays on the watch list: "30d" or "12h", 30 days if not said. */
    public Duration keepFor() {
        String keep = watch == null || watch.keep() == null ? "30d" : watch.keep();
        require(keep.matches("[0-9]{1,4}[dh]"), "watch.keep is a number of days or hours, such as 30d");
        long amount = Long.parseLong(keep.substring(0, keep.length() - 1));
        return keep.endsWith("d") ? Duration.ofDays(amount) : Duration.ofHours(amount);
    }
}
