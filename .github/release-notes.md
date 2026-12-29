## TaskGecko 2.7.1

**Install:** download `taskgecko-v2.7.1.apk` below and open it (Android 8.0 or newer). The `SHA256SUMS.txt` file lets you check the download.

**Important:** TaskGecko 2.7.1 uses the new `app.taskgecko` package and app name. It installs alongside an older Browser Agent build rather than replacing it, so data is not transferred automatically. To keep your data, first create a backup in the old app (Settings > Backup), export any chats you want to keep, then install TaskGecko and restore the backup or import the chats. Backups and chat exports made by older Browser Agent versions are accepted. After restoring, you can uninstall the old app.

**What's new**
- Backup and chat compatibility: backups saved by older Browser Agent builds and older Browser Agent chat exports can now be restored and imported in TaskGecko.
- TaskGecko rename: the app name, launcher label, widgets, settings and About pages, extension and bridge identities, export/backup formats, and Android package/application ID now use TaskGecko throughout.
- MCP connectors: open Settings > MCP connectors to search the official MCP Registry and add remote connectors that can work on your phone (Streamable HTTP over HTTPS; local stdio packages and SSE-only servers are filtered out). Add a listed connector, create a Custom connector, or import a `server.json` / registry entry from a URL. TaskGecko checks each connector before adding it, supports OAuth sign-in with PKCE and dynamic client registration as well as API keys and manual Authorization headers, and stores OAuth tokens encrypted on the phone (excluded from backups and cleared on sign-out or delete). Custom connectors have a per-header editor with secret masking and `${name}` placeholders filled from Personal data values. Connector cards show the last health check, MCP protocol/server version and OAuth token state, with recovery steps for revoked tokens or changed auth requirements. Tools can be searched and managed with bulk actions (allow read-only, ask for writes, block all) and per-tool Allow, Ask, Block or Disable; disabled tools are hidden from the AI.
- Ask AI RAG plugin: adds Auto, Normal text search and Vector search RAG modes to Ask AI on PDFs, video captions and MCP connector tool results. Normal search ranks passages locally without extra network calls. Vector search embeds chunks with an optional embedding model and retrieves the closest passages with page/timestamp or connector/tool citations; the index is kept in memory only. Auto uses vector search when an embedding model is ready and falls back to text search when it is missing or fails. With the plugin enabled, the AI can call `mcp_rag_search` to retrieve cited passages from one allowed connector tool result after asking for permission.
- Video & audio plugin: keeps the browser's default video and audio controls by default and adds a small settings button beside each video. Open it to switch to a full custom player (play/pause, seek, volume, speed 0.25x to 3x, loop, picture-in-picture and fullscreen) or use download, copy link and media links while keeping the default player; the choice is remembered. Media links are extracted from the page, performance entries, scripts and network responses, including HLS (`.m3u8`) and DASH (`.mpd`) streams, and downloads use the browser's download manager.
- Official plugins now cover Back to top, Video speed, Dark pages, Video & audio and Ask AI RAG. All are optional, bundled with the app, work offline, and can be disabled or removed like any other extension. They run in normal tabs only.

**Fixes**
- MCP Registry discovery search no longer closes the app on unexpected replies or link/engine errors: results are sanitized and capped, malformed entries are skipped, and any search failure is shown as a message instead of crashing.
- Official plugins no longer cause the extension on/off switch to flip repeatedly: their private-browsing permission is fixed to off in the manifest, and extension list refreshes no longer revoke private permission and reload bundled add-ons in a loop.

**Known limits**
- MCP connectors support only remote Streamable HTTP over HTTPS. OAuth sign-in works for services that support dynamic client registration; some OAuth services still need a PAT or API key entered as a header.
- Vector search sends the document or chunk text and your question to your embedding provider. Embedding models must be configured under Settings > AI settings > Providers & models; missing or failing models are reported clearly, and Auto falls back to normal text search.
- `mcp_rag_search` asks for permission each time and retrieves one allowed connector tool result per request.
- Video media-link extraction may not find every protected or dynamically generated stream.
- Because the Android application ID changed to `app.taskgecko`, data from older installs is not migrated automatically.

See the README and PRIVACY pages in the repository for details.
