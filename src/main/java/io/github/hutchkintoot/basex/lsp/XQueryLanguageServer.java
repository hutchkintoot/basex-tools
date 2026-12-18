package io.github.hutchkintoot.basex.lsp;

import com.google.gson.JsonObject;
import io.github.hutchkintoot.basex.Cli;
import io.github.hutchkintoot.basex.core.BaseXEnv;
import io.github.hutchkintoot.basex.core.Builtins;
import io.github.hutchkintoot.basex.core.Compat;
import io.github.hutchkintoot.basex.core.Databases;
import io.github.hutchkintoot.basex.core.Occurrences;
import io.github.hutchkintoot.basex.core.RunConfig;
import io.github.hutchkintoot.basex.core.Resolver;
import io.github.hutchkintoot.basex.core.ModuleIndex;
import io.github.hutchkintoot.basex.core.Validator;
import io.github.hutchkintoot.basex.core.Workspace;
import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqLexer;
import io.github.hutchkintoot.basex.core.XqModule;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** XQuery language server on BaseX: diagnostics, completion, hover, navigation, rename and document symbols. */
public final class XQueryLanguageServer implements LanguageServer, LanguageClientAware, TextDocumentService, WorkspaceService {

    /** Runs the server on the given streams until the client disconnects. */
    public static void launch(InputStream in, OutputStream out) throws Exception {
        // the protocol owns stdout: anything BaseX or a library prints goes to stderr instead
        PrintStream stdout = System.out;
        if (out == stdout) System.setOut(System.err);
        XQueryLanguageServer server = new XQueryLanguageServer();
        Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, in, out);
        server.connect(launcher.getRemoteProxy());
        launcher.startListening().get();
    }

    final Workspace ws = new Workspace();
    private BaseXEnv env;
    private Validator validator;
    ModuleIndex index;
    private Resolver resolver;
    private Occurrences occurrences;
    private Completer completer;
    private volatile boolean snippetSupport = true;
    private LanguageClient client;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "basex-tools-validate");
        t.setDaemon(true);
        return t;
    });
    private final Map<URI, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private volatile int validateDelayMs = 400;

    @Override
    public void connect(LanguageClient client) {
        this.client = client;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        if (params.getWorkspaceFolders() != null) {
            for (WorkspaceFolder f : params.getWorkspaceFolders()) addRoot(f.getUri());
        } else if (params.getRootUri() != null) {
            addRoot(params.getRootUri());
        }
        env = new BaseXEnv();
        validator = new Validator(ws, env);
        index = new ModuleIndex(ws, env);
        resolver = new Resolver(index, Builtins.get(), validator::varLinks);
        occurrences = new Occurrences(ws, resolver);
        boolean dbCompletion = true;
        if (params.getInitializationOptions() instanceof JsonObject o && o.has("databaseCompletion")) {
            dbCompletion = o.get("databaseCompletion").getAsBoolean();
        }
        completer = new Completer(ws, index, Builtins.get(), dbCompletion ? new Databases(env.context()) : null, this::serverFor);
        snippetSupport = snippetSupport(params.getCapabilities());
        if (params.getInitializationOptions() instanceof JsonObject o) {
            if (o.has("validateDelayMs")) validateDelayMs = o.get("validateDelayMs").getAsInt();
            if (o.has("compile")) validator.setCompile(o.get("compile").getAsBoolean());
            if (o.has("compileTimeoutMs")) validator.setCompileTimeoutMs(o.get("compileTimeoutMs").getAsInt());
        }
        ServerCapabilities caps = new ServerCapabilities();
        caps.setTextDocumentSync(TextDocumentSyncKind.Full);
        caps.setDocumentSymbolProvider(true);
        caps.setCompletionProvider(new CompletionOptions(false, List.of("$", ":", "%", "\"", "'", "/")));
        caps.setHoverProvider(true);
        caps.setDefinitionProvider(true);
        caps.setReferencesProvider(true);
        caps.setDocumentHighlightProvider(true);
        caps.setRenameProvider(new RenameOptions(true));
        ServerInfo info = new ServerInfo("basex-tools", Cli.VERSION + " (BaseX " + Compat.basexVersion() + ")");
        return CompletableFuture.completedFuture(new InitializeResult(caps, info));
    }

    @Override
    public void initialized(InitializedParams params) {
        Compat.onDegraded(this::log);
        String warning = Compat.warning();
        if (warning == null || client == null) return;
        if (Compat.status() == Compat.Status.TOO_OLD) client.showMessage(new MessageParams(MessageType.Warning, warning));
        else client.logMessage(new MessageParams(MessageType.Info, warning));
    }

    private record ConfigAt(long at, RunConfig config) {}
    private final Map<Path, ConfigAt> configs = new ConcurrentHashMap<>();

    /** The BaseX server configured for a module's project (.basex-tools/config.json), or null. */
    private RunConfig.Server serverFor(Module m) {
        Path dir;
        try {
            dir = Path.of(m.uri).getParent();
        } catch (RuntimeException e) {
            return null;
        }
        if (dir == null) return null;
        long now = System.currentTimeMillis();
        ConfigAt c = configs.get(dir);
        if (c == null || now - c.at > 5_000) {
            RunConfig config = null;
            try {
                config = RunConfig.find(dir);
            } catch (RunConfig.ConfigException e) {
                if (client != null) client.logMessage(new MessageParams(MessageType.Warning, e.getMessage()));
            }
            c = new ConfigAt(now, config);
            configs.put(dir, c);
        }
        return c.config == null ? null : c.config.server;
    }

    /** Whether the client accepts snippet completions (placeholders like {@code $1}). */
    private static boolean snippetSupport(ClientCapabilities caps) {
        try {
            Boolean b = caps.getTextDocument().getCompletion().getCompletionItem().getSnippetSupport();
            return b != null && b;
        } catch (NullPointerException e) {
            return false;
        }
    }

    private void addRoot(String uri) {
        try {
            ws.addRoot(Path.of(URI.create(uri)));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        scheduler.shutdownNow();
        if (validator != null) validator.close();
        if (env != null) env.close();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
        System.exit(0);
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return this;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return this;
    }

    // ------------------------------------------------------------------ documents

    @Override
    public void didOpen(DidOpenTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        ws.setOpen(uri, p.getTextDocument().getText());
        scheduleValidation(uri, 0);
    }

    @Override
    public void didChange(DidChangeTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        List<TextDocumentContentChangeEvent> changes = p.getContentChanges();
        if (changes.isEmpty()) return;
        ws.setOpen(uri, changes.get(changes.size() - 1).getText());
        scheduleValidation(uri, validateDelayMs);
    }

    @Override
    public void didClose(DidCloseTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        ws.close(uri);
        ScheduledFuture<?> f = pending.remove(uri);
        if (f != null) f.cancel(false);
        if (client != null) client.publishDiagnostics(new PublishDiagnosticsParams(uri.toString(), List.of()));
        // importers now see the file on disk again
        for (URI imp : ws.importersTransitive(uri)) if (ws.openText(imp) != null) scheduleValidation(imp, validateDelayMs);
    }

    @Override
    public void didSave(DidSaveTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        ws.invalidate(uri, false);
        scheduleValidation(uri, 0);
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        for (FileEvent e : params.getChanges()) {
            URI uri = uri(e.getUri());
            ws.invalidate(uri, e.getType() != FileChangeType.Changed);
            for (URI imp : ws.importersTransitive(uri)) if (ws.openText(imp) != null) scheduleValidation(imp, validateDelayMs);
        }
    }

    private static URI uri(String s) {
        return Workspace.norm(URI.create(s));
    }

    /** Validates the module, then the open modules that import it, whose result may depend on it. */
    private void scheduleValidation(URI uri, int delayMs) {
        ScheduledFuture<?> old = pending.remove(uri);
        if (old != null) old.cancel(false);
        pending.put(uri, scheduler.schedule(() -> {
            pending.remove(uri);
            validate(uri);
            for (URI imp : ws.importersTransitive(uri)) {
                // skip an importer only if its own validation is still to come: it will see this change.
                // A finished one may still be in the map: with no delay, a task can run before put() below.
                // The scheduler has one thread, so a future that is not done has not started.
                ScheduledFuture<?> next = pending.get(imp);
                if (ws.openText(imp) != null && (next == null || next.isDone())) validate(imp);
            }
        }, delayMs, TimeUnit.MILLISECONDS));
    }

    private void validate(URI uri) {
        if (ws.openText(uri) == null || validator == null) return;
        List<Validator.Problem> problems;
        Module m;
        try {
            m = ws.module(uri);
            if (m == null) return;
            problems = validator.validate(uri);
        } catch (RuntimeException | LinkageError e) {
            log("validation failed: " + e);
            return;
        }
        List<Diagnostic> diags = new ArrayList<>();
        for (Validator.Problem pr : problems) {
            Diagnostic d = new Diagnostic();
            d.setRange(LspUtil.range(m, pr.start(), pr.end()));
            d.setSeverity(switch (pr.severity()) {
                case ERROR -> DiagnosticSeverity.Error;
                case WARNING -> DiagnosticSeverity.Warning;
                case INFO -> DiagnosticSeverity.Information;
            });
            d.setMessage(pr.message());
            if (pr.code() != null) d.setCode(pr.code());
            d.setSource("basex");
            diags.add(d);
        }
        if (client != null) client.publishDiagnostics(new PublishDiagnosticsParams(uri.toString(), diags));
    }

    private void log(String msg) {
        if (client != null) client.logMessage(new MessageParams(MessageType.Log, msg));
    }

    private <T> CompletableFuture<T> async(Supplier<T> s) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return s.get();
            } catch (ResponseErrorException e) {
                throw e;
            } catch (RuntimeException e) {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                log("request failed: " + sw);
                return null;
            }
        });
    }

    // ------------------------------------------------------------------ symbols

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(DocumentSymbolParams p) {
        return async(() -> {
            Module m = ws.module(uri(p.getTextDocument().getUri()));
            if (m == null) return List.of();
            return Symbols.documentSymbols(m).stream().map(Either::<SymbolInformation, DocumentSymbol>forRight).toList();
        });
    }

    // ------------------------------------------------------------------ completion, hover, definition

    private record At(Module module, int offset) {}

    private At at(TextDocumentIdentifier id, Position p) {
        Module m = ws.module(uri(id.getUri()));
        return m == null ? null : new At(m, LspUtil.offset(m, p));
    }

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return Either.forLeft(List.of());
            List<CompletionItem> items = completer.complete(at.module, at.offset);
            if (!snippetSupport) items.forEach(LspUtil::toPlainText);
            return Either.forRight(new CompletionList(false, items));
        });
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return null;
            Resolver.Target t = resolver.at(at.module, at.offset);
            String md = t == null ? null : Hovers.markdown(at.module, t);
            if (md == null) return null;
            return new Hover(new MarkupContent(MarkupKind.MARKDOWN, md), LspUtil.range(at.module, t.token().start(), t.token().end()));
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(DefinitionParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return Either.forLeft(List.of());
            Resolver.Target t = resolver.at(at.module, at.offset);
            if (t == null) return Either.forLeft(List.of());
            List<Location> out = new ArrayList<>();
            if (t.local() != null) {
                XqLexer.Token v = t.local().var();
                out.add(new Location(at.module.uri.toString(), LspUtil.range(at.module, v.start(), v.end())));
            }
            for (ModuleIndex.Def d : t.defs()) {
                int start = d.decl().nameStart() - (d.kind() == XqModule.DeclKind.VARIABLE ? 1 : 0);
                out.add(new Location(d.module().uri.toString(), LspUtil.range(d.module(), start, d.decl().nameEnd())));
            }
            for (URI f : t.files()) out.add(new Location(f.toString(), new Range(new Position(0, 0), new Position(0, 0))));
            return Either.forLeft(out);
        });
    }

    // ------------------------------------------------------------------ references, highlight, rename

    private List<Occurrences.Occurrence> occurrencesAt(At at) {
        Resolver.Target t = resolver.at(at.module, at.offset);
        return t == null ? List.of() : occurrences.of(at.module, t);
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return List.of();
            boolean withDecl = p.getContext() == null || p.getContext().isIncludeDeclaration();
            List<Location> out = new ArrayList<>();
            for (Occurrences.Occurrence o : occurrencesAt(at)) {
                if (o.isDecl() && !withDecl) continue;
                out.add(new Location(o.module().uri.toString(), LspUtil.range(o.module(), o.token().start(), o.token().end())));
            }
            return out;
        });
    }

    @Override
    public CompletableFuture<List<? extends DocumentHighlight>> documentHighlight(DocumentHighlightParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return List.of();
            List<DocumentHighlight> out = new ArrayList<>();
            for (Occurrences.Occurrence o : occurrencesAt(at)) {
                if (!o.module().uri.equals(at.module.uri)) continue;
                out.add(new DocumentHighlight(LspUtil.range(at.module, o.token().start(), o.token().end()),
                        o.isDecl() ? DocumentHighlightKind.Write : DocumentHighlightKind.Read));
            }
            return out;
        });
    }

    /** Why the thing at the position cannot be renamed, or null if it can. */
    private String renameRefusal(At at, Resolver.Target t) {
        if (t == null) return "Nothing to rename here: put the cursor on a variable or function name.";
        if (t.what() != Resolver.What.VARIABLE && t.what() != Resolver.What.FUNCTION) return "Imports cannot be renamed.";
        if (t.local() != null) return null;
        if (t.defs().isEmpty()) {
            return t.builtins().isEmpty() ? "No declaration found for " + t.token().text() + "." : t.token().text() + " is a built-in function.";
        }
        for (ModuleIndex.Def d : t.defs()) {
            if (!ws.contains(d.module().uri)) return t.token().text() + " is declared outside the workspace (" + d.module().uri.getPath() + ").";
        }
        return null;
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(PrepareRenameParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return null;
            Resolver.Target t = resolver.at(at.module, at.offset);
            String refusal = renameRefusal(at, t);
            if (refusal != null) throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidRequest, refusal, null));
            int start = Occurrences.localNameStart(t.token());
            Range r = LspUtil.range(at.module, start, t.token().end());
            return Either3.forSecond(new PrepareRenameResult(r, at.module.text.substring(start, t.token().end())));
        });
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return null;
            Resolver.Target t = resolver.at(at.module, at.offset);
            String refusal = renameRefusal(at, t);
            if (refusal != null) throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidRequest, refusal, null));
            String name = Occurrences.newLocalName(p.getNewName());
            if (name == null) throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidParams, "Not a valid XQuery name: " + p.getNewName(), null));
            Map<String, List<TextEdit>> edits = new java.util.LinkedHashMap<>();
            for (Occurrences.Occurrence o : occurrences.of(at.module, t)) {
                edits.computeIfAbsent(o.module().uri.toString(), k -> new ArrayList<>())
                        .add(new TextEdit(LspUtil.range(o.module(), o.nameStart(), o.end()), name));
            }
            return new WorkspaceEdit(edits);
        });
    }
}
