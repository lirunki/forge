# Forge Host API reference

> Canonical source: `forge/www/index.html` (the `SYSTEM_PROMPT` + `ForgeHost` bridge).
> This file is a human-readable mirror — regenerate from the host when the bridge changes.
> Version baseline: `2.7.125 / versionCode 275`.

`window.ForgeHost` (alias `window.forge`) is injected into every mini-app
iframe by the host before `ready`. **All host APIs are async (Promises).
Always `await` + `try/catch`.** Never invent other native bridges.

## Discovery

```js
ForgeHost.getAppInfo()                       // { id, title, summary }
ForgeHost.getCapabilities()                  // capability flags (see below)
ForgeHost.permissions.get()                  // current grant map
ForgeHost.permissions.request(alias)         // 'sms'|'contacts'|'phone'|'location'|'mic'|'camera'|'photos'|'notifications'
// One-shot permission packs (recommended UX):
await ForgeHost.permissions.requestPack('phone')   // sms+phone+contacts+location
await ForgeHost.permissions.requestPack('media')   // camera+photos+mic
await ForgeHost.permissions.requestPack('notify')  // notifications
await ForgeHost.permissions.requestPack('all')
await ForgeHost.permissions.requestPack({ features:['sms','mic','notifications'] })
// -> { ok, features, granted, denied, permissions, note }
await ForgeHost.permissions.packs()          // list pack ids
```

### Capability flags (`getCapabilities`)
`platform, native, appId, smsCompose, smsSend, smsRead, dial, call, contacts,
location, vibrate, maps, email, apps, listApps, listActivities, launch,
intents, tts, audioRoute, mic, micStream, liveTranslate, camera, fs, termux,
termuxExec, storage, secrets, events, files, share, shareFiles, tools,
webSearch, webFetch, ai, aiMultimodal, aiAttachments, aiProviderMenu,
aiProviders, aiProvider, aiProviderId, aiModel, aiProviderCount,
aiAvailableCount, keepAwake, permissions:{}`

## Lifecycle events (host → mini-app)

```js
ForgeHost.on('ready'|'resume'|'pause'|'destroy'|'notify'|'job'|'restored', (data) => { ... })
ForgeHost.off(event, fn)
```

State is preserved automatically on background:
- `pause` includes `{ preserve:true, statePreserved:true, automatic:true }`
- Host snapshots forms + optional `window.__forgePersist()`
- On next `ready`/`resume`, DOM inputs restore; `restored` event fires

```js
ForgeHost.state.get/set/remove/clear/getAll/save/restore
// Mark inputs: <input id="name" data-forge-persist> (or id/name). Skip passwords.
// Optional hooks: window.__forgePersist = () => ({...}); window.__forgeRestore = (data) => {}
// Prefer ForgeHost.state / storage over window.localStorage (unreliable in sandbox srcdoc).
```

## Storage & secrets

```js
// Per-app key/value storage (namespaced by library id — prefer over localStorage)
ForgeHost.storage.get/set/remove/list/clear/getAll
ForgeHost.app.storage.*                   // alias

// Secrets (per-app, separate from storage.list, lightly obfuscated at rest — NOT a hardware vault)
ForgeHost.secrets.get/set/remove/list/clear
// Use for API tokens the mini-app needs; never put host AI keys in HTML.
```

## Host AI (user's configured providers/keys — NEVER embed API keys in HTML)

