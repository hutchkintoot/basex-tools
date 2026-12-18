# Moving to a new BaseX version

basex-tools uses BaseX internals (the parser and `QueryContext`, the AST visitor, the `Function` and
`Annotation` catalogues, `NSGlobal`, `ModuleLoader`, the client API), so every BaseX release can need work.

## How a new version is noticed

- **`basex.version`** in `pom.xml` is the BaseX that basex-tools is built and tested against.
  **`basex.min.version`** is the oldest one supported. Both end up in `basex-tools.properties`, and
  `Compat` compares them with the BaseX in use (`basex-tools version`, the LSP warning).
- **CI** (`ci.yml`) tests every push against both.
- **The canary** (`basex-canary.yml`, Mondays, or run it by hand with `gh workflow run basex-canary.yml`)
  tests against the newest release on Maven Central and the newest snapshot on files.basex.org. When
  either is newer than `basex.version`, it opens an issue titled `BaseX <version>` with the label
  `basex-update`, saying whether the tests pass. The snapshot job is only an early warning.

## Checklist

1. Read the BaseX `CHANGELOG` for changes to the parser, `QueryContext`, functions, annotations or
   the client API.
2. `mvn verify -Dbasex.version=X` (a snapshot: `mvn verify -Pbasex-snapshots -Dbasex.version=X-SNAPSHOT`).
   Fix what breaks. Keep a code path for the old API only while `basex.min.version` still needs it.
3. Refresh the documentation links: in basex-mcp, `uv run basex-mcp index` (or the MCP tool
   `refresh_basex_docs`), then `scripts/gen-doc-links.py`. `BuiltinsTest` fails until every built-in
   function has a link or is listed in `src/test/resources/undocumented-functions.txt`, and when a
   listed one has become documented.
4. Bump `basex.version` in `pom.xml` and in the README (the dependency snippet and the "BaseX versions"
   paragraph). Install X locally (`~/.local/opt/basex`).
5. Decide whether to raise `basex.min.version`: when the old API's code path is no longer worth keeping,
   and at the latest at a new BaseX major version. CI then tests the new floor.
6. Release a patch version of basex-tools and close the issue.
7. Outside this repo: check `../tree-sitter-xquery` for new XQuery syntax, and whether `../zed-xquery`
   needs the new basex-tools.
