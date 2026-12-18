package io.github.hutchkintoot.basex.core;

import org.basex.core.Context;
import org.basex.io.IOFile;
import org.basex.query.util.NSGlobal;
import org.basex.query.util.pkg.ModuleLoader;
import org.basex.util.Token;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The BaseX side of the tools: one database context (with the user's options and repository),
 * the namespaces BaseX predeclares, and lookup of modules installed in the repository.
 * Everything else in core that touches BaseX classes goes through here or {@link Validator}.
 */
public final class BaseXEnv implements AutoCloseable, ModuleIndex.Repo {

    private final Context ctx;
    private final Map<String, String> predeclared;
    private record Cached(long at, List<URI> files) {}
    private final Map<String, Cached> repoCache = new ConcurrentHashMap<>();
    /** Installing a package is rare: look again after this long. */
    private static final long REPO_TTL_MS = 30_000;

    public BaseXEnv() {
        this(new Context());
    }

    public BaseXEnv(Context ctx) {
        this.ctx = ctx;
        Map<String, String> ns = new LinkedHashMap<>();
        try {
            for (int i = 0; i < NSGlobal.NS.size(); i++) ns.put(Token.string(NSGlobal.NS.name(i)), Token.string(NSGlobal.NS.value(i)));
        } catch (RuntimeException | LinkageError e) {
            Compat.degraded("the list of predeclared namespaces", e);
        }
        this.predeclared = Collections.unmodifiableMap(ns);
    }

    public Context context() {
        return ctx;
    }

    /** Prefix → namespace URI for every prefix BaseX knows without a declaration (fn, xs, local, db, file, …). */
    public Map<String, String> predeclaredNamespaces() {
        return predeclared;
    }

    /** The files of the modules with this namespace URI in the BaseX repository: packages or plain module files. */
    @Override
    public List<URI> files(String moduleUri) {
        Cached c = repoCache.get(moduleUri);
        long now = System.currentTimeMillis();
        if (c != null && now - c.at < REPO_TTL_MS) return c.files;
        List<URI> out = new ArrayList<>();
        try {
            synchronized (ctx) {
                for (IOFile f : ModuleLoader.files(ctx, moduleUri)) out.add(Workspace.norm(Path.of(f.path()).toUri()));
            }
        } catch (RuntimeException e) {
            // an unreadable repository is the same as an empty one
        } catch (LinkageError e) {
            Compat.degraded("module lookup in the BaseX repository", e);
        }
        List<URI> files = List.copyOf(out);
        repoCache.put(moduleUri, new Cached(now, files));
        return files;
    }

    @Override
    public void close() {
        ctx.close();
    }
}