```js
await ForgeHost.ai.isAvailable()           // { available, multimodal, provider, providerId, model, backend, providers, ... }
const menu = await ForgeHost.ai.listProviders()   // alias: ai.menu()
// menu = { providers:[{ id, label, model, available, backend, isDefault, isSelected }], selectedId, defaultId }
await ForgeHost.ai.getProvider()           // current selection for THIS mini-app
await ForgeHost.ai.setProvider('xai')      // persist per-app choice
await ForgeHost.ai.setProvider('default')  // reset to host default

// One-shot override (no setProvider needed):
await ForgeHost.ai.chat({ prompt:'…', providerId:'openai', model:'gpt-4o-mini' })
const { content } = await ForgeHost.ai.chat({ prompt: 'Summarize this' })

// Multimodal (OpenAI-style content parts):
await ForgeHost.ai.chat({
  messages: [{ role:'user', content:[
    { type:'text', text:'What is in this photo?' },
    { type:'image_url', image_url:{ url: shot.dataUrl } },
  ]}],
})

// Attachments helper — pass pick/camera results through; host classifies by MIME:
const attachments = [
  { type:'image', dataUrl: shot.dataUrl, mime:'image/jpeg' },
  { type:'file', name:'notes.txt', mime:'text/plain', base64: f.base64, dataUrl: f.dataUrl },
  f,  // full files.pick / camera result is OK
]
await ForgeHost.ai.chat({ prompt:'Describe these', attachments })
// ai.chatStream accepts the same attachments option.

// Token streaming (2.6.52): resolves to the full ai.chat result; onToken fires per delta
// Cancellable (2.6.54): pass an `id` and call ForgeHost.ai.cancel(id) to abort.
await ForgeHost.ai.chatStream({
  messages, tools,
  id: 'my-stream',           // optional; returned as r.id if omitted
  onToken: (delta, meta) => render(delta),     // optional
  onToolCall: (tool_calls, meta) => {},          // optional
  providerId, model,
})
// r.id is the stream id (use it to cancel if you did not pass one)
await ForgeHost.ai.cancel(r.id)   // aborts a running stream / agent / task

// Agent loop: schemas come from Forge's live registry, never caller-authored.
// Safe-only is the default. Presets: safe, web-research, selected, all.
const r = await ForgeHost.ai.agent({
  messages,
  tools: { preset: 'safe' }, // selected may name tools/groups; all is still risk-gated
  attachments,               // optional; same format/normalization as ai.chat
  maxRounds: 6,
  riskMax: 'safe',            // sensitive/danger require host opt-in; confirmation stays host-owned
  imageGeneration: { models: ['grok-imagine-image-2.0', 'grok-2-image'] }, // optional image_generate model fallback order
  id: 'my-agent',            // optional; cancellable via ai.cancel(id)
  onToken: t => render(t),   // optional (uses chatStream when provided)
  onToolCall: ({name,args}) => true,  // return false to veto this tool call
  onToolResult: ({name,result}) => {}, // optional result notification
  onRound: ({round, toolCalls}) => {},
})
// Attachments are associated with the latest user message in the agent's
// internal transcript and retained for tool-call follow-up rounds. The host
// does not append duplicate user messages; mini-apps need not resend them.
// Result also reports richAttachments, multimodal, attachments, images, files,
// and provider materialization stats.

// Task-oriented convenience wrapper over the SAME agent loop (no separate loop).
const taskId = 'research-' + Date.now();
const taskPromise = ForgeHost.ai.runTask({
  id: taskId,                    // supply an id to cancel while the call is pending
  task: 'Compare these products',
  instructions: 'Compare price, battery life, and warranty.',
  profile: 'auto',                 // auto | tiny | normal | advanced | large (alias)
  skills: ['web-research', 'report-writing'],
  workspace: { id: 'comparison' }, // optional; omit id to have Forge mint one
  context: { products: ['A', 'B'] }, // optional JSON-serializable context
  attachments,                   // optional; same contract as ai.agent
  tools: { preset: 'web-research' }, // or {preset:'selected', names:[...], groups:[...]} / {preset:'all'}
  riskMax: 'safe',               // default safe; sensitive/danger require host opt-in
  maxRounds: 8,
  onToken: delta => render(delta),
  onToolResult: ({name, result}) => showToolStatus(name, result),
});
// While taskPromise is pending (e.g. Stop button), call:
// ForgeHost.ai.cancel(taskId)
const taskResult = await taskPromise; // ai.agent result fields + taskId
// Result adds taskId, resolved profile, selected skills, guidanceVersion, and toolAccess.
// `auto` uses Forge's saved per-provider/model prompt profile (recommendation or
// normal default if unset). Live tools remain the only source of tool schemas.
// Bundled guidance v1 combines AGENT.md, profile markdown, and optional skills:
// web-research, document-analysis, and report-writing. `tools` is a registry-backed
// selection, never arbitrary caller-authored schemas. Presets: safe (default),
// web-research, selected, all. `selected` accepts names/groups; when both are set
// they intersect. Unknown names/groups reject. Schemas are filtered against live
// Forge capabilities and risk policy. Sensitive/danger access requires a host-owned
// per-run opt-in (prior per-app Always grants are honored); confirm/danger actions
// still use the host risk sheet, and native permission prompts remain authoritative.
// onToolCall can veto only; it cannot add tools or raise risk. Model-facing results
// are capped at 56,000 JSON characters; sensitive/danger results are redacted from
// mini-app event/history payloads. If workspace is enabled, the run also receives
// `task_run_script` — run a JS script (sandboxed Worker, no DOM/fetch) for complex
// computation with a direct workspace file API (api.readText/write/list/print);
// host tools are exposed as a secondary API via forge.tools.run, which keeps
// host policy/confirmation/permissions. The result also includes workspaceId, artifacts
// (path/mime/bytes/updatedAt), and artifactCount. `ai.workspace.list/read/clear`
// are scoped to this mini-app; workspace.read supports offset + limit up to
// 50,000 chars per call.
// Workspaces are virtual, in-memory for this host session, and never expose
// device paths. Limits: 200 files, 10 MiB/file, 64 MiB/workspace; the host session
// caps at 32 workspaces / 128 MiB. Process death clears all task workspaces.
const listing = await ForgeHost.ai.workspace.list({ workspaceId: taskResult.workspaceId });
const artifact = await ForgeHost.ai.workspace.read({ workspaceId: taskResult.workspaceId, path: 'report.md' });
await ForgeHost.ai.workspace.clear({ workspaceId: taskResult.workspaceId }); // explicit cleanup
// Input (task + instructions + context) is capped at 12,000 chars total; context
// objects must be JSON-serializable. Unknown profiles/skills reject clearly.
```

