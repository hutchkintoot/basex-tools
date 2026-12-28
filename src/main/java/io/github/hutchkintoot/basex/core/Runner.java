package io.github.hutchkintoot.basex.core;

import org.basex.BaseXServer;
import org.basex.api.client.ClientQuery;
import org.basex.api.client.ClientSession;
import org.basex.core.BaseXException;
import org.basex.core.Context;
import org.basex.core.StaticOptions;
import org.basex.core.cmd.XQuery;
import org.basex.data.Data;
import org.basex.io.IO;
import org.basex.io.serial.Serializer;
import org.basex.query.QueryException;
import org.basex.query.QueryProcessor;
import org.basex.query.iter.Iter;
import org.basex.query.value.item.Item;
import org.basex.query.value.node.DBNode;
import org.basex.util.Atts;
import org.basex.util.Token;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs a query file: on the BaseX server of the project's configuration if there is one, else in
 * this process with the user's BaseX options and databases. Errors are reported as
 * {@code file:line:column: error [CODE] message}, which editors turn into links.
 */
public final class Runner {

    /**
     * What to run. bind values are Strings, Longs, Doubles or Booleans. text, if not null, is the
     * query itself; query is then only its path (base URI, error locations) and need not exist.
     */
    public record Request(Path query, String text, Map<String, Object> bind, Path context, Path output) {
        public Request {
            query = query.toAbsolutePath().normalize();
            bind = bind == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(bind));
        }

