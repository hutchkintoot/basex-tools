package io.github.hutchkintoot.basex.core;

import org.basex.api.client.ClientQuery;
import org.basex.api.client.ClientSession;
import org.basex.core.Context;
import org.basex.core.cmd.XQuery;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Database names and resource paths for completion. They come from the BaseX server of the
 * project's configuration if it has one, else from the local databases (read only). Answers are
 * cached briefly, and a source that fails is left alone for a while, so typing never waits on a
 * server that is down.
 */
public final class Databases {

    /** One entry of a database folder: a sub-folder (name ends with '/') or a resource. */
    public record Entry(String name, boolean dir) {}

    private static final long TTL_MS = 10_000, FAILURE_PAUSE_MS = 30_000;

    private static final String LIST = "string-join(db:list(), char('\\n'))";
    private static final String DIR = """
            declare variable $db external; declare variable $path external;
            string-join(db:dir($db, $path) ! (if (local-name() = 'dir') then string() || '/' else string()), char('\\n'))""";

    private record Cached(long at, List<String> lines) {}

    private final Context local;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, Long> failedAt = new ConcurrentHashMap<>();

    /** @param local the context for local databases */
    public Databases(Context local) {
        this.local = local;
    }

    /** The database names; server null means the local databases. */
    public List<String> names(RunConfig.Server server) {
        return query(server, LIST, null, null);
    }

    /** The entries of a folder (path "" for the root, else ending in '/') of a database. */
    public List<Entry> dir(RunConfig.Server server, String db, String path) {
        List<Entry> out = new ArrayList<>();
        for (String s : query(server, DIR, db, path)) out.add(new Entry(s, s.endsWith("/")));
        return out;
    }

    private List<String> query(RunConfig.Server server, String q, String db, String path) {
        String source = server == null ? "local" : server.toString();
        String key = source + "\u0000" + q.length() + "\u0000" + db + "\u0000" + path;
        long now = System.currentTimeMillis();
        Cached c = cache.get(key);
        if (c != null && now - c.at < TTL_MS) return c.lines;
        Long failed = failedAt.get(source);
        if (failed != null && now - failed < FAILURE_PAUSE_MS) return List.of();
        String result;
        try {
            result = server == null ? runLocal(q, db, path) : runRemote(server, q, db, path);
        } catch (Exception e) {
            // a missing database is an ordinary answer; a server that is down is paused
            if (server != null && !(e instanceof org.basex.core.BaseXException)) failedAt.put(source, now);
            result = "";
        } catch (LinkageError e) {
            Compat.degraded("database completion", e);
            return List.of();
        }
        List<String> lines = result.isEmpty() ? List.of() : List.of(result.split("\n"));
        cache.put(key, new Cached(now, lines));
        return lines;
    }

    private String runLocal(String q, String db, String path) throws Exception {
        XQuery cmd = new XQuery(q);
        if (db != null) cmd.bind("db", db).bind("path", path);
        synchronized (local) {
            return cmd.execute(local);
        }
    }

    private static String runRemote(RunConfig.Server s, String q, String db, String path) throws Exception {
        String pw = s.resolvePassword();
        if (pw == null) throw new java.io.IOException("no password");
        try (ClientSession session = new ClientSession(s.host(), s.port(), s.user(), pw); ClientQuery cq = session.query(q)) {
            if (db != null) {
                cq.bind("db", db, "");
                cq.bind("path", path, "");
            }
            return cq.execute();
        }
    }
}