### Tool calling
```js
// const r = await ForgeHost.ai.chat({ messages, tools, providerId })
// if (r.tool_calls?.length) { run tools, push role:'tool', call ai.chat again }
```
- Gemini: `functionDeclarations` + `functionCall`/`functionResponse`
- OpenAI-compatible + xAI: `tools[]`/`tool_choice`; response includes `tool_calls`
- No Responses-API fallback on tool-calling turns

### TTS
```js
await ForgeHost.ai.tts({ text, voice:'eve', language:'en', mode:'cloud', play:true, route:'speaker' })
const audio = await ForgeHost.ai.tts({ text:'Hi', mode:'cloud', play:false }) // { dataUrl, base64, mime, engine }
await ForgeHost.ai.tts({ text:'Hi', mode:'native', lang:'en-US', route:'bluetooth' })            // device TTS
const vs = await ForgeHost.ai.listVoices()   // alias ai.voices({ source:'cloud'|'native'|'all' })
// vs.options = [{value:'eve', label:'eve — Energetic & upbeat'}, …]  ← use for <select>
// vs.ids / vs.labels / vs.list = string arrays (never objects)
```
Voices — xAI: `eve|ara|leo|rex|sal|luna…` (default `eve`); OpenAI-compat: `alloy|nova…` (default `alloy`). Audio routes: `default` = Android system output, `speaker` = phone loudspeaker, `phone`/`earpiece` = handset receiver (not Bluetooth), `bluetooth` = connected Bluetooth headphones/speaker, `wired` = wired/USB headset. Use `route:'bluetooth'` explicitly for Bluetooth. Browser `speechSynthesis` is not reliably routeable.

In ForgeChat-hosted standalone HTML, cloud TTS runs through the VM's configured xAI/OpenAI-compatible provider and keeps credentials server-side. Pass `engine:'local'` to use the VM's offline eSpeak NG engine instead; it does not call a third-party TTS provider and currently outputs WAV. eSpeak NG is a lightweight formant synthesizer, so its voice quality is more synthetic than neural cloud voices. Hosted exports also expose `ForgeHost.tts.getVoices({engine:'local'})` and `ForgeHost.tts.synthesizeToFile({text, path, engine:'local', ...})`; file synthesis stages audio in the private backend-agent workspace and returns `agentPath`, requiring the separate agent-access grant. The browser confirms before synthesis. This server path does not provide Android native TTS or `/sdcard` access.

### STT (Patch 2)
```js
await ForgeHost.ai.transcribe({ dataUrl: wav.dataUrl, language:'en' })
// -> { ok, text, transcript, provider, providerId, model, language }
// Direct Forge STT needs an STT-capable provider (OpenAI/Groq/xAI), not Gemini.
const wav = await ForgeHost.mic.record({ durationMs:2500, sampleRate:16000 })
await ForgeHost.ai.transcribe({ base64: chunk.base64, encoding:'pcm_s16le', sampleRate:16000, language:'en' })
// alias: ForgeHost.ai.stt(...)
```
In ForgeChat-hosted standalone HTML, owners can configure an app-specific provider allow-list and default from ForgeChat's Providers page. `ForgeHost.ai.listProviders()` returns only the app's allowed server providers and initializes to that default; `setProvider()` can switch only within the app allow-list. Chat, image, TTS, and transcription endpoints enforce the same server-side restriction. Existing apps without a saved provider selection retain the prior all-configured-provider behavior.