        /** Runs the query file. */
        public Request(Path query, Map<String, Object> bind, Path context, Path output) {
            this(query, null, bind, context, output);
        }
    }

    /** Where a query error happened. line and column are 1-based; path may be null. */
    public record Failure(String path, int line, int column, String code, String message) {
        public String format() {
            String where = path == null ? "" : path + (line > 0 ? ":" + line + ":" + Math.max(column, 1) : "") + ": ";
            return where + "error" + (code == null ? "" : " [" + code + "]") + " " + message;
        }
    }

    public static final class RunException extends Exception {
        public final Failure failure;

        RunException(Failure failure) {
            super(failure.format());
            this.failure = failure;
        }
    }

    private final Context ctx;
    private final PrintStream log;

    /**
     * @param ctx BaseX context for in-process runs
     * @param log where warnings go (stderr)
     */
    public Runner(Context ctx, PrintStream log) {
        this.ctx = ctx;
        this.log = log;
    }

    /** Runs on the server if one is given, else in this process; results go to the output file or out. */
    public void run(Request r, RunConfig.Server server, OutputStream out) throws RunException, IOException {
        String text = r.text() != null ? r.text() : Files.readString(r.query());
        if (r.output() != null && r.output().getParent() != null) Files.createDirectories(r.output().getParent());
        try (OutputStream target = r.output() == null ? null : Files.newOutputStream(r.output())) {
            OutputStream o = target == null ? out : target;
            if (server == null) runLocal(r, text, o);
            else runOnServer(r, text, server, o);
            o.flush();
        }
    }

    // ------------------------------------------------------------------ in this process

    private void runLocal(Request r, String text, OutputStream out) throws RunException, IOException {
        warnIfServerShares(text);
        execute(text, r.query().toString(), r.bind(), Map.of(), r.context() == null ? null : read(r.context()), out);
    }

    /**
     * Runs a query typed at a prompt on a document, in this process, and returns the number of items
     * in its result. The document is read anew each time. Its namespace prefixes can be used without
     * declaring them, and element names without a prefix match in any namespace; declarations in the
     * query win.
     *
     * @param query the path the query goes by (base URI, error locations); need not exist
     * @throws IOException if the document cannot be read or is not well-formed
     */
    public long query(String text, Path query, Path document, OutputStream out) throws RunException, IOException {
        DBNode doc = read(document);
        Map<String, String> ns = namespaces(doc.data());
        XqModule xq = XqModule.parse(text);
        for (XqModule.Decl d : xq.decls(XqModule.DeclKind.NAMESPACE)) ns.remove(d.name());
        for (XqModule.Import i : xq.imports) ns.remove(i.prefix());
        ns.put("", "##any");
        warnIfServerShares(text);
        // Buffered: written straight to a ByteArrayOutputStream, BaseX misplaces the newlines between items.
        OutputStream buffered = new BufferedOutputStream(out);
        long count = execute(text, query.toAbsolutePath().normalize().toString(), Map.of(), ns, doc, buffered);
        buffered.flush();
        return count;
    }

    /** Parses an XML file. */
    public static DBNode read(Path file) throws IOException {
        return new DBNode(IO.get(file.toString()));
    }

    /** The prefixes declared anywhere in a document; where one is declared twice, the first counts. */
    static Map<String, String> namespaces(Data data) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int pre = 0; pre < data.meta.size; pre++) {
            if (data.kind(pre) != Data.ELEM || !data.nsFlag(pre)) continue;
            Atts atts = data.namespaces(pre);
            for (int i = 0; i < atts.size(); i++) {
                String prefix = Token.string(atts.name(i));
                if (!prefix.isEmpty() && !prefix.equals("xml")) out.putIfAbsent(prefix, Token.string(atts.value(i)));
            }
        }
        return out;
    }

    private long execute(String text, String path, Map<String, Object> bind, Map<String, String> namespaces, DBNode context,
                         OutputStream out) throws RunException, IOException {
        try (QueryProcessor qp = new QueryProcessor(text, path, ctx, null)) {
            for (Map.Entry<String, String> n : namespaces.entrySet()) qp.namespace(n.getKey(), n.getValue());
            for (Map.Entry<String, Object> b : bind.entrySet()) qp.variable(b.getKey(), b.getValue());
            if (context != null) qp.context(context);
            long count = 0;
            try (Serializer ser = qp.serializer(out)) {
                Iter it = qp.iter();
                for (Item item; (item = it.next()) != null; count++) ser.serialize(item);
            }
            return count;
        } catch (QueryException e) {
            throw new RunException(failure(e, path));
        } catch (org.basex.query.QueryIOException e) {
            throw new RunException(failure(e.getCause(), path));
        }
    }

    /**
     * An updating query run here while a BaseX server is up may write the databases the server has
     * open, which BaseX does not guard against across processes.
     */
    private void warnIfServerShares(String text) {
        boolean updating;
        try {
            updating = new XQuery(text).updating(ctx);
        } catch (RuntimeException e) {
            return;
        }
        int port = ctx.soptions.get(StaticOptions.SERVERPORT);
        if (updating && BaseXServer.ping("localhost", port)) {
            log.println("warning: this query updates databases, and a BaseX server is running on port " + port
                    + ". If it uses the same databases, configure it in " + RunConfig.DIR + "/" + RunConfig.FILE + " to run the query there.");
        }
    }

    private static Failure failure(QueryException e, String mainPath) {
        String code = e.qname() == null ? null : Token.string(e.qname().string());
        String path = e.path() == null || e.path().isEmpty() ? mainPath : e.path();
        return new Failure(path, e.line(), e.column(), code, Validator.clean(e.getLocalizedMessage()));
    }

    // ------------------------------------------------------------------ on a server

    private static final Pattern BASEX_ERROR = Pattern.compile("(?s)Stopped at (.*?), (\\d+)/(\\d+)\\)?:\\s*\\n\\[([^\\]]+)\\] (.*)");
    private static final Pattern PLAIN_ERROR = Pattern.compile("(?s)\\[([^\\]]+)\\] (.*)");

    private void runOnServer(Request r, String text, RunConfig.Server s, OutputStream out) throws RunException, IOException {
        String password = s.resolvePassword();
        if (password == null) {
            throw new IOException("no password for " + s + ": set " + (s.passwordEnv() != null ? s.passwordEnv() : "BASEX_PASSWORD")
                    + " or \"password\" in " + RunConfig.DIR + "/" + RunConfig.FILE);
        }
        Injected q = withBaseUri(text, r.query());
        ClientSession session;
        try {
            session = new ClientSession(s.host(), s.port(), s.user(), password, out);
        } catch (IOException e) {
            throw new IOException("cannot connect to the BaseX server " + s + ": " + e.getMessage(), e);
        }
        try (session; ClientQuery cq = session.query(q.text)) {
            for (Map.Entry<String, Object> b : r.bind().entrySet()) cq.bind(b.getKey(), String.valueOf(b.getValue()), type(b.getValue()));
            if (r.context() != null) cq.context(Files.readString(r.context()), "document-node()");
            cq.execute();
        } catch (BaseXException e) {
            throw new RunException(serverFailure(e.getMessage(), r.query(), q));
        }
    }

    private static String type(Object v) {
        if (v instanceof Long) return "xs:integer";
        if (v instanceof Double) return "xs:double";
        if (v instanceof Boolean) return "xs:boolean";
        return "";
    }

    /** The query text with a base URI declaration added, and where (line 1-based, column) it went. */
    record Injected(String text, int line, int column, int length) {}

    /**
     * The server does not know where the query file is, so relative imports and fn:doc would resolve
     * against its working folder: declare the file's URI as the base URI. It goes after the version
     * declaration, on the same line, so that line numbers in errors stay right.
     */
    static Injected withBaseUri(String text, Path file) {
        XqModule xq = XqModule.parse(text);
        for (XqLexer.Token t : xq.code) {
            if (t.is("base-uri")) return new Injected(text, 0, 0, 0); // declared already (or near enough)
        }
        int at = 0;
        if (!xq.code.isEmpty() && xq.code.get(0).is("xquery")) {
            for (XqLexer.Token t : xq.code) {
                if (t.is(";")) {
                    at = t.end();
                    break;
                }
            }
        }
        String decl = "declare base-uri \"" + file.toUri().toString().replace("\"", "\"\"") + "\";";
        if (at > 0) decl = " " + decl;
        LineIndex li = new LineIndex(text);
        int line = li.line(at) + 1;
        int col = at - li.lineStart(li.line(at)) + 1;
        return new Injected(text.substring(0, at) + decl + text.substring(at), line, col, decl.length());
    }

    static Failure serverFailure(String message, Path query, Injected q) {
        Matcher m = BASEX_ERROR.matcher(message.strip());
        if (m.matches()) {
            String where = m.group(1);
            int paren = where.lastIndexOf(" (");
            if (paren >= 0) where = where.substring(paren + 2); // "Stopped at m:fail#0 (path, line/col):"
            int line = Integer.parseInt(m.group(2)), col = Integer.parseInt(m.group(3));
            boolean main = where.equals(".") || where.isEmpty() || where.equals(query.toString()) || where.equals(query.toUri().toString());
            if (main && line == q.line && col >= q.column + q.length) col -= q.length;
            return new Failure(main ? query.toString() : where, line, col, m.group(4), Validator.clean(m.group(5)));
        }
        Matcher p = PLAIN_ERROR.matcher(message.strip());
        if (p.matches()) return new Failure(query.toString(), 0, 0, p.group(1), p.group(2).strip());
        return new Failure(query.toString(), 0, 0, null, message.strip());
    }

    /** Parses a {@code name=value} binding from the command line: numbers and booleans stay strings, BaseX casts them to the declared type. */
    public static Map.Entry<String, Object> binding(String arg) {
        int eq = arg.indexOf('=');
        if (eq <= 0) throw new IllegalArgumentException("expected name=value: " + arg);
        String name = arg.substring(0, eq);
        if (name.startsWith("$")) name = name.substring(1);
        return Map.entry(name, arg.substring(eq + 1));
    }
}
