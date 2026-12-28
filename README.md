# basex-tools

XQuery tooling built on [BaseX](https://basex.org), for any editor:

- **`basex-tools lsp`**: a language server (LSP) that checks XQuery with BaseX as you type.
- **`basex-tools run`**: runs a query file, on your BaseX server or in-process, with errors as `file:line:column` for the editor.
- **`basex-tools query`**: asks for XPath and XQuery expressions and runs them on an XML document.

It is one jar that needs Java 21 or newer and **your own BaseX installation**. BaseX is not bundled: queries are checked by the same BaseX, with the same options, repository modules and databases, that you run them with.

## Install

Download `basex-tools-VERSION-all.jar` and `basex-tools` from the [latest release](https://github.com/hutchkintoot/basex-tools/releases/latest). Then:

```sh
install -D basex-tools-*-all.jar ~/.local/share/basex-tools/basex-tools.jar
install -D -m 755 basex-tools ~/.local/bin/basex-tools
```

`SHA256SUMS` in the release lists the checksums of both files. The jar is also on Maven Central, as `io.github.hutchkintoot:basex-tools`.

From source: `make install` (needs Maven). It installs the same two files.

```sh
basex-tools version
# basex-tools 0.1.0 (BaseX 13.2, /home/you/.local/opt/basex/BaseX.jar)
```

The launcher picks the jar from `$BASEX_TOOLS_JAR`, then from next to the launcher, then from `~/.local/share/basex-tools/`. `JAVA` picks the java binary, and `BASEX_TOOLS_JVM_OPTS` replaces the default JVM options (`-Xss8m -XX:+UseSerialGC`).

### Which BaseX is used

The jar finds BaseX itself, in this order:

1. `$BASEX_HOME` (or `-Dbasex.home=…`): the folder holding `BaseX.jar`, or the jar itself.
2. The installation that the `basex` command on the `PATH` belongs to (symlinks are followed).
3. A few usual places: `~/.local/opt/basex`, `~/basex`, `/opt/basex`, `/usr/local/basex`, `/usr/share/java/basex`, …

It loads `BaseX.jar` together with `lib/*.jar` and `lib/custom/*.jar`, as the `basex` script does. BaseX reads its configuration (`.basex`) the way it always does: from the working directory or one of its parents, else from the installation folder.

### BaseX versions

basex-tools uses BaseX's own parser and function catalogue, so each release is built and tested against one BaseX version and supports it back to a floor: currently **BaseX 13.1 to 13.2**. `basex-tools version` says whether your BaseX is in that range. Outside it, basex-tools still runs: with an older BaseX the editor shows a warning, and with a newer one a note goes to the server log. If your BaseX lacks something a feature needs, that feature is turned off and logged instead of stopping the server. New BaseX releases are tested weekly; see [UPGRADING.md](UPGRADING.md).

As a library, declare BaseX yourself; basex-tools has it as a `provided` dependency:

```xml
<dependency>
  <groupId>io.github.hutchkintoot</groupId>
  <artifactId>basex-tools</artifactId>
  <version>0.1.0</version>
</dependency>
<dependency>
  <groupId>org.basex</groupId>
  <artifactId>basex</artifactId>
  <version>13.2</version>
</dependency>
```

## Language server

`basex-tools lsp` speaks LSP over stdio. Files: `.xq`, `.xqm`, `.xql`, `.xqy`, `.xquery`, `.xqws`.

- **Diagnostics** from BaseX as you type, unsaved buffers included:
  - Main modules are parsed and compiled, so type errors such as a string passed to an `xs:integer` parameter are found too.
  - Library modules are parsed.
  - Imported modules (`import module … at "…"`) are read from their unsaved editor buffers.
  - An error inside an imported module is shown on the `at "…"` of the import.
  - Changing a library re-checks the open modules that import it.

  BaseX stops at the first error, so there is at most one diagnostic per file. The range is the name the error is about (`$var`, `prefix:function`, a namespace prefix, a module URI), not just a column.
- **Document symbols**:
  - the module namespace, imports, namespace declarations, options and types;
  - global variables;
  - functions as `name#arity`, with their parameters;
  - RESTXQ functions, shown with their endpoint (`GET /hello/{$who}`).
- **Completion**:
  - `$` offers the local variables in scope (`for`, `let`, parameters, …) and the global variables you can use, imported ones included.
  - `prefix:` offers that namespace's functions: BaseX's built-in ones, with their signatures and a link to their documentation, and your own. Functions from imported modules are named with *your* prefix for the module (`import module namespace x = …` gives `x:greet`), and `%private` ones are left out. A call is inserted with placeholders for the required arguments.
  - A bare name offers `fn` functions, your functions, namespace prefixes and keywords; between declarations, prolog snippets (`declare function`, `import module`, …).
  - `%` offers annotations (`private`, `rest:path`, `rest:GET`, …).
  - In `import module namespace p = "|"` the library modules of the workspace are offered; picking one also fills in `at "…"`. In `at "|"`, the module files.
  - Nothing is offered in comments, strings, or the text and tags of XML constructors.
- **Hover**: the signature of a built-in function with a documentation link; for your functions and variables, their declaration, xqDoc comment and file; for local variables, how and where they are bound; for an import, the files it resolves to.
- **Go to definition** for functions and variables (local or global), and for an import's URI or `at` location. This works into modules installed in the BaseX repository too.
- **References and highlighting** for functions (matched by name and arity), global variables across all modules that import them, local variables, and calls of a built-in function.
- **Rename** of functions and variables, across the workspace. Only the local name changes: each file keeps its own prefix (`u:greet` in the library, `x:greet` in a module that imports it as `x`). Built-in functions and modules outside the workspace (such as those in the BaseX repository) cannot be renamed.

Local variables are resolved by BaseX's own parser, so shadowing, closures and `group by` come out exactly as BaseX sees them. While a file does not parse, an approximation from the tokens is used.

User-defined modules are resolved the way BaseX resolves them: through `at` locations, using unsaved editor buffers, or else through the BaseX repository (EXPath packages and plain module files). Names are matched by namespace URI, so it does not matter which prefix a module uses for an import.

Initialization options, all optional:

| Option | Default | Meaning |
|---|---|---|
| `validateDelayMs` | 400 | How long to wait after a change before checking |
| `compile` | true | Compile main modules, not only parse them. Compiling pre-evaluates constant expressions, such as a `doc()` with a literal path |
| `compileTimeoutMs` | 5000 | Stop compiling after this long; the parse result still counts |
| `databaseCompletion` | true | Complete database names and resource paths in `db:` function arguments |

**Database completion.** In a string argument of a built-in function, `db:get('|')` offers database names, and `db:get('books', 'shelf/|')` offers the folders and resources of that folder. They come from the server in `.basex-tools/config.json` if the project has one, else from your local databases (read only). A server that does not answer is left alone for 30 seconds, so completion never waits on it.

## Running queries

```sh
basex-tools run report.xq                       # result on stdout
basex-tools run report.xq -b limit=10 -c data/books.xml -o out/report.xml
basex-tools run -s report                       # a scenario from .basex-tools/config.json
basex-tools run --query 'count(doc("books.xml")//book)'
```

| Option | Meaning |
|---|---|
| `-q`, `--query TEXT` | Run this query text instead of a file. It is taken to be `selection.xq` in the current folder: imports and `doc()` resolve there, and errors name that file |
| `-s`, `--scenario NAME` | Run a scenario from the configuration; the file may be left out |
| `-b`, `--bind NAME=VALUE` | An external variable, cast to its declared type (repeatable, added to the scenario's) |
| `-c`, `--context FILE` | The context document |
| `-o`, `--output FILE` | Write the result to a file instead of stdout |
| `--local` | Run in this process even if a server is configured |
| `--config FILE` | The configuration file (default: the nearest `.basex-tools/config.json` above the query) |

Errors are printed as `FILE:LINE:COLUMN: error [CODE] message`, also when they happen in an imported module. Exit status: 0 done, 1 query error, 2 usage, configuration or connection error.

**Where the query runs.** If the project configures a server, the query runs there. Relative imports and `doc()` still resolve against the query file, because the file's base URI is sent with the query. Otherwise the query runs in the `basex-tools` process with your BaseX options and databases, like `basex FILE`. BaseX does not guard databases against two processes writing them, so an updating query run in-process while a BaseX server is up prints a warning: configure the server so that the query runs there.

**Configuration**, in `.basex-tools/config.json` at the project root (JSON with comments and trailing commas; paths relative to the project root):

```jsonc
{
  "server": { "host": "localhost", "port": 1984, "user": "admin", "passwordEnv": "BASEX_PASSWORD" },
  "scenarios": [
    { "name": "report", "query": "queries/report.xq", "bind": { "limit": 10 },
      "context": "data/books.xml", "output": "out/report.xml" }
  ]
}
```

The password is read from the environment variable `passwordEnv` names, else `"password"` (keep that file out of version control), else `$BASEX_PASSWORD`. Running a file that a scenario names uses that scenario's settings; flags override them.

## Querying a document

```
$ basex-tools query books.xml
XPath or XQuery on books.xml (:help for help)
books.xml> //book[@year < 1850]/title
<title>Pride and Prejudice</title>
<title>Jane Eyre</title>
2 items
books.xml> :open
```

- The document is read again for every query, so edits count once they are saved. Updating expressions change only a copy in memory, never the file.
- The prefixes declared in the document can be used as they are, also when BaseX has a module with that prefix: in a document that binds `db`, `db:` is the document's. Where a prefix is declared twice, the first declaration counts. Element names without a prefix match in any namespace. Declarations in the query win.
- `:open` opens the last result in the editor whose terminal this is (Zed, VS Code, Neovim, Emacs), or else prints the name of the file it wrote. `:help` lists the commands. `:quit` or Ctrl-D leaves.
- A line ending in `\` continues on the next. Up and down recall earlier queries, which are kept in `~/.local/state/basex-tools/query-history`.
- Queries always run in this process, not on the server. `doc()` and imports resolve from the document's folder.
- Without a terminal, queries are read from standard input, one per line; the exit status is 1 if one failed.

Line editing uses the JLine library in BaseX's `lib/` folder. Without it the prompt still works, but has no history.

## Editor setup

**Neovim** (0.11+):

```lua
vim.lsp.config("basex_ls", { cmd = { "basex-tools", "lsp" }, filetypes = { "xquery" }, root_markers = { ".basex", ".git" } })
vim.lsp.enable("basex_ls")
```

To run the current file from an editor, make a task of `basex-tools run "$FILE"` (Zed: `$ZED_FILE`); the `file:line:column` errors are links.

**Zed**: an extension is planned. Syntax highlighting comes from a tree-sitter grammar in that extension, not from this server.

## Not included

- A debugger. BaseX has no hook for stepping through a query, the way Saxon's `TraceListener` lets xslt-tools do it.

## Licence

MIT. See [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES) for the libraries in the runnable jar.