In ForgeChat-hosted standalone HTML, `ai.transcribe` posts audio to the authenticated same-origin ForgeChat endpoint and tries only operator-configured OpenAI-compatible STT providers (including Groq/xAI where configured); API keys remain on the server. The in-page approval prompt explains that audio is sent to the provider and may incur charges. Audio is limited to 12 MiB and Gemini/local Ollama are not used as STT providers. With `timestamps:true`, the result includes normalized `{text, start, end}` segments when the provider returns timestamps.

### Native realtime voice (Android)
```js
const voice = ForgeHost.realtimeVoice;
await voice.isAvailable() // { available, native, providers:['openai','xai'], transports }
await voice.hasApiKey({ provider:'openai' }) // { configured }
await voice.setApiKey({ provider:'openai'|'xai', apiKey }) // AES-GCM encrypted using Android Keystore; key remains on this device
await ForgeHost.permissions.request('mic')
ForgeHost.on('realtimeVoice.event', event => { /* typed status, transcript, tool_call, event, error */ })
await voice.start({ provider:'openai'|'xai', transport?:'webrtc'|'websocket', voice?, model?, instructions?, tools?, route? })
// OpenAI defaults to direct WebRTC; optional WebSocket sends PCM and uses ForgeHost.mic. xAI uses its realtime WebSocket and ForgeHost.mic PCM stream.
await ForgeHost.mic.startStream({ sampleRate:24000, chunkMs:100, aec:true, noiseSuppressor:true }) // xAI or OpenAI WebSocket input
ForgeHost.on('mic.pcm', ({base64,sampleRate}) => voice.sendAudio({base64,sampleRate})) // xAI/OpenAI WebSocket; OpenAI WebRTC captures microphone natively
ForgeHost.on('realtimeVoice.event', e => { if (e.type === 'playbackLevel') animateAvatar(e.level) }) // PCM websocket output level; WebRTC output level may be unavailable
await voice.sendText({ text })
await voice.sendToolResult({ callId, result: JSON.stringify(result) })
await ForgeHost.mic.stopStream(); await voice.stop()
await voice.removeApiKey({ provider:'openai' })
```
Provider differences remain explicit: OpenAI realtime has documented WebRTC signaling; xAI's published realtime transport is WebSocket (its WebRTC example requires a separate relay). Android keys are encrypted at rest but remain device credentials. Do not use this API from hosted/browser apps or embed long-lived keys in HTML.

### Live translate session (Patches 3–4)
```js
ForgeHost.on('live.partialTarget', d => console.log(d.text))
// events: live.status | live.level | live.partialSource | live.finalSource
//         live.partialTarget | live.finalTarget | live.error
//         live.flip | live.pause | live.resume   (Patch 4)
await ForgeHost.ai.liveTranslate.start({
  sourceLang:'auto', targetLang:'en', speak:true,
  chunkMs:250, windowMs:1400, route:'speaker',
  mode:'oneWay',          // 'oneWay' (default) | 'conversation'
  langA:'en', langB:'es',  // conversation mode: the two languages to flip between
  autoDetect:false,        // conversation: auto-detect spoken lang per segment (script heuristic)
})
await ForgeHost.ai.liveTranslate.status()
await ForgeHost.ai.liveTranslate.configure({ speak:false })
await ForgeHost.ai.liveTranslate.flip()      // swap source/target (conversation) or reverse (oneWay)
await ForgeHost.ai.liveTranslate.pause()     // suspend STT, keep mic warm
await ForgeHost.ai.liveTranslate.resume()
await ForgeHost.ai.liveTranslate.stop()
```
Needs STT provider (OpenAI/Groq/xAI). Caps: `getCapabilities().liveTranslate`.

