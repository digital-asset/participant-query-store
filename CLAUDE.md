# CLAUDE.md

@AGENTS.md

## Claude Code specifics

- `.claude/rules/*.md` load automatically: `pull-requests.md` in every session, the others when you open
  a file matching their `paths:`. Don't re-read them unless asked.
- Prefer the `metals` MCP server (`.mcp.json`) to grepping or guessing, for compiling and for looking up
  symbols in the code and its dependencies. Module names are Mill's (`postgres.document`, `pqs.functest`).
  "No modules found" in the first ~30 s means the build is still importing: retry. If the server isn't
  connected, use the `mill` commands above (setup: `ENGINEER_SETUP.md`).
