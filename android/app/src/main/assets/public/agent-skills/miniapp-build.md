# Skill: Forge mini-app implementation (offline v1)

Use for every standalone Forge mini-app build or reforge. This skill is task guidance, not permission to invent host APIs or weaken Forge safety.

## Scope and output
- Build the smallest complete app that satisfies the user's request. Do the core user flow first; skip unrequested features.
- Return Forge's exact JSON contract: `title`, `summary`, `message`, and one complete `html` document. No fences, patch, or explanation. Escape the HTML correctly as a JSON string.
- For a reforge, preserve the existing app's purpose, identity, screens, working behavior, and state keys. Change only what the user requested plus necessary Forge compatibility.

## Mini-app structure
- One standalone document; inline CSS and plain JavaScript. No external URLs, imports, CDNs, packages, build tools, or network unless explicitly requested and appropriate.
- Mobile-first viewport, semantic elements, associated labels, readable contrast, large touch controls, and visible empty, success, and validation states.
- Use only documented `window.ForgeHost` (`window.forge`) APIs when needed. Do not guess methods. APIs are async: await and catch errors. Check/request permission before sensitive features; explain denial and offer settings. Keep side effects behind an explicit user tap and confirmation where destructive.
- Prefer `ForgeHost.storage`/`ForgeHost.state` for app data; iframe `localStorage` may be unavailable. Guard storage reads/writes, validate parsed data, and let the app work without persistence if storage fails.
- Do not add login, external APIs, or background behavior unless asked.

## Implementation discipline
1. Translate the brief into a few visible controls and observable outcomes.
2. Use simple functions, stable IDs, and one clear source of truth for state. Render from state after changes.
3. Validate empty/non-finite/out-of-range values; show in-page errors rather than repeated alerts.
4. Ensure every visible control works; do not seed demo records, use placeholder buttons, or claim unimplemented behavior.
5. Never put user-provided text into `innerHTML`; create elements and assign `textContent`.
6. Check all referenced IDs, functions, event handlers, state transitions, and every requested flow. Check tags, braces, and complete JSON/HTML before returning.
7. Keep output concise enough to complete. If necessary simplify styling, not required functionality; state any unavoidable omission honestly in `message`.