**Conversation mode (Patch 4):** `mode:'conversation'` with `langA`/`langB` enables
bidirectional A↔B. `flip()` swaps direction; `autoDetect:true` auto-flips via
Unicode-script detection (works for distinct-script pairs like en↔zh, en↔ja, en↔ar,
en↔ru, en↔he, en↔hi, en↔ko; same-script pairs like en↔es use manual `flip()`).
`pause()`/`resume()` suspend STT while keeping the mic stream warm. `live.flip`
events carry `{ direction:'a2b'|'b2a', sourceLang, targetLang, auto, seq }`.

## Files (ALWAYS use ForgeHost — never `<input type=file>` in the iframe)

```js
await ForgeHost.files.isAvailable()
const f = await ForgeHost.files.pick({ accept:'image/*,application/pdf', multiple:false })
// single: { name, type, mime, size, base64, dataUrl, uri? } or null if cancelled
const many = await ForgeHost.files.pick({ accept:'*/*', multiple:true })  // array (maybe empty)
// Photos only (gallery): ForgeHost.camera.pickPhoto({ quality:85 })
```

## HTTP (native — bypasses WebView/iframe CORS)
```js
ForgeHost.http.get(url, headers?), ForgeHost.http.post(url, body, headers?)
const { dataUrl, mime, bytes } = await ForgeHost.http.getDataUrl(url, { maxBytes: 8*1024*1024 })
const { html, inlined, failed } = await ForgeHost.http.inlineHtml(llmHtml, { maxAssets: 16 })
// ALWAYS inlineHtml before putting LLM HTML with external images into an iframe/srcdoc.
```

## Clipboard / share / UI
```js
ForgeHost.clipboard.read() / write(text)
ForgeHost.contacts.list/find({query,regex,flags,limit})
ForgeHost.radio.getStatus()/set({wifi,bluetooth,gps,hotspot})/openSettings(which)
await ForgeHost.share.isAvailable()
await ForgeHost.share({ title:'Note', text:'Hello' })
await ForgeHost.share({ json: obj, name:'data.json' })
await ForgeHost.share.file({ name:'shot.jpg', mime:'image/jpeg', dataUrl })
```

## Notifications (channels + tap re-opens THIS mini-app with payload)
```js
await ForgeHost.notifications.requestPermission()
await ForgeHost.notify('Hello', { title:'Hi', channel:'alerts', data:{ orderId:1 } })
// channels: 'default' | 'alerts' | 'jobs'
await ForgeHost.notifications.show({ title, message, channel:'jobs', tag:'x', data })
await ForgeHost.notifications.cancel({ id }) / cancelAll()
ForgeHost.on('notify', (e) => { /* e.payload, e.tag */ })
```

## Background jobs / reminders (AlarmManager)
```js
await ForgeHost.jobs.isAvailable()            // { available, exact, minIntervalMs }
await ForgeHost.jobs.schedule({ inSeconds:3600, title:'Hydrate', text:'Drink water', data:{c:1} })
await ForgeHost.jobs.schedule({ atMs:Date.now()+60000, id:'once1', channel:'jobs' })
await ForgeHost.jobs.schedule({ type:'interval', intervalMs:3600000, title:'Hourly' }) // min 1 min
await ForgeHost.jobs.cancel('once1') / cancelAll() / list()
ForgeHost.on('job', (e) => { /* e.jobId, e.payload */ })
await ForgeHost.jobs.listPending()
```

## Phone / SMS / contacts / location
```js
ForgeHost.sms.compose(to, body)              // no perm — opens SMS app
await ForgeHost.permissions.request('sms')
ForgeHost.sms.send(to, body)                 // sms.read/send auto-request once if missing
ForgeHost.sms.read({limit, box, address})    // box: inbox|sent|all
ForgeHost.phone.dial(number)                 // no perm
ForgeHost.phone.call(number)
ForgeHost.contacts.list({limit, query})
ForgeHost.location.get()
ForgeHost.location.openMaps({latitude,longitude,query,label})
ForgeHost.email.compose({to,subject,body})
ForgeHost.device.info() / vibrate(ms) / openSettings()
```

