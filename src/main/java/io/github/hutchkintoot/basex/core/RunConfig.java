package io.github.hutchkintoot.basex.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The project file {@code .basex-tools/config.json} (JSON with comments): an optional BaseX server
 * to run queries on, and named run scenarios. Paths in it are relative to the folder that holds
 * {@code .basex-tools/}.
 *
 * <pre>{@code
 * {
 *   "server": { "host": "localhost", "port": 1984, "user": "admin", "passwordEnv": "BASEX_PASSWORD" },
 *   "scenarios": [
 *     { "name": "report", "query": "queries/report.xq", "bind": { "limit": 10 },
 *       "context": "data/books.xml", "output": "out/report.xml" }
 *   ]
 * }
 * }</pre>
 */
public final class RunConfig {

    public static final String DIR = ".basex-tools";
    public static final String FILE = "config.json";

    /** A BaseX server. The password comes from passwordEnv, else password, else $BASEX_PASSWORD. */
    public record Server(String host, int port, String user, String password, String passwordEnv) {
        public String resolvePassword() {
            if (passwordEnv != null && System.getenv(passwordEnv) != null) return System.getenv(passwordEnv);
            if (password != null) return password;
            return System.getenv("BASEX_PASSWORD");
        }

        @Override
        public String toString() {
            return user + "@" + host + ":" + port;
        }
    }

    /** A named run: the query file, external variable values, context document and output file. */
    public record Scenario(String name, Path query, Map<String, Object> bind, Path context, Path output) {}

    public final Path base;
    public final Path file;
    public final Server server;
    public final List<Scenario> scenarios;

    private RunConfig(Path base, Path file, Server server, List<Scenario> scenarios) {
        this.base = base;
        this.file = file;
        this.server = server;
        this.scenarios = scenarios;
    }

    public static final class ConfigException extends Exception {
        public ConfigException(String message) {
            super(message);
        }
    }

    /** The configuration that applies to a file or folder: the nearest .basex-tools/config.json above it, or null. */
    public static RunConfig find(Path start) throws ConfigException {
        Path dir = Files.isDirectory(start) ? start : start.toAbsolutePath().getParent();
        for (Path d = dir == null ? null : dir.toAbsolutePath().normalize(); d != null; d = d.getParent()) {
            Path f = d.resolve(DIR).resolve(FILE);
            if (Files.isRegularFile(f)) return load(f);
        }
        return null;
    }

    public static RunConfig load(Path file) throws ConfigException {
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            throw new ConfigException(file + ": " + e.getMessage());
        }
        return parse(text, file.toAbsolutePath().normalize());
    }

    static RunConfig parse(String text, Path file) throws ConfigException {
        Path base = file.getParent().getParent();
        JsonObject root;
        try {
            JsonReader r = new JsonReader(new StringReader(withoutTrailingCommas(text)));
            r.setStrictness(Strictness.LENIENT);
            JsonElement e = JsonParser.parseReader(r);
            if (e.isJsonNull()) return new RunConfig(base, file, null, List.of());
            if (!e.isJsonObject()) throw new ConfigException(file + ": expected a JSON object");
            root = e.getAsJsonObject();
        } catch (RuntimeException e) {
            throw new ConfigException(file + ": " + e.getMessage());
        }
        Server server = null;
        if (root.has("server") && root.get("server").isJsonObject()) {
            JsonObject s = root.getAsJsonObject("server");
            server = new Server(str(s, "host", "localhost"), s.has("port") ? s.get("port").getAsInt() : 1984,
                    str(s, "user", "admin"), str(s, "password", null), str(s, "passwordEnv", null));
        }
        List<Scenario> scenarios = new ArrayList<>();
        if (root.has("scenarios") && root.get("scenarios").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("scenarios")) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                String name = str(o, "name", null);
                String query = str(o, "query", null);
                if (name == null || query == null) throw new ConfigException(file + ": every scenario needs a name and a query");
                Map<String, Object> bind = new LinkedHashMap<>();
                if (o.has("bind") && o.get("bind").isJsonObject()) {
                    for (var b : o.getAsJsonObject("bind").entrySet()) bind.put(b.getKey(), value(b.getValue()));
                }
                scenarios.add(new Scenario(name, base.resolve(query).normalize(), bind,
                        path(base, str(o, "context", null)), path(base, str(o, "output", null))));
            }
        }
        return new RunConfig(base, file, server, List.copyOf(scenarios));
    }

    /** Drops commas before a closing bracket or brace (allowed in JSONC), outside strings and comments. */
    static String withoutTrailingCommas(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c == '"') {
                int j = i + 1;
                while (j < n && text.charAt(j) != '"') j += text.charAt(j) == '\\' ? 2 : 1;
                out.append(text, i, Math.min(j + 1, n));
                i = j;
            } else if (c == '/' && i + 1 < n && (text.charAt(i + 1) == '/' || text.charAt(i + 1) == '*')) {
                int j = skipComment(text, i);
                out.append(text, i, j);
                i = j - 1;
            } else if (c == ',') {
                int j = i + 1;
                while (j < n) {
                    if (Character.isWhitespace(text.charAt(j))) j++;
                    else if (text.startsWith("//", j) || text.startsWith("/*", j)) j = skipComment(text, j);
                    else break;
                }
                if (j >= n || text.charAt(j) != '}' && text.charAt(j) != ']') out.append(c);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static int skipComment(String text, int i) {
        if (text.startsWith("//", i)) {
            int e = text.indexOf('\n', i);
            return e < 0 ? text.length() : e;
        }
        int e = text.indexOf("*/", i + 2);
        return e < 0 ? text.length() : e + 2;
    }

    /** JSON values as Java values BaseX converts: strings, integers (Long), decimals (Double), booleans. */
    private static Object value(JsonElement v) {
        if (v.isJsonPrimitive()) {
            var p = v.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isNumber()) {
                String s = p.getAsString();
                return s.matches("-?\\d+") ? (Object) Long.parseLong(s) : (Object) p.getAsDouble();
            }
            return p.getAsString();
        }
        return v.toString();
    }

    private static String str(JsonObject o, String key, String dflt) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : dflt;
    }

    private static Path path(Path base, String p) {
        return p == null ? null : base.resolve(p).normalize();
    }

    /** The first scenario that runs this query file, or the one with this name; null if none. */
    public Scenario scenario(Path query, String name) {
        for (Scenario s : scenarios) {
            if (name != null ? s.name().equals(name) : s.query().equals(query.toAbsolutePath().normalize())) return s;
        }
        return null;
    }
}
