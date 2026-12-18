package io.github.hutchkintoot.basex.core;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The XQuery modules of a project: open editor buffers take precedence over files on disk.
 * Knows the {@code import module … at} graph in both directions.
 */
public final class Workspace {

    /** File extensions treated as XQuery. */
    public static final Set<String> EXTENSIONS = Set.of("xq", "xqm", "xql", "xqy", "xquery", "xqws");

    /** An {@code at} location of an import, resolved against the importing module. */
    public record Link(XqModule.Import imp, XqModule.Literal location, URI target) {}

    public static final class Module {
        public final URI uri;
        public final String text;
        public final XqModule xq;
        public final LineIndex lines;
        public final List<Link> links = new ArrayList<>();
        /** Cached by Validator.varLinks once the module parses. */
        volatile VarLinks varLinks;

        Module(URI uri, String text) {
            this.uri = uri;
            this.text = text;
            this.xq = XqModule.parse(text);
            this.lines = new LineIndex(text);
            for (XqModule.Import imp : xq.imports) {
                if (imp.schema()) continue;
                for (XqModule.Literal loc : imp.locations()) {
                    URI target = resolve(uri, loc.value());
                    if (target != null) links.add(new Link(imp, loc, target));
                }
            }
        }

        public Path path() {
            try {
                return Path.of(uri);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    /** A location relative to a module URI, or null if it is not a URI or path. */
    public static URI resolve(URI base, String location) {
        String loc = location.trim();
        if (loc.isEmpty()) return null;
        try {
            URI u = new URI(null, null, loc.replace('\\', '/'), null);
            if (loc.matches("(?i)[a-z][a-z0-9+.-]+:.*") && !loc.matches("(?i)[a-z]:[\\\\/].*")) u = new URI(loc);
            else if (loc.matches("(?i)[a-z]:[\\\\/].*")) return norm(Path.of(loc).toUri());
            return norm(base.resolve(u));
        } catch (Exception e) {
            return null;
        }
    }

    private record Cached(long mtime, Module module) {}

    private final Map<URI, String> open = new ConcurrentHashMap<>();
    private final Map<URI, Module> openModules = new ConcurrentHashMap<>();
    private final Map<URI, Cached> disk = new ConcurrentHashMap<>();
    private final List<Path> roots = new ArrayList<>();
    private volatile List<URI> scanned;
    private volatile long scannedAt;
    private static final long RESCAN_MS = 10_000;

    public void addRoot(Path root) {
        roots.add(root);
        scanned = null;
    }

    public void setOpen(URI uri, String text) {
        uri = norm(uri);
        open.put(uri, text);
        openModules.remove(uri);
    }

    public void close(URI uri) {
        uri = norm(uri);
        open.remove(uri);
        openModules.remove(uri);
    }

    /** The editor buffer's text, or null when the document is not open. */
    public String openText(URI uri) {
        return open.get(norm(uri));
    }

    /** Whether the file belongs to the project: open in the editor, or under a workspace root. */
    public boolean contains(URI uri) {
        uri = norm(uri);
        if (open.containsKey(uri)) return true;
        try {
            Path p = Path.of(uri);
            for (Path root : roots) if (p.startsWith(root.toAbsolutePath().normalize())) return true;
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    public Set<URI> openUris() {
        return Set.copyOf(open.keySet());
    }

    /** Called when files change on disk (created or deleted files change the scan). */
    public void invalidate(URI uri, boolean structural) {
        disk.remove(norm(uri));
        if (structural) scanned = null;
    }

    public static URI norm(URI uri) {
        if ("file".equals(uri.getScheme())) {
            try {
                return Path.of(uri).toAbsolutePath().normalize().toUri();
            } catch (RuntimeException ignored) {
            }
        }
        return uri.normalize();
    }

    public static boolean isXQuery(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot >= 0 && EXTENSIONS.contains(fileName.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** The module for a URI, or null when it cannot be read. */
    public Module module(URI uri) {
        uri = norm(uri);
        String text = open.get(uri);
        if (text != null) {
            Module m = openModules.get(uri);
            if (m == null || !m.text.equals(text)) {
                m = new Module(uri, text);
                openModules.put(uri, m);
            }
            return m;
        }
        if (!"file".equals(uri.getScheme())) return null;
        try {
            Path p = Path.of(uri);
            long mtime = Files.getLastModifiedTime(p).toMillis();
            Cached c = disk.get(uri);
            if (c != null && c.mtime == mtime) return c.module;
            Module m = new Module(uri, Files.readString(p));
            disk.put(uri, new Cached(mtime, m));
            return m;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** All XQuery files under the workspace roots, plus open documents. */
    public List<URI> files() {
        List<URI> s = scanned;
        if (s == null || System.currentTimeMillis() - scannedAt > RESCAN_MS) {
            Set<URI> found = new LinkedHashSet<>();
            for (Path root : roots) scan(root, found);
            s = new ArrayList<>(found);
            s.sort(null); // the file system's order varies: keep results stable
            scanned = s;
            scannedAt = System.currentTimeMillis();
        }
        Set<URI> all = new LinkedHashSet<>(s);
        all.addAll(open.keySet());
        return new ArrayList<>(all);
    }

    private static final Set<String> SKIP_DIRS = Set.of(".git", "node_modules", "target", "build", ".idea", ".zed", ".vscode", "out", "dist");

    private static void scan(Path root, Set<URI> found) {
        if (!Files.isDirectory(root)) return;
        try {
            Files.walkFileTree(root, Set.of(), 12, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return !dir.equals(root) && SKIP_DIRS.contains(dir.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isXQuery(file.getFileName().toString())) found.add(norm(file.toUri()));
                    return found.size() > 5000 ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }

    /** Modules that import the given one directly with an {@code at} location. */
    public List<URI> importers(URI uri) {
        uri = norm(uri);
        List<URI> out = new ArrayList<>();
        for (URI f : files()) {
            Module m = module(f);
            if (m == null) continue;
            for (Link l : m.links) {
                if (l.target.equals(uri)) {
                    out.add(m.uri);
                    break;
                }
            }
        }
        return out;
    }

    /** Modules that import the given one, directly or through other modules. */
    public Set<URI> importersTransitive(URI uri) {
        Set<URI> seen = new LinkedHashSet<>();
        List<URI> todo = new ArrayList<>(List.of(norm(uri)));
        while (!todo.isEmpty()) {
            URI u = todo.remove(todo.size() - 1);
            for (URI imp : importers(u)) if (seen.add(imp)) todo.add(imp);
        }
        seen.remove(norm(uri));
        return seen;
    }

    /** The module and everything it imports with {@code at} locations, transitively. */
    public List<Module> closure(URI uri) {
        List<Module> out = new ArrayList<>();
        collect(norm(uri), new LinkedHashSet<>(), out);
        return out;
    }

    private void collect(URI uri, Set<URI> seen, List<Module> out) {
        if (!seen.add(uri)) return;
        Module m = module(uri);
        if (m == null) return;
        out.add(m);
        for (Link l : m.links) collect(l.target, seen, out);
    }
}