## Apps / activities / intents
```js
const { apps, options } = await ForgeHost.apps.list({ query:'whatsapp', limit:100 })
await ForgeHost.apps.find('maps')
await ForgeHost.apps.get('com.whatsapp')
const { activities, options: acts } = await ForgeHost.apps.listActivities('com.whatsapp')
await ForgeHost.apps.resolve({ action:'android.intent.action.VIEW', data:'https://maps.google.com' })
await ForgeHost.apps.launch({ packageName:'com.whatsapp' })
await ForgeHost.apps.launch({ data:'https://wa.me/15551212?text=' + encodeURIComponent('Hi') })
await ForgeHost.apps.launch({ data:'geo:0,0?q=' + encodeURIComponent(addr) })
await ForgeHost.apps.launch({ data:'google.navigation:q=' + encodeURIComponent(addr) })
await ForgeHost.apps.launch({ action:'android.intent.action.SEND', type:'text/plain',
  packageName:'com.whatsapp', extras:{ 'android.intent.extra.TEXT':'Hello' } })
await ForgeHost.apps.launch({ data:url, chooser:true, chooserTitle:'Open with' })
// Aliases: apps.open / apps.startActivity / apps.openApp(pkg) / intent.launch(opts)
```
Prefer deep-link data URIs (wa.me, geo:, google.navigation:) over guessing activity class names. Never launch without a user gesture.

## Text-to-speech (on-device)
```js
await ForgeHost.tts.isAvailable()
await ForgeHost.tts.speak(text, { lang:'en-US', rate:1, pitch:1, wait:true, voice, route:'bluetooth' })
await ForgeHost.tts.stop()
await ForgeHost.tts.getVoices() / getLanguages() / setLanguage(lang)
```

## Microphone / WAV / PCM stream
```js
await ForgeHost.permissions.request('mic')
await ForgeHost.mic.listen({ lang:'en-US' })   // -> { transcript, alternatives }
await ForgeHost.mic.stop() / cancel()
await ForgeHost.mic.startRecord({ sampleRate:16000, maxMs:60000 })
const wav = await ForgeHost.mic.stopRecord()   // { format:'wav', mime, base64, dataUrl, durationMs, … }
await ForgeHost.mic.record({ durationMs:3000, sampleRate:16000 })  // convenience
// Continuous PCM stream:
ForgeHost.on('mic.pcm', ({ base64, sampleRate, channels, encoding, rms, seq, bytes, ts }) => { … })
ForgeHost.on('mic.streamStop', …) / ForgeHost.on('mic.streamError', …)
await ForgeHost.mic.startStream({ sampleRate:16000, chunkMs:250 })
await ForgeHost.mic.isStreaming()
await ForgeHost.mic.stopStream()
```

## Camera / QR
```js
await ForgeHost.permissions.request('camera')
const shot = await ForgeHost.camera.takePhoto({ quality:85, maxWidth:1920, facing:'back' })
// shot = { base64, dataUrl, format:'jpeg', width, height, bytes, path? }
const picked = await ForgeHost.camera.pickPhoto({ quality:85, maxWidth:1920 })
await ForgeHost.camera.isAvailable()
await ForgeHost.qr.requestPermission()
const r = await ForgeHost.qr.scan({ title:'Scan QR' })     // { text, format, cancelled? }
const r2 = await ForgeHost.qr.decodeImage({ dataUrl: shot.dataUrl })
await ForgeHost.barcode.scan()
```

## Filesystem
```js
// directory: 'documents' | 'data' | 'cache' | 'external' | 'externalStorage' (default documents)
await ForgeHost.fs.dirs()
await ForgeHost.fs.write(path, data, { directory, recursive, encoding? })
await ForgeHost.fs.read(path, { directory, encoding? })            // -> { data }
await ForgeHost.fs.writeBase64(path, b64, { directory })
await ForgeHost.fs.readBase64(path, { directory })
await ForgeHost.fs.append / mkdir / readdir / rm / stat / rename / uri
```

## Termux (if installed)
```js
await ForgeHost.termux.isAvailable()   // { installed, execSupported, bridge, flavor, agentRunning, home, prefix }
await ForgeHost.termux.open()
await ForgeHost.termux.streamFile(pickedFile.uri, '~/forge/apps/example/index.html', { mime: 'text/html', overwrite: true, mkdirs: true }) // streams atomically into $HOME
await ForgeHost.termux.run({ script:'echo hi > ~/forge_out.txt' })           // fire-and-forget
const r = await ForgeHost.termux.exec({ script:'python hello.py', timeoutMs:60000 })
// Optional large-file transfers: Forge performs them before the script,
// then deletes the temporary shared copies after termux.exec finishes.
const r = await ForgeHost.termux.exec({
  script: 'python process.py /tmp/' + pickedFile.name,
  timeoutMs: 120000
}, [
  { file: pickedFile, destination: '/tmp/' + pickedFile.name }
])
// r = { ok, stdout, stderr, exitCode, bridge, err?, errmsg? }
```
Google Play Termux has NO RUN_COMMAND; needs `forge-termux-agent` (localhost:8787). F-Droid/GitHub Termux: `allow-external-apps=true`. Prefer `termux.exec` when output is needed. Never run destructive scripts without an explicit user tap.

