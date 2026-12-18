package io.github.hutchkintoot.basex.lsp;

import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Talks LSP to the server over streams, as an editor would. */
class ServerTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();

    final BlockingQueue<PublishDiagnosticsParams> diagnostics = new LinkedBlockingQueue<>();
    LanguageServer server;
    Thread serverThread;

    @BeforeEach
    void start() throws Exception {
        PipedInputStream serverIn = new PipedInputStream(1 << 16);
        PipedOutputStream toServer = new PipedOutputStream(serverIn);
        PipedInputStream clientIn = new PipedInputStream(1 << 16);
        PipedOutputStream toClient = new PipedOutputStream(clientIn);
        serverThread = new Thread(() -> {
            try {
                XQueryLanguageServer.launch(serverIn, toClient);
            } catch (Exception ignored) {
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();
        Launcher<LanguageServer> client = LSPLauncher.createClientLauncher(new Client(), clientIn, toServer);
        client.startListening();
        server = client.getRemoteProxy();
        InitializeParams init = new InitializeParams();
        init.setWorkspaceFolders(List.of(new WorkspaceFolder(EXAMPLES.toUri().toString(), "examples")));
        init.setInitializationOptions(Map.of("validateDelayMs", 0));
        InitializeResult r = server.initialize(init).get(30, TimeUnit.SECONDS);
        assertEquals("basex-tools", r.getServerInfo().getName());
        server.initialized(new InitializedParams());
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown().get(10, TimeUnit.SECONDS);
    }

    final class Client implements LanguageClient {
        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams p) {
            diagnostics.add(p);
        }

        @Override
        public void showMessage(MessageParams p) {
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams p) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams p) {
        }
    }

    void open(String uri, String text) {
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "xquery", 1, text)));
    }

    PublishDiagnosticsParams next(String uri) throws InterruptedException {
        while (true) {
            PublishDiagnosticsParams p = diagnostics.poll(30, TimeUnit.SECONDS);
            assertNotNull(p, "no diagnostics for " + uri);
            if (p.getUri().equals(uri)) return p;
        }
    }

    @Test
    void diagnosticsOnOpenAndChange() throws Exception {
        String uri = EXAMPLES.resolve("scratch.xq").toUri().toString();
        open(uri, "let $a := 1\nreturn $b");
        PublishDiagnosticsParams p = next(uri);
        assertEquals(1, p.getDiagnostics().size());
        Diagnostic d = p.getDiagnostics().get(0);
        assertEquals(new Range(new Position(1, 7), new Position(1, 9)), d.getRange());
        assertEquals("basex", d.getSource());
        assertEquals("XPST0008", d.getCode().getLeft());

        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(new VersionedTextDocumentIdentifier(uri, 2),
                List.of(new TextDocumentContentChangeEvent("let $a := 1\nreturn $a"))));
        assertEquals(List.of(), next(uri).getDiagnostics());
    }

    @Test
    void editingALibraryRevalidatesOpenImporters() throws Exception {
        String main = EXAMPLES.resolve("main.xq").toUri().toString();
        String lib = EXAMPLES.resolve("lib/util.xqm").toUri().toString();
        open(main, Files.readString(EXAMPLES.resolve("main.xq")));
        assertEquals(List.of(), next(main).getDiagnostics());
        // u:greet disappears from the library: main.xq calls it
        open(lib, "module namespace u = \"urn:example:util\";\ndeclare function u:other() { 1 };");
        assertEquals(List.of(), next(lib).getDiagnostics());
        List<Diagnostic> ds = next(main).getDiagnostics();
        assertEquals(1, ds.size(), ds.toString());
        assertTrue(ds.get(0).getMessage().getLeft().contains("u:greet"), ds.get(0).getMessage().getLeft());
    }

    @Test
    void documentSymbols() throws Exception {
        String lib = EXAMPLES.resolve("lib/util.xqm").toUri().toString();
        open(lib, Files.readString(EXAMPLES.resolve("lib/util.xqm")));
        List<Either<SymbolInformation, DocumentSymbol>> syms = server.getTextDocumentService()
                .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(lib))).get(30, TimeUnit.SECONDS);
        List<String> names = syms.stream().map(s -> s.getRight().getName()).toList();
        assertEquals(List.of("module u", "namespace rest", "$u:greeting", "u:greet#1", "u:shout#1-2", "u:hello#1", "u:secret#0"), names);
        DocumentSymbol hello = syms.get(5).getRight();
        assertEquals(SymbolKind.Event, hello.getKind());
        assertTrue(hello.getDetail().startsWith("GET /hello/{$who}"), hello.getDetail());
        assertEquals(List.of("$who"), hello.getChildren().stream().map(DocumentSymbol::getName).toList());
    }

    @Test
    void hoverAndDefinitionAcrossModules() throws Exception {
        String main = EXAMPLES.resolve("main.xq").toUri().toString();
        String text = Files.readString(EXAMPLES.resolve("main.xq"));
        open(main, text);
        int line = (int) text.substring(0, text.indexOf("u:greet")).chars().filter(c -> c == '\n').count();
        int col = text.indexOf("u:greet") - text.lastIndexOf('\n', text.indexOf("u:greet")) - 1 + 3;
        TextDocumentIdentifier doc = new TextDocumentIdentifier(main);

        Hover h = server.getTextDocumentService().hover(new HoverParams(doc, new Position(line, col))).get(30, TimeUnit.SECONDS);
        String md = h.getContents().getRight().getValue();
        assertTrue(md.contains("declare function u:greet($name as xs:string) as xs:string"), md);
        assertTrue(md.contains("Greets someone."), md);
        assertTrue(md.contains("lib/util.xqm"), md);

        var def = server.getTextDocumentService().definition(new DefinitionParams(doc, new Position(line, col))).get(30, TimeUnit.SECONDS);
        Location loc = def.getLeft().get(0);
        assertEquals(EXAMPLES.resolve("lib/util.xqm").toUri().toString(), loc.getUri());
        assertEquals(8, loc.getRange().getStart().getLine());

        Hover builtin = server.getTextDocumentService().hover(new HoverParams(doc, new Position(7, 22))).get(30, TimeUnit.SECONDS);
        assertTrue(builtin.getContents().getRight().getValue().contains("fn:lower-case("), builtin.getContents().getRight().getValue());

        var completion = server.getTextDocumentService().completion(new CompletionParams(doc, new Position(line, col - 3 + 2))).get(30, TimeUnit.SECONDS);
        assertTrue(completion.getRight().getItems().stream().anyMatch(c -> c.getLabel().equals("u:greet")));
    }

    /** Applies text edits (non-overlapping) to a text. */
    static String apply(String text, List<TextEdit> edits) {
        io.github.hutchkintoot.basex.core.LineIndex li = new io.github.hutchkintoot.basex.core.LineIndex(text);
        List<TextEdit> sorted = new java.util.ArrayList<>(edits);
        sorted.sort((a, b) -> Integer.compare(li.offset(b.getRange().getStart().getLine(), b.getRange().getStart().getCharacter()),
                li.offset(a.getRange().getStart().getLine(), a.getRange().getStart().getCharacter())));
        StringBuilder sb = new StringBuilder(text);
        for (TextEdit e : sorted) {
            int st = li.offset(e.getRange().getStart().getLine(), e.getRange().getStart().getCharacter());
            int en = li.offset(e.getRange().getEnd().getLine(), e.getRange().getEnd().getCharacter());
            sb.replace(st, en, e.getNewText());
        }
        return sb.toString();
    }

    @Test
    void renameAFunctionAcrossModules() throws Exception {
        String main = EXAMPLES.resolve("main.xq").toUri().toString();
        String lib = EXAMPLES.resolve("lib/util.xqm").toUri().toString();
        String mainText = Files.readString(EXAMPLES.resolve("main.xq"));
        String libText = Files.readString(EXAMPLES.resolve("lib/util.xqm"));
        open(main, mainText);
        open(lib, libText);
        int off = mainText.indexOf("u:greet") + 4;
        Position pos = new Position(8, off - mainText.lastIndexOf('\n', off) - 1);
        TextDocumentIdentifier doc = new TextDocumentIdentifier(main);

        var prep = server.getTextDocumentService().prepareRename(new PrepareRenameParams(doc, pos)).get(30, TimeUnit.SECONDS);
        assertEquals("greet", prep.getSecond().getPlaceholder());

        WorkspaceEdit we = server.getTextDocumentService().rename(new RenameParams(doc, pos, "u:welcome")).get(30, TimeUnit.SECONDS);
        assertEquals(java.util.Set.of(main, lib), we.getChanges().keySet());
        String newMain = apply(mainText, we.getChanges().get(main));
        String newLib = apply(libText, we.getChanges().get(lib));
        assertTrue(newMain.contains("u:welcome(\"reader \""), newMain);
        assertEquals(3, newLib.split("u:welcome\\(", -1).length - 1, newLib);
        assertFalse(newLib.contains("u:greet("));
        assertTrue(newLib.contains("$u:greeting"), "the variable keeps its name");

        // BaseX accepts the result
        open(lib, newLib);
        assertEquals(List.of(), next(lib).getDiagnostics());
        open(main, newMain);
        assertEquals(List.of(), next(main).getDiagnostics());
    }

    @Test
    void renameRefusalsAndHighlight() throws Exception {
        String uri = EXAMPLES.resolve("scratch.xq").toUri().toString();
        open(uri, "let $a := 1\nreturn count(($a, $a))");
        TextDocumentIdentifier doc = new TextDocumentIdentifier(uri);
        var ex = assertThrows(java.util.concurrent.ExecutionException.class, () -> server.getTextDocumentService()
                .prepareRename(new PrepareRenameParams(doc, new Position(1, 9))).get(30, TimeUnit.SECONDS));
        assertTrue(ex.getCause().getMessage().contains("built-in"), ex.getCause().getMessage());

        var hl = server.getTextDocumentService().documentHighlight(new DocumentHighlightParams(doc, new Position(0, 5))).get(30, TimeUnit.SECONDS);
        assertEquals(List.of(DocumentHighlightKind.Write, DocumentHighlightKind.Read, DocumentHighlightKind.Read),
                hl.stream().map(DocumentHighlight::getKind).toList());

        var refs = server.getTextDocumentService().references(new ReferenceParams(doc, new Position(1, 15), new ReferenceContext(false))).get(30, TimeUnit.SECONDS);
        assertEquals(2, refs.size(), "without the declaration");

        var bad = assertThrows(java.util.concurrent.ExecutionException.class, () -> server.getTextDocumentService()
                .rename(new RenameParams(doc, new Position(0, 5), "1nvalid")).get(30, TimeUnit.SECONDS));
        assertTrue(bad.getCause().getMessage().contains("Not a valid XQuery name"));
    }
}
