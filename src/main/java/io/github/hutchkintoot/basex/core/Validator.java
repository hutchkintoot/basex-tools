package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;
import org.basex.core.jobs.JobException;
import org.basex.io.IOContent;
import org.basex.query.QueryContext;
import org.basex.query.QueryException;
import org.basex.query.QueryRTException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks XQuery modules with BaseX: a main module is parsed and compiled, a library module parsed.
 * Unsaved editor buffers of imported modules are used instead of the files on disk. BaseX stops at
 * the first error, so there is at most one problem per check.
 */
public final class Validator implements AutoCloseable {

    public enum Severity { ERROR, WARNING, INFO }

    /** [start, end) offsets into the module text. */
    public record Problem(URI uri, int start, int end, Severity severity, String code, String message) {}

    private final Workspace ws;
    private final BaseXEnv env;
    /** Whether close() closes the environment: only when this validator created it. */
    private final boolean ownsEnv;
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "basex-tools-watchdog");
        t.setDaemon(true);
        return t;
    });
    /** Whether main modules are compiled too (finds type errors, but pre-evaluates constant expressions). */
    private volatile boolean compile = true;
    /** Compilation that takes longer is stopped; then only the parse result counts. */
    private volatile int compileTimeoutMs = 5000;

    /** A validator with its own BaseX environment, closed with it. */
    public Validator(Workspace ws) {
        this(ws, new BaseXEnv(), true);
    }

    /** A validator that shares an environment; closing the validator leaves it open. */
    public Validator(Workspace ws, BaseXEnv env) {
        this(ws, env, false);
    }

    private Validator(Workspace ws, BaseXEnv env, boolean ownsEnv) {
        this.ws = ws;
        this.env = env;
        this.ownsEnv = ownsEnv;
    }

    public void setCompile(boolean compile) {
        this.compile = compile;
    }

    public void setCompileTimeoutMs(int ms) {
        this.compileTimeoutMs = ms;
    }

    @Override
    public void close() {
        watchdog.shutdownNow();
        if (ownsEnv) env.close();
    }

    /** The problems of one module; an empty list when BaseX accepts it. */
    public synchronized List<Problem> validate(URI uri) {
        uri = Workspace.norm(uri);
        Workspace.Module m = ws.module(uri);
        if (m == null) return List.of();
        String path = filePath(uri);
        try (QueryContext qc = new QueryContext(env.context())) {
            qc.modules.resolver = (loc, nsUri, base) -> openBuffer(loc, base == null ? null : org.basex.util.Token.string(base.string()), m.uri);
            if (m.xq.isLibrary()) {
                qc.parseLibrary(m.text, path, null);
            } else {
                qc.parseMain(m.text, path, null);
                if (compile) {
                    ScheduledFuture<?> stop = watchdog.schedule(qc::timeout, compileTimeoutMs, TimeUnit.MILLISECONDS);
                    try {
                        qc.compile();
                    } finally {
                        stop.cancel(false);
                    }
                }
            }
            return List.of();
        } catch (QueryException e) {
            return List.of(problem(m, e));
        } catch (QueryRTException e) {
            return List.of(problem(m, e.getCause()));
        } catch (JobException e) {
            return List.of(); // compilation stopped by the watchdog
        } catch (RuntimeException | StackOverflowError e) {
            return List.of(new Problem(uri, 0, 0, Severity.ERROR, null, "internal error while checking with BaseX: " + e));
        }
    }

    /**
     * The local variable links of a module, from BaseX's parser; null when the module (or a module
     * it imports) does not parse. Cached per module text when it parses (a failure may come from an
     * imported module, and be gone once that is fixed).
     */
    public synchronized VarLinks varLinks(Workspace.Module m) {
        if (m.varLinks != null) return m.varLinks;
        String path = filePath(m.uri);
        VarLinks links = null;
        try (QueryContext qc = new QueryContext(env.context())) {
            qc.modules.resolver = (loc, nsUri, base) -> openBuffer(loc, base == null ? null : org.basex.util.Token.string(base.string()), m.uri);
            org.basex.query.scope.AModule parsed = m.xq.isLibrary() ? qc.parseLibrary(m.text, path, null) : qc.parseMain(m.text, path, null);
            try {
                links = VarLinks.collect(m, qc, parsed, path);
            } catch (LinkageError e) {
                Compat.degraded("exact local variable resolution", e); // callers use the token-based scopes
            }
        } catch (QueryException | RuntimeException | StackOverflowError e) {
            // not parseable: callers fall back to the token-based scopes
        }
        m.varLinks = links;
        return links;
    }

    /** An open buffer for a module location, for BaseX to read instead of the file; null for the default. */
    private IOContent openBuffer(String location, String base, URI fallbackBase) {
        URI baseUri;
        try {
            baseUri = base == null || base.isEmpty() ? fallbackBase : new URI(base);
        } catch (Exception e) {
            baseUri = fallbackBase;
        }
        URI target = Workspace.resolve(baseUri, location);
        if (target == null) return null;
        String text = ws.openText(target);
        if (text == null) return null;
        return new IOContent(text.getBytes(StandardCharsets.UTF_8), filePath(target));
    }

    static String filePath(URI uri) {
        try {
            return Path.of(uri).toString();
        } catch (RuntimeException e) {
            return uri.toString();
        }
    }

    static URI toUri(String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            if (path.matches("(?i)(file|https?):.*")) return Workspace.norm(new URI(path));
            return Workspace.norm(Path.of(path).toUri());
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ locating errors

    Problem problem(Workspace.Module m, QueryException e) {
        String code = e.qname() == null ? null : org.basex.util.Token.string(e.qname().local());
        String msg = clean(e.getLocalizedMessage());
        URI where = toUri(e.path());
        if (where != null && !where.equals(m.uri)) {
            // the error is in an imported module: report it on the import
            Range r = importRange(m, where);
            String rel = relative(m.uri, where);
            return new Problem(m.uri, r.start, r.end, Severity.ERROR, code,
                    "In imported module " + rel + (e.line() > 0 ? ":" + e.line() + ":" + e.column() : "") + ": " + msg);
        }
        if (e.line() <= 0) return new Problem(m.uri, 0, 0, Severity.ERROR, code, msg);
        int offset = m.lines.offsetOfCodePointColumn(e.line() - 1, Math.max(0, e.column() - 1));
        Range r = locate(m, offset, e.getLocalizedMessage());
        return new Problem(m.uri, r.start, r.end, Severity.ERROR, code, msg);
    }

    record Range(int start, int end) {}

    private static final Pattern VAR = Pattern.compile("\\$((?:Q\\{[^}]*\\})?[\\p{L}_][\\w.\\-]*(?::[\\p{L}_][\\w.\\-]*)?)");
    private static final Pattern QNAME = Pattern.compile("(?<![\\w$.-])((?:Q\\{[^}]*\\})?[\\p{L}_][\\w.\\-]*:[\\p{L}_][\\w.\\-]*|Q\\{[^}]*\\}[\\p{L}_][\\w.\\-]*)");
    private static final Pattern QUOTED = Pattern.compile("[\"'‘“]([^\"'’”]+)[\"'’”]");
    private static final Pattern TAG = Pattern.compile("</?([\\p{L}_][\\w.\\-:]*)");

    /**
     * BaseX gives one position per error: where a name starts, just after it, or where parsing stopped.
     * The range shown is the token named in the message (a variable, function, prefix or string)
     * nearest that position on the same line, else the token at the position, else the one before it.
     */
    static Range locate(Workspace.Module m, int offset, String message) {
        List<Token> code = m.xq.code;
        int line = m.lines.line(offset);
        Set<String> names = namesIn(message);
        Token best = null;
        int bestDist = Integer.MAX_VALUE;
        if (!names.isEmpty()) {
            for (Token t : code) {
                if (m.lines.line(t.start()) != line) continue;
                if (!matches(t, names)) continue;
                int dist = t.start() <= offset ? offset - t.start() : 2 * (t.start() - offset);
                if (dist < bestDist) {
                    best = t;
                    bestDist = dist;
                }
            }
        }
        if (best != null) return new Range(best.start(), best.end());
        Token before = null;
        for (Token t : code) {
            if (t.start() <= offset && offset < t.end()) return new Range(t.start(), t.end());
            if (t.end() <= offset) before = t;
            if (t.start() > offset) {
                if (before == null || m.lines.line(before.start()) != line && m.lines.line(t.start()) == line) return new Range(t.start(), t.end());
                break;
            }
        }
        if (before != null) return new Range(before.start(), before.end());
        return new Range(offset, offset);
    }

    static Set<String> namesIn(String message) {
        Set<String> raw = namesInRaw(message);
        Set<String> out = new LinkedHashSet<>();
        // names at the end of a sentence: "Unknown function: xs:foo."
        for (String n : raw) out.add(n.length() > 1 && n.endsWith(".") ? n.replaceAll("\\.+$", "") : n);
        return out;
    }

    private static Set<String> namesInRaw(String message) {
        Set<String> out = new LinkedHashSet<>();
        if (message == null) return out;
        Matcher v = VAR.matcher(message);
        while (v.find()) out.add("$" + v.group(1));
        String noVars = VAR.matcher(message).replaceAll(" ");
        Matcher q = QNAME.matcher(noVars);
        while (q.find()) out.add(q.group(1));
        Matcher s = QUOTED.matcher(message);
        while (s.find()) out.add(s.group(1));
        Matcher t = TAG.matcher(message);
        while (t.find()) out.add(t.group(1));
        Matcher prefix = Pattern.compile("[Pp]refix[^:]*:\\s*([\\p{L}_][\\w.\\-]*)").matcher(message);
        while (prefix.find()) out.add(prefix.group(1).replaceAll("\\.+$", "") + ":");
        return out;
    }

    private static boolean matches(Token t, Set<String> names) {
        String text = t.kind() == Kind.STRING ? t.value() : t.text();
        for (String n : names) {
            if (text.equals(n)) return true;
            if (t.kind() == Kind.NAME || t.kind() == Kind.XML_TAG) {
                if (n.endsWith(":") && text.startsWith(n)) return true;
                // fn:count in the message, count in the source
                if (n.startsWith("fn:") && text.equals(n.substring(3))) return true;
            }
        }
        return false;
    }

    /** The location literal of the import through which the module reaches target, or the first import. */
    private Range importRange(Workspace.Module m, URI target) {
        Workspace.Link via = null;
        for (Workspace.Link l : m.links) {
            if (l.target().equals(target)) {
                via = l;
                break;
            }
        }
        if (via == null) {
            for (Workspace.Link l : m.links) {
                if (ws.closure(l.target()).stream().anyMatch(x -> x.uri.equals(target))) {
                    via = l;
                    break;
                }
            }
        }
        if (via != null) return new Range(via.location().start(), via.location().end());
        if (!m.xq.imports.isEmpty()) {
            XqModule.Import imp = m.xq.imports.get(0);
            return new Range(imp.start(), imp.end());
        }
        return new Range(0, 0);
    }

    private static String relative(URI from, URI to) {
        try {
            Path a = Path.of(from).getParent();
            return a.relativize(Path.of(to)).toString();
        } catch (RuntimeException e) {
            return to.toString();
        }
    }

    static String clean(String m) {
        if (m == null) return "";
        return m.replaceAll("\\s+", " ").trim();
    }
}