In a ForgeChat-hosted standalone export, a distinct optional Linux Docker agent may expose a limited `ForgeHost.termux` subset (`isAvailable`, `status`, `exec`, `run`, `readFile`, `writeFile`, `streamFile` with browser File/Blob). It does not use Android Termux. The ForgeChat owner must provision the agent and explicitly grant other users the separate high-trust Backend agent access permission. Commands run only in the isolated container, and the browser confirms commands/uploads. See `docs/standalone-export.md` and `server/deploy/linux-agent/README.md`.

## Keep awake / background
```js
await ForgeHost.keepAwake.start({ title, text })
await ForgeHost.keepAwake.stop()
```

## Audio output routing
```js
// User-facing routes: default|speaker|phone|bluetooth
// Compatibility aliases: auto|earpiece|wired|communication
await ForgeHost.audio.listOutputs()
await ForgeHost.audio.getRoute()
await ForgeHost.audio.setRoute('speaker')          // sticky
await ForgeHost.audio.clearRoute()
await ForgeHost.audio.play({ dataUrl, route:'default', wait:true })
await ForgeHost.audio.play({ dataUrl, route:'speaker'|'phone'|'bluetooth', wait:true })
await ForgeHost.audio.stop()
// per-utterance: ForgeHost.tts.speak(text, { route:'bluetooth' }) / ForgeHost.ai.tts({ …, route:'bluetooth' })
// Generated audio: ForgeHost.audio.play({ dataUrl, route:'bluetooth' })
// Android uses native routed playback; Bluetooth A2DP uses media output and
// SCO/BLE headsets use communication-device routing. Browser Audio is fallback only.
```

## Host LLM tools registry
See [`tools.md`](tools.md) for the full catalog. Summary:
```js
const { tools, catalog } = await ForgeHost.tools.list({ riskMax:'confirm' }) // safe by default when omitted
await ForgeHost.tools.run('web_search', { query:'…', limit:5 })
await ForgeHost.tools.run('web_fetch', { url, maxChars:12000 })
await ForgeHost.tools.run('get_location', {}, { riskMax:'sensitive' }) // host consent + native permission still apply
await ForgeHost.tools.call('apps.list', { query:'maps' })   // allowlisted bridge methods
const { hint } = await ForgeHost.tools.hint({ riskMax:'confirm' })  // system-prompt text
// aliases: ForgeHost.ai.tools.* · ForgeHost.web.search/fetch
```
Prefer `ForgeHost.ai.agent/runTask` for model-driven tool loops; schemas are selected from the live host registry. Presets are safe (default), web-research, selected names/groups, and all. Host capability filters, sensitive/danger opt-in, per-action confirmation, and native permissions remain authoritative. Use `tools.list/run` for explicit app-controlled calls; they also default to safe and cannot bypass host policy.

## Permission UX rules
- Request before sensitive APIs; on deny, show UI + button calling `device.openSettings()`.
- Prefer `sms.compose` / `phone.dial` over silent send/call unless user wants automation.
- Never SMS/call/Termux-run without an explicit user tap.
- Do not exfiltrate contacts/SMS/mic transcripts unless user asked.

## Mini-app contract recap
- One self-contained HTML document (inline CSS + JS). No external scripts/styles except if absolutely necessary.
- Beautiful, mobile-first UI. Large tap targets.
- `window.ForgeHost` (alias `window.forge`) is injected. NEVER invent other native bridges.
- No `alert()` spam; polished empty states; refine = full new html.
- No stealing host LLM API keys. If the mini-app needs AI, use `ForgeHost.ai.*` and offer a provider menu via `listProviders`/`setProvider`.
- JSON-escape the html string properly when returning from Forge-it.
- Normal `http://` and `https://` links in the Forge preview are routed through
  the host and opened in the system browser after a user click. Internal/hash,
  `mailto:`, and `tel:` links retain normal browser behavior.

## Agentic builder loop (host-internal, 2.7.8+)

