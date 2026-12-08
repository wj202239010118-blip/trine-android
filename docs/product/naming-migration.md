# Trine naming migration

Trine is the product name. Codex remains an upstream engine and compatibility
surface until every deployed device can use the Trine names.

## Naming rules

| Surface | Use |
|---|---|
| Product name | Trine |
| Cloud web UI | Trine Link |
| Cross-device tools | `trine_*` first, `codex_*` compatibility alias |
| Desktop upstream app | Codex until a separate Trine desktop client exists |
| Android package, legacy channel | `com.wangzan101.mika.dev` until a migrated production package ships |

## Compatibility

- Do not remove `codex_*` MCP tools yet. They remain aliases for older device
  agents and MCP configurations.
- New clients must discover and prefer `trine_*` tools, falling back to
  `codex_*` only when the Trine alias is absent.
- Protocol payload fields such as `conversationId`, `threadId` and the
  `[TRINE_ARTIFACTS]` marker stay stable during the rename.
- The official Codex app bundle is not modified. A fully renamed desktop app
  requires building an independent UI on top of the open-source CLI/app-server.

## Migration order

1. Add Trine names and aliases while keeping all old names functional.
2. Deploy the cloud relay and verify old and new device agents can exchange tasks.
3. Update Android to prefer `trine_*` tools.
4. Move docs and remaining user-facing copy from Codex to Trine.
5. Build a separate desktop Trine client when the protocol layer is stable.
6. Remove `codex_*` aliases only after all registered devices report the Trine
   capability.
