package io.github.hutchkintoot.basex;

import io.github.hutchkintoot.basex.core.Runner;
import org.basex.core.Context;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code basex-tools query FILE}: asks for XPath and XQuery expressions and runs them on an XML
 * document, which is read again for every query so that edits to it count.
 */
final class QueryPrompt {

    static final String USAGE = """
            usage: basex-tools query FILE

            Asks for XPath or XQuery expressions and runs them on the XML document FILE, in this
            process. Without a terminal, reads the queries from standard input, one per line.""";

    static final String HELP = """
            Type an XPath or XQuery expression. It runs on the document as last saved.

              :open    open the last result in the editor
              :help    show this help
              :quit    leave (also Ctrl-D)

            End a line with \\ to continue on the next one. Up and down recall earlier queries.
            The document's namespace prefixes are declared for you, and element names without a
            prefix match in any namespace. Updating expressions change only a copy in memory.""";

    /** Where lines come from. */
    interface Input extends AutoCloseable {
        /** The next line, null at the end, or "" if the user cancelled the line. */
        String read(String prompt) throws IOException;

        default void remember(String query) {
        }

        @Override
        default void close() throws IOException {
        }
    }

    private final Path file;
    private final Runner runner;
    private final Input in;
    private final PrintStream out, err;
    private byte[] last;
    private boolean failed;

    QueryPrompt(Path file, Context ctx, Input in, PrintStream out, PrintStream err) {
        this.file = file.toAbsolutePath().normalize();
        this.runner = new Runner(ctx, err);
        this.in = in;
        this.out = out;
        this.err = err;
    }