Not a mini-app API — this is the host-side workspace mode for **Forge it** on
providers whose models handle tool loops well. Enabled per provider in AI
settings ("Allow agentic builder loop", stored in `localStorage
forge_agentic_loop_v1` keyed by provider id; default off).

Flow (classic single-shot JSON stays the default path):

1. Flag on → forge system prompt gains one short BUILD OPTION paragraph and
   round 1 registers exactly **one** tool: `read_loop_md`.
2. Model ignores it → round-1 content flows through the classic
   `extractJson` path unchanged (no second call).
3. Model calls it → `LOOP.md` (shipped as `www/LOOP.md` ≡ asset, fetched at
   runtime) is returned as the tool result and the full builder toolset is
   registered for subsequent rounds (max 24):
   - `fs_write` / `fs_edit` / `fs_read` / `fs_list` / `fs_delete` — workspace
     (200 files · 10 MB/file · 64 MB total; path-normalized). The workspace is
     **session-persistent**: it survives refine/Reforge turns for the same app
     (keyed by app id; cleared when a new Forge environment starts), so a
     follow-up turn reuses the prior files instead of re-seeding. `fs_edit`
     applies ordered exact-match `oldText→newText` replacements to an existing
     text file (each match must be unique and non-overlapping; fails atomically
     on a missing/non-unique/overlapping match).
   - `run_js` — sandboxed Web Worker (offline, no DOM, fetch/XHR neutered,
     10 s hard cap; `api.readText/readBase64/write/list/print`; writes land
     back in the workspace)
   - `gen_image` — provider image model (xAI Grok path) → `images/gen_N.png`
     in the workspace (max 6/build; big images downscaled to ≤768px at assembly)
   - `finish({title, summary, message, entry?})` — host-side assembly:
     inlines `<script src>`/`<link rel=stylesheet>` from the workspace and
     replaces `@asset("path")` tokens with data URLs → self-contained app
     (library/backup/AA-share runtime contract unchanged)

When the separate AI setting **Allow web research** is enabled for the active
provider (`localStorage` key `forge_builder_research_v1`), the post-opt-in
builder toolset also includes the read-only `web_search` and `web_fetch` tools.
Round 1 still exposes only `read_loop_md`; research tools are never exposed to
the classic path or when the research setting is off. `web_fetch` is limited to
http(s) URLs and bounded output.
5. Loop runs under the existing generation watchdog (extend/fail popup) and
   honors the max-output-tokens setting per round; every tool call is logged
   to the AI-tab console (`loop · <tool> …` lines).

Errors from tools return to the model as `{ok:false,error}`; exhaustion of
rounds without `finish` fails with guidance to simplify or turn the flag off.

**Reforge** uses the same loop when the flag is on: the workspace is seeded
with the existing app's `index.html` (only on a fresh workspace — subsequent
reforge turns reuse the accumulated files), the system prompt adds a BUILD
OPTION paragraph directing the model to preserve behavior then `finish`, and
a classic fallback (`built.classicRaw`) flows into the existing streaming
parse path unchanged.

## Easy-setup / turn-key catalog (remote-updatable)

The turn-key setup wizard (free AI providers + steps) is data-driven, not
hardcoded. `forge/www/turnkey-config.json` is the canonical catalog (committed
to git; also shipped as an Android asset). At boot `initSetupProviders()`
layers the available copies:

1. **compiled-in** — the `SETUP_PROVIDERS_BUILTIN` JS array in `index.html`
   (kept byte-equivalent to `turnkey-config.json` by `forge_check.sh`).
2. **cached remote** — a previously fetched copy of the git file in
   `localStorage` (`forge_turnkey_config_cache_v1`); overrides compiled-in.
3. **fresh remote** — `GET https://raw.githubusercontent.com/lirunki/forge/main/www/turnkey-config.json`
   (via `fetchWithTransientRetry`); on a valid payload it is cached and an
   open wizard re-renders with the new list.

This lets the turn-key options (free models, signup steps, provider blurb) be
updated without an app release — push `turnkey-config.json` to git and the
next boot picks it up. The remote payload is validated (`validateSetupConfigPayload`):
must be `{ providers: [...] }` (or a bare array), ≤ 50 entries, each with a
string `id`/`name`/`kind`; `builtin` entries need `providerId`, `custom`
entries need `custom.{slug,base}`; `badge` must be a known value. A malformed
or hostile remote file is rejected and the cache/compiled-in is used instead.
