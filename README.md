# basex-tools

XQuery tooling built on [BaseX](https://basex.org), for any editor:

- **`basex-tools lsp`**: a language server (LSP) that checks XQuery with BaseX as you type.

It is one jar that needs Java 21 or newer and **your own BaseX installation**. BaseX is not bundled: queries are checked by the same BaseX, with the same options, repository modules and databases, that you run them with.

## Install

From source: `make install` (needs Maven). It installs `~/.local/share/basex-tools/basex-tools.jar` and the launcher `~/.local/bin/basex-tools`.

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

## Editor setup

**Neovim** (0.11+):

```lua
vim.lsp.config("basex_ls", { cmd = { "basex-tools", "lsp" }, filetypes = { "xquery" }, root_markers = { ".basex", ".git" } })
vim.lsp.enable("basex_ls")
```

**Zed**: an extension is planned. Syntax highlighting comes from a tree-sitter grammar in that extension, not from this server.

## Not included

- A debugger. BaseX has no hook for stepping through a query, the way Saxon's `TraceListener` lets xslt-tools do it.

## Licence

MIT. See [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES) for the libraries in the runnable jar.