    static int main(List<String> args) throws IOException {
        if (args.size() == 1 && (args.get(0).equals("-h") || args.get(0).equals("--help"))) {
            System.out.println(USAGE);
            return 0;
        }
        if (args.size() != 1 || args.get(0).startsWith("-")) {
            System.err.println(USAGE);
            return 2;
        }
        Path file = Path.of(args.get(0));
        if (!Files.isRegularFile(file)) {
            System.err.println("basex-tools query: no such file: " + file);
            return 2;
        }
        boolean terminal = onTerminal();
        Context ctx = new Context();
        try (Input in = terminal ? terminalInput() : lines(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), null)) {
            QueryPrompt p = new QueryPrompt(file, ctx, in, System.out, System.err);
            if (terminal) p.greet();
            boolean ok = p.loop();
            return ok || terminal ? 0 : 1;
        } finally {
            ctx.close();
        }
    }

    /** Java 22 and later may have a console without a terminal, and Console.isTerminal() to tell. */
    private static boolean onTerminal() {
        java.io.Console c = System.console();
        if (c == null) return false;
        try {
            return (Boolean) java.io.Console.class.getMethod("isTerminal").invoke(c);
        } catch (ReflectiveOperationException e) {
            return true;
        }
    }

    /** Says so right away if the file is not XML. */
    private void greet() {
        try {
            Runner.read(file);
            out.println("XPath or XQuery on " + file.getFileName() + " (:help for help)");
        } catch (IOException e) {
            err.println(documentError(e));
        }
    }

    /** Runs queries until the input ends; false if any failed. */
    boolean loop() throws IOException {
        while (true) {
            String line = in.read(file.getFileName() + "> ");
            if (line == null) return !failed;
            StringBuilder sb = new StringBuilder();
            while (line != null && line.endsWith("\\")) {
                sb.append(line, 0, line.length() - 1).append('\n');
                line = in.read("... ");
            }
            if (line != null) sb.append(line);
            String query = sb.toString().strip();
            if (query.isEmpty()) continue;
            if (!query.startsWith(":")) in.remember(query.replaceAll("\\s*\\n\\s*", " "));
            switch (query) {
                case ":quit", ":q" -> {
                    return !failed;
                }
                case ":help" -> out.println(HELP);
                case ":open" -> open();
                default -> {
                    if (query.matches(":\\w+")) err.println("unknown command " + query + " (:help for help)");
                    else run(query);
                }
            }
        }
    }

    private void run(String query) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        Path name = file.resolveSibling(Cli.SELECTION);
        try {
            long n = runner.query(query, name, file, result);
            last = result.toByteArray();
            // the serializer writes UTF-8; the terminal may use something else
            String text = result.toString(StandardCharsets.UTF_8);
            out.print(text);
            if (!text.isEmpty() && !text.endsWith("\n")) out.println();
            out.flush();
            err.println(n == 1 ? "1 item" : n + " items");
            return;
        } catch (Runner.RunException e) {
            Runner.Failure f = e.failure;
            boolean here = name.toString().equals(f.path());
            err.println(here ? new Runner.Failure(null, 0, 0, f.code(), f.message()).format()
                    + (f.line() > 0 ? " (line " + f.line() + ", column " + f.column() + ")" : "") : f.format());
        } catch (IOException e) {
            err.println(documentError(e));
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            err.println("error " + e);
        }
        failed = true;
    }

    private static final Pattern PARSE_ERROR = Pattern.compile("(?s)\"[^\"]*\" \\(Line (\\d+)\\): (.*)");

    /** A parse error as {@code file:line: error …}, which editors turn into a link. */
    private String documentError(IOException e) {
        String msg = String.valueOf(e.getMessage());
        Matcher m = PARSE_ERROR.matcher(msg);
        return m.matches() ? file + ":" + m.group(1) + ": error not well-formed XML: " + m.group(2) : "error cannot read " + file + ": " + msg;
    }

    // ------------------------------------------------------------------ :open

    private void open() throws IOException {
        if (last == null) {
            err.println("no result yet");
            return;
        }
        Path f = writeResult(last);
        for (List<String> cmd : editorCommands(System.getenv(), f.toString())) {
            if (launch(cmd)) return;
        }
        err.println("wrote " + f);
    }

    /** Results that start with markup get an .xml name for the highlighting, even with several root elements. */
    static Path writeResult(byte[] result) throws IOException {
        boolean xml = new String(result, StandardCharsets.UTF_8).stripLeading().startsWith("<");
        return Files.write(Files.createTempFile("query-result-", xml ? ".xml" : ".txt"), result);
    }

    /** Commands that open a file in the editor hosting this terminal, most specific first. */
    static List<List<String>> editorCommands(Map<String, String> env, String file) {
        String term = env.getOrDefault("TERM_PROGRAM", "");
        List<List<String>> cmds = new ArrayList<>();
        if (env.containsKey("ZED_TERM") || term.equalsIgnoreCase("zed")) {
            // --existing: not a new window, whatever cli_default_open_behavior says
            for (String zed : new String[] {"zed", "zeditor"}) cmds.add(List.of(zed, "--existing", file));
        }
        if (term.equals("vscode")) cmds.add(List.of("code", "--reuse-window", file));
        if (env.containsKey("NVIM")) cmds.add(List.of("nvim", "--server", env.get("NVIM"), "--remote", file));
        if (env.containsKey("INSIDE_EMACS")) cmds.add(List.of("emacsclient", "--no-wait", file));
        return cmds;
    }

    /** Runs an editor command; false if it could not start or failed. */
    private static boolean launch(List<String> cmd) {
        try {
            Process p = new ProcessBuilder(cmd).inheritIO().start();
            return !p.waitFor(15, TimeUnit.SECONDS) || p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    // ------------------------------------------------------------------ input

    /** Plain lines, with the prompt written to out unless that is null. */
    static Input lines(BufferedReader reader, PrintStream out) {
        return prompt -> {
            if (out != null) {
                out.print(prompt);
                out.flush();
            }
            return reader.readLine();
        };
    }

    private static Input terminalInput() throws IOException {
        try {
            return new JLine(historyFile());
        } catch (LinkageError e) { // a BaseX without JLine in lib/
            Charset cs = System.console().charset();
            return lines(new BufferedReader(new InputStreamReader(System.in, cs)), System.out);
        }
    }

    private static Path historyFile() {
        String state = System.getenv("XDG_STATE_HOME");
        Path dir = state == null || state.isBlank() ? Path.of(System.getProperty("user.home"), ".local", "state") : Path.of(state);
        return dir.resolve("basex-tools").resolve("query-history");
    }

    /** Line editing and history with the JLine that comes with BaseX. */
    private static final class JLine implements Input {
        private final jline.console.ConsoleReader reader;
        private jline.console.history.FileHistory history;

        JLine(Path file) throws IOException {
            reader = new jline.console.ConsoleReader();
            reader.setExpandEvents(false); // ! is an operator in XPath
            reader.setHandleUserInterrupt(true);
            reader.setBellEnabled(false);
            reader.setHistoryEnabled(false); // remember() adds whole queries
            try {
                Files.createDirectories(file.getParent());
                history = new jline.console.history.FileHistory(file.toFile());
                reader.setHistory(history);
            } catch (IOException e) {
                System.err.println("no query history: " + e.getMessage());
            }
        }

        @Override
        public String read(String prompt) throws IOException {
            try {
                return reader.readLine(prompt);
            } catch (jline.console.UserInterruptException e) {
                return "";
            }
        }

        @Override
        public void remember(String query) {
            if (history == null) return;
            history.add(query);
            try {
                history.flush();
            } catch (IOException ignored) {
                // the query still runs
            }
        }

        @Override
        public void close() {
            reader.close();
            try {
                reader.getTerminal().restore();
            } catch (Exception ignored) {
                // leaving anyway
            }
        }
    }
}
