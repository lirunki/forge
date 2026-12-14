package com.forge.live;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.os.Build;
import android.media.AudioTrack;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.DataChannel;
import org.webrtc.audio.AudioDeviceModule;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.audio.JavaAudioDeviceModule;

/** Native realtime voice transport. Provider keys are AES-GCM encrypted with an Android Keystore key. */
@CapacitorPlugin(name = "RealtimeVoice", permissions = {@Permission(alias = "bluetooth", strings = {"android.permission.BLUETOOTH_CONNECT"})})
public class RealtimeVoicePlugin extends Plugin {
    private static final String PREFS = "forge_realtime_voice_v1";
    private static final String KEY_ALIAS = "forge_realtime_voice_key_v1";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService audioWriter = Executors.newSingleThreadExecutor();
    private final OkHttpClient http = new OkHttpClient.Builder().build();
    private volatile WebSocket socket;
    private volatile PeerConnectionFactory factory;
    private volatile PeerConnection peer;
    private volatile DataChannel dataChannel;
    private volatile org.webrtc.AudioTrack remoteAudioTrack;
    private volatile org.webrtc.AudioTrack localAudioTrack;
    private volatile AudioSource localAudioSource;
    private volatile AudioDeviceModule audioDeviceModule;
    private volatile android.media.AudioTrack pcmPlayer;
    private volatile String provider = "";
    private volatile String voice = "";
    private volatile String model = "";
    private volatile boolean connected = false;
    private volatile boolean starting = false;
    private volatile boolean voiceForegroundServiceStarted = false;
    private volatile android.media.AudioFocusRequest voiceAudioFocusRequest;
    private volatile boolean voiceAudioFocusGranted = false;
    private final android.media.AudioManager.OnAudioFocusChangeListener voiceAudioFocusListener = change -> {
        android.media.AudioTrack track = pcmPlayer;
        if (change == android.media.AudioManager.AUDIOFOCUS_GAIN) {
            voiceAudioFocusGranted = true;
            if (track != null) try { track.play(); } catch (Exception ignored) {}
        } else if (change == android.media.AudioManager.AUDIOFOCUS_LOSS || change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            voiceAudioFocusGranted = false;
            if (track != null) try { track.pause(); } catch (Exception ignored) {}
        }
    };
    private volatile PluginCall pendingBluetoothStartCall;
    private volatile int pcmRate = 24000;
    private volatile int sessionPcmRate = 24000;
    private volatile String outputRoute = AudioRouteHelper.ROUTE_COMMUNICATION;
    private volatile String openAiTransport = "webrtc";
    private volatile String sessionInstructions = "";
    private volatile JSONArray sessionTools = new JSONArray();
    private volatile boolean cameraToolEnabled = false;
    private volatile String cameraToolFacing = "back";
    private volatile int cameraToolMaxWidth = 768;
    private volatile String lastAudioItemId = "";
    private volatile int lastAudioContentIndex = 0;
    private volatile long lastPlaybackBaseFrames = 0L;
    private volatile double lastPlaybackLevel = 0d;
    private volatile long lastPlaybackLevelAt = 0L;
    private final AtomicBoolean iceNegotiationStarted = new AtomicBoolean(false);
    private volatile String pendingSdp;
    private volatile JSONObject pendingSession;
    private volatile String pendingKey;
    private final java.util.concurrent.ConcurrentHashMap<String, JSONObject> pendingToolCalls = new java.util.concurrent.ConcurrentHashMap<>();

    private android.content.SharedPreferences globalCredentials() {
        return getContext().getApplicationContext().getSharedPreferences("forge_global_store_v1", android.content.Context.MODE_PRIVATE);
    }

    private String storedCredential(String providerId) {
        android.content.SharedPreferences global = globalCredentials();
        String name = "realtime_voice_api_key_" + providerId;
        String packed = global.getString(name, null);
        if (packed != null) return packed;
        android.content.SharedPreferences legacy = getContext().getSharedPreferences(PREFS, 0);
        packed = legacy.getString("key_" + providerId, null);
        if (packed != null) {
            global.edit().putString(name, packed).apply();
            legacy.edit().remove("key_" + providerId).apply();
        }
        return packed;
    }

    @PluginMethod public void setApiKey(PluginCall call) {
        String p = normalizeProvider(call.getString("provider", ""));
        String key = call.getString("apiKey", "");
        if (p.isEmpty() || key == null || key.trim().isEmpty()) { call.reject("provider and apiKey are required"); return; }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey());
            byte[] nonce = cipher.getIV();
            byte[] encrypted = cipher.doFinal(key.trim().getBytes(StandardCharsets.UTF_8));
            String packed = Base64.encodeToString(nonce, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP);
            android.content.SharedPreferences global = globalCredentials();
            global.edit().putString("realtime_voice_api_key_" + p, packed).apply();
            getContext().getSharedPreferences(PREFS, 0).edit().remove("key_" + p).apply();
            JSObject result = new JSObject(); result.put("saved", true); result.put("provider", p); result.put("storage", "forge_global_store"); call.resolve(result);
        } catch (Exception e) { call.reject("Could not store provider key securely: " + safeMessage(e), e); }
    }

    @PluginMethod public void setConfiguredApiKey(PluginCall call) {
        String p = normalizeProvider(call.getString("provider", ""));
        if (p.isEmpty()) { call.reject("provider must be openai or xai"); return; }
        String key = call.getString("apiKey", "");
        if (key == null || key.trim().isEmpty()) { call.reject("Configured Forge AI key is empty"); return; }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey());
            byte[] nonce = cipher.getIV();
            byte[] encrypted = cipher.doFinal(key.trim().getBytes(StandardCharsets.UTF_8));
            String packed = Base64.encodeToString(nonce, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP);
            globalCredentials().edit().putString("realtime_voice_api_key_" + p, packed).apply();
            JSObject result = new JSObject(); result.put("saved", true); result.put("provider", p); result.put("source", "forge_ai_settings"); call.resolve(result);
        } catch (Exception e) { call.reject("Could not import Forge AI credential securely: " + safeMessage(e), e); }
    }

    @PluginMethod public void hasApiKey(PluginCall call) {
        String p = normalizeProvider(call.getString("provider", ""));
        if (p.isEmpty()) { call.reject("provider must be openai or xai"); return; }
        boolean configured = storedCredential(p) != null;
        JSObject o = new JSObject(); o.put("provider", p); o.put("configured", configured); call.resolve(o);
    }

    @PluginMethod public void removeApiKey(PluginCall call) {
        String p = normalizeProvider(call.getString("provider", ""));
        if (p.isEmpty()) { call.reject("provider must be openai or xai"); return; }
        storedCredential(p);
        globalCredentials().edit().remove("realtime_voice_api_key_" + p).apply();
        JSObject o = new JSObject(); o.put("removed", true); o.put("provider", p); call.resolve(o);
    }

    @PluginMethod public void listVoices(PluginCall call) {
        String p = normalizeProvider(call.getString("provider", ""));
        String key = readApiKey(p);
        if (p.isEmpty()) { call.reject("provider must be openai or xai"); return; }
        if (p.equals("openai")) {
            try {
                JSONArray voices = new JSONArray();
                for (String id : new String[]{"alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse", "marin", "cedar"}) voices.put(new JSONObject().put("id", id).put("name", id).put("label", id).put("providerId", id));
                call.resolve(new JSObject().put("provider", p).put("voices", voices).put("supported", true).put("source", "documented-static-list"));
            } catch (Exception e) { call.reject("Could not list OpenAI voices", e); }
            return;
        }
        if (key == null) {
            try { call.resolve(new JSObject().put("provider", p).put("voices", builtInXaiVoices()).put("supported", false).put("source", "fallback").put("warning", "No key configured; showing built-in voices")); }
            catch (Exception e) { call.reject("Could not list xAI voices", e); }
            return;
        }
        try {
            JSONArray normalized = builtInXaiVoices();
            call.resolve(new JSObject().put("provider", p).put("voices", normalized).put("supported", false).put("source", "built-in").put("warning", "xAI realtime exposes provider voice IDs; listing is not available through the voice session API"));
        } catch (Exception e) { call.reject("Could not list xAI voices", e); }
    }

    private static JSONArray builtInXaiVoices() throws Exception {
        JSONArray voices = new JSONArray();
        for (String[] item : new String[][]{{"ara", "Warm and friendly"}, {"eve", "Expressive"}, {"leo", "Authoritative"}, {"rex", "Confident and clear"}, {"sal", "Smooth and balanced"}}) voices.put(new JSONObject().put("id", item[0]).put("name", item[0]).put("label", item[0] + " — " + item[1]).put("providerId", item[0]));
        return voices;
    }

    @PluginMethod public void isAvailable(PluginCall call) { call.resolve(new JSObject().put("available", true).put("native", true).put("providers", new JSONArray().put("openai").put("xai")).put("transports", new JSObject().put("openai", new JSONArray().put("webrtc").put("websocket")).put("xai", "websocket")).put("outputRoutes", AudioRouteHelper.supportedRoutesArray()).put("outputs", AudioRouteHelper.listOutputDevices(getContext()))); }

    @PluginMethod public void listOutputs(PluginCall call) {
        JSObject o = new JSObject(); o.put("outputs", AudioRouteHelper.listOutputDevices(getContext())); o.put("supportedRoutes", AudioRouteHelper.supportedRoutesArray()); o.put("route", AudioRouteHelper.getStickyRoute()); o.put("applied", AudioRouteHelper.getLastApplied()); call.resolve(o);
    }

    @PluginMethod public void getStatus(PluginCall call) {
        JSObject o = new JSObject(); o.put("native", true); o.put("connected", connected); o.put("connecting", starting); o.put("provider", provider); o.put("outputRoute", outputRoute); o.put("outputs", AudioRouteHelper.listOutputDevices(getContext()));
        o.put("openaiConfigured", storedCredential("openai") != null);
        o.put("xaiConfigured", storedCredential("xai") != null); call.resolve(o);
    }

    @PluginMethod public void start(PluginCall call) {
        if (starting || connected) { call.reject("A realtime voice session is already active"); return; }
        String requestedRoute = AudioRouteHelper.normalize(call.getString("route", AudioRouteHelper.ROUTE_COMMUNICATION));
        if (AudioRouteHelper.ROUTE_BLUETOOTH.equals(requestedRoute) && Build.VERSION.SDK_INT >= 31 && getContext().checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingBluetoothStartCall = call;
            requestPermissionForAlias("bluetooth", call, "bluetoothStartPermCallback");
            return;
        }
        startSession(call);
    }

    @PermissionCallback
    private void bluetoothStartPermCallback(PluginCall call) {
        pendingBluetoothStartCall = null;
        if (Build.VERSION.SDK_INT >= 31 && getContext().checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            call.reject("Nearby devices permission is required to route voice to Bluetooth.");
            return;
        }
        startSession(call);
    }

    private void startSession(PluginCall call) {
        if (starting || connected) { call.reject("A realtime voice session is already active"); return; }
        String p = normalizeProvider(call.getString("provider", ""));
        String k = readApiKey(p);
        if (p.isEmpty() || k == null) { call.reject("Save an API key for the selected provider first"); return; }
        provider = p; voice = call.getString("voice", p.equals("xai") ? "eve" : "marin");
        sessionInstructions = call.getString("instructions", "You are a helpful voice assistant. Keep responses conversational and concise.");
        sessionTools = call.getArray("tools", new com.getcapacitor.JSArray());
        cameraToolEnabled = call.getBoolean("cameraToolEnabled", false);
        cameraToolFacing = "back"; // Per-call facing is chosen by the voice client and passed to camera.captureStill.
        cameraToolMaxWidth = Math.max(128, Math.min(1280, call.getInt("cameraMaxWidth", 768)));
        if (cameraToolEnabled && getContext().checkSelfPermission("android.permission.CAMERA") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            call.reject("Enable the room camera tool only after granting Forge camera permission in Kitchen Sink settings.");
            return;
        }
        model = call.getString("model", p.equals("xai") ? "grok-voice-latest" : "gpt-realtime-2.1");
        if (cameraToolEnabled) {
            try {
                sessionTools.put(new JSONObject().put("type", "function").put("name", "capture_room_image")
                    .put("description", "Capture one still from either the front or back camera. Choose front for the user/selfie view or back to inspect the room. The client uses the requested facing, opens a visible preview and captures automatically; wait for a tool result before describing the image.")
                    .put("parameters", new JSONObject().put("type", "object")
                        .put("properties", new JSONObject()
                            .put("facing", new JSONObject().put("type", "string").put("enum", new org.json.JSONArray().put("front").put("back")).put("description", "Choose front for user-facing view or back for room/surroundings"))
                            .put("reason", new JSONObject().put("type", "string").put("description", "Brief reason this image is useful")))
                        .put("required", new org.json.JSONArray().put("facing"))));
            } catch (Exception e) { call.reject("Could not configure the optional camera tool", e); return; }
        }
        String instructions = sessionInstructions;
        JSONArray tools = sessionTools;
        try {
            // A microphone FGS must be started while the activity is visible; this grants Android's
            // microphone capture policy to continue when the user backgrounds Forge during a call.
            RealtimeVoiceForegroundService.start(getContext());
            voiceForegroundServiceStarted = true;
        } catch (Exception e) {
            call.reject("Could not start the realtime voice foreground service: " + safeMessage(e), e);
            return;
        }
        starting = true; iceNegotiationStarted.set(false); pendingSdp = null; emit("status", new JSObject().put("state", "connecting").put("provider", p));
        outputRoute = AudioRouteHelper.normalize(call.getString("route", AudioRouteHelper.ROUTE_COMMUNICATION));
        String appliedRoute = AudioRouteHelper.apply(getContext(), outputRoute);
        requestVoiceAudioFocus();
        String routeWarning = AudioRouteHelper.getLastError();
        if (AudioRouteHelper.ROUTE_BLUETOOTH.equals(outputRoute) && AudioRouteHelper.ROUTE_BLUETOOTH.equals(appliedRoute) && routeWarning == null && AudioRouteHelper.findPreferredDevice(getContext(), outputRoute) == null) routeWarning = "Bluetooth output selected, but no connected Bluetooth audio device was found.";
        emit("route", new JSObject().put("route", outputRoute).put("applied", appliedRoute).put("warning", routeWarning == null ? "" : routeWarning));
        emit("status", new JSObject().put("state", "connecting").put("provider", p).put("transport", p.equals("openai") ? call.getString("transport", "webrtc") : "websocket"));
        if (p.equals("openai")) {
            openAiTransport = "websocket".equalsIgnoreCase(call.getString("transport", "webrtc")) ? "websocket" : "webrtc";
            if ("websocket".equals(openAiTransport)) startOpenAiWebSocket(k, instructions, tools);
            else startOpenAi(k, instructions, tools, call);
        } else startXai(k, instructions, tools, call);
        call.resolve(new JSObject().put("started", true).put("provider", p));
    }

    private void startXai(String key, String instructions, JSONArray tools, PluginCall call) {
        String url = "wss://api.x.ai/v1/realtime?model=" + encode(model);
        Request request = new Request.Builder().url(url).header("Authorization", "Bearer " + key).build();
        socket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                try {
                    JSONObject session = new JSONObject().put("voice", voice).put("instructions", instructions)
                        .put("audio", new JSONObject().put("input", new JSONObject().put("format", new JSONObject().put("type", "audio/pcm").put("rate", 24000)))
                            .put("output", new JSONObject().put("format", new JSONObject().put("type", "audio/pcm").put("rate", 24000))))
                        .put("turn_detection", new JSONObject().put("type", "server_vad"));
                    session.getJSONObject("audio").getJSONObject("input").put("transcription", new JSONObject().put("model", "grok-transcribe"));
                    session.getJSONObject("audio").getJSONObject("input").put("transport", "binary");
                    session.getJSONObject("audio").getJSONObject("output").put("transport", "binary");
                    sessionPcmRate = 24000; pcmRate = sessionPcmRate;
                    if (tools.length() > 0) session.put("tools", normalizeRealtimeTools(tools));
                    webSocket.send(new JSONObject().put("type", "session.update").put("session", session).toString());
                    pcmRate = 24000;
                } catch (Exception e) { fail("Could not configure xAI realtime: " + safeMessage(e)); }
            }
            @Override public void onMessage(WebSocket webSocket, String text) { handleProviderEvent(text); }
            @Override public void onMessage(WebSocket webSocket, okio.ByteString bytes) {
                byte[] pcm = bytes.toByteArray();
                emit("audio", new JSObject().put("provider", "xai").put("direction", "output").put("encoding", "pcm_s16le").put("sampleRate", sessionPcmRate).put("bytes", pcm.length).put("base64", Base64.encodeToString(pcm, Base64.NO_WRAP)));
                playPcm(pcm);
            }
            @Override public void onFailure(WebSocket webSocket, Throwable t, Response response) { fail("xAI realtime connection failed: " + safeMessage(t)); }
            @Override public void onClosed(WebSocket webSocket, int code, String reason) { boolean wasActive = connected || starting; connected = false; starting = false; if (wasActive) { stopInternal(); emit("status", new JSObject().put("state", "disconnected").put("reason", reason)); } }
        });
    }

    private void startOpenAiWebSocket(String key, String instructions, JSONArray tools) {
        // GA Realtime API requires omitting obsolete beta negotiation headers.
        Request request = new Request.Builder().url("wss://api.openai.com/v1/realtime?model=" + encode(model))
            .header("Authorization", "Bearer " + key).build();
        socket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                try {
                    JSONObject audio = new JSONObject().put("input", new JSONObject()
                        .put("format", new JSONObject().put("type", "audio/pcm").put("rate", 24000))
                        .put("transcription", new JSONObject().put("model", "gpt-4o-mini-transcribe"))
                        .put("turn_detection", new JSONObject().put("type", "server_vad")))
                        .put("output", new JSONObject().put("format", new JSONObject().put("type", "audio/pcm").put("rate", 24000)).put("voice", voice));
                    JSONObject session = new JSONObject().put("type", "realtime").put("model", model).put("instructions", instructions).put("output_modalities", new JSONArray().put("audio")).put("audio", audio);
                    if (tools.length() > 0) session.put("tools", normalizeRealtimeTools(tools)).put("tool_choice", "auto");
                    sessionPcmRate = 24000; pcmRate = sessionPcmRate;
                    if (!webSocket.send(new JSONObject().put("type", "session.update").put("session", session).toString())) throw new Exception("Could not send OpenAI realtime session configuration");
                } catch (Exception e) { fail("Could not configure OpenAI realtime WebSocket: " + safeMessage(e)); }
            }
            @Override public void onMessage(WebSocket webSocket, String text) { handleProviderEvent(text); }
            @Override public void onFailure(WebSocket webSocket, Throwable t, Response response) { fail("OpenAI realtime WebSocket connection failed: " + safeMessage(t)); }
            @Override public void onClosed(WebSocket webSocket, int code, String reason) { boolean wasActive = connected || starting; connected = false; starting = false; if (wasActive) { stopInternal(); emit("status", new JSObject().put("state", "disconnected").put("reason", reason)); } }
        });
    }

    private void startOpenAi(String key, String instructions, JSONArray tools, PluginCall call) {
        worker.execute(() -> {
            try {
                initWebRtc();
                PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(Arrays.asList(
                    new PeerConnection.IceServer("stun:stun.l.google.com:19302")));
                config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
                peer = factory.createPeerConnection(config, new PeerConnection.Observer() {
                    @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
                    @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                        if (state == PeerConnection.IceConnectionState.CONNECTED || state == PeerConnection.IceConnectionState.COMPLETED) { connected = true; starting = false; emit("status", new JSObject().put("state", "connected").put("provider", "openai").put("transport", "webrtc").put("outputRoute", outputRoute)); }
                        else if (state == PeerConnection.IceConnectionState.FAILED || (state == PeerConnection.IceConnectionState.CLOSED && (starting || connected))) fail("OpenAI WebRTC connection " + state.name().toLowerCase(Locale.US));
                    }
                    @Override public void onIceConnectionReceivingChange(boolean b) {}
                    @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE) postPendingOpenAiOffer();
                    }
                    @Override public void onIceCandidate(IceCandidate candidate) {}
                    @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
                    @Override public void onAddStream(MediaStream stream) {}
                    @Override public void onRemoveStream(MediaStream stream) {}
                    @Override public void onDataChannel(DataChannel channel) { dataChannel = channel; observeDataChannel(channel); }
                    @Override public void onRenegotiationNeeded() {}
                    @Override public void onAddTrack(org.webrtc.RtpReceiver receiver, MediaStream[] streams) {
                        if (receiver.track() instanceof org.webrtc.AudioTrack) remoteAudioTrack = (org.webrtc.AudioTrack) receiver.track();
                    }
                });
                if (peer == null) throw new Exception("Could not create WebRTC peer connection");
                dataChannel = peer.createDataChannel("oai-events", new DataChannel.Init()); observeDataChannel(dataChannel);
                localAudioSource = factory.createAudioSource(new MediaConstraints());
                localAudioTrack = factory.createAudioTrack("forge-mic", localAudioSource);
                peer.addTrack(localAudioTrack, Arrays.asList("forge-voice"));
                JSONObject session = new JSONObject().put("type", "realtime").put("model", model).put("instructions", instructions)
                    .put("audio", new JSONObject().put("input", new JSONObject().put("transcription", new JSONObject().put("model", "gpt-4o-mini-transcribe")))
                        .put("output", new JSONObject().put("voice", voice)));
                if (tools.length() > 0) session.put("tools", normalizeRealtimeTools(tools)).put("tool_choice", "auto");
                createOffer(session, key);
            } catch (Exception e) { fail("OpenAI WebRTC setup failed: " + safeMessage(e)); }
        });
    }

    private JSONArray normalizeRealtimeTools(JSONArray tools) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.optJSONObject(i);
            if (tool == null) continue;
            JSONObject fn = tool.optJSONObject("function");
            if (fn == null) fn = tool;
            String name = fn.optString("name", "");
            if (name.isEmpty()) continue;
            out.put(new JSONObject().put("type", "function").put("name", name).put("description", fn.optString("description", ""))
                .put("parameters", fn.optJSONObject("parameters") == null ? new JSONObject().put("type", "object").put("properties", new JSONObject()) : fn.optJSONObject("parameters")));
        }
        return out;
    }

    private void initWebRtc() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(getContext()).createInitializationOptions());
        audioDeviceModule = JavaAudioDeviceModule.builder(getContext()).setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true).createAudioDeviceModule();
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(audioDeviceModule).createPeerConnectionFactory();
    }

    private void createOffer(JSONObject session, String key) {
        peer.createOffer(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription offer) {
                pendingSdp = offer.description; pendingSession = session; pendingKey = key;
                peer.setLocalDescription(new SdpObserver() {
                    @Override public void onSetSuccess() { postPendingOpenAiOffer(); }
                    @Override public void onSetFailure(String e) { fail("Could not set local WebRTC offer: " + e); }
                    @Override public void onCreateSuccess(SessionDescription d) {}
                    @Override public void onCreateFailure(String e) { fail(e); }
                }, offer);
            }
            @Override public void onSetSuccess() {}
            @Override public void onCreateFailure(String e) { fail("Could not create WebRTC offer: " + e); }
            @Override public void onSetFailure(String e) { fail(e); }
        }, new MediaConstraints());
    }

    private void postPendingOpenAiOffer() {
        if (peer == null || pendingSdp == null || peer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE || !iceNegotiationStarted.compareAndSet(false, true)) return;
        final String offerSdp = peer.getLocalDescription() != null ? peer.getLocalDescription().description : pendingSdp;
        final JSONObject session = pendingSession; final String key = pendingKey;
        worker.execute(() -> {
            try {
                RequestBody body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("sdp", offerSdp).addFormDataPart("session", session.toString()).build();
                Request request = new Request.Builder().url("https://api.openai.com/v1/realtime/calls").header("Authorization", "Bearer " + key).header("Accept", "application/sdp").post(body).build();
                try (Response response = http.newCall(request).execute()) {
                    String answer = response.body() != null ? response.body().string() : "";
                    if (!response.isSuccessful()) throw new Exception("OpenAI rejected WebRTC setup (HTTP " + response.code() + "): " + answer.substring(0, Math.min(400, answer.length())));
                    peer.setRemoteDescription(new SdpObserver() {
                        @Override public void onSetSuccess() { starting = false; if (outputRoute != null && !AudioRouteHelper.ROUTE_COMMUNICATION.equals(outputRoute) && !AudioRouteHelper.ROUTE_BLUETOOTH.equals(outputRoute)) AudioRouteHelper.apply(getContext(), outputRoute); }
                        @Override public void onSetFailure(String e) { fail("OpenAI SDP answer rejected: " + e); }
                        @Override public void onCreateSuccess(SessionDescription d) {}
                        @Override public void onCreateFailure(String e) { fail(e); }
                    }, new SessionDescription(SessionDescription.Type.ANSWER, answer));
                }
            } catch (Exception e) { fail("OpenAI session negotiation failed: " + safeMessage(e)); }
        });
    }

    private void observeDataChannel(DataChannel channel) {
        channel.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long amount) {}
            @Override public void onStateChange() { if (channel.state() == DataChannel.State.OPEN && "openai".equals(provider)) { connected = true; starting = false; emit("status", new JSObject().put("state", "connected").put("provider", "openai").put("transport", "webrtc").put("outputRoute", outputRoute)); } }
            @Override public void onMessage(DataChannel.Buffer buffer) {
                try { java.nio.ByteBuffer b = buffer.data; byte[] bytes = new byte[b.remaining()]; b.get(bytes); handleProviderEvent(new String(bytes, StandardCharsets.UTF_8)); }
                catch (Exception e) { emitError("Could not parse realtime data-channel event"); }
            }
        });
    }

    @PluginMethod public void setOutputRoute(PluginCall call) {
        if (!starting && !connected) { call.reject("Realtime voice session is not active"); return; }
        String raw = call.getString("route", call.getString("output", ""));
        if (raw == null || raw.trim().isEmpty()) { call.reject("route is required"); return; }
        String route = AudioRouteHelper.normalize(raw);
        if (!Arrays.asList(AudioRouteHelper.ROUTE_AUTO, AudioRouteHelper.ROUTE_DEFAULT, AudioRouteHelper.ROUTE_SPEAKER, AudioRouteHelper.ROUTE_EARPIECE, AudioRouteHelper.ROUTE_WIRED, AudioRouteHelper.ROUTE_BLUETOOTH, AudioRouteHelper.ROUTE_COMMUNICATION).contains(route)) { call.reject("Unsupported audio output route"); return; }
        if (routeNeedsBluetoothPermission(route) && Build.VERSION.SDK_INT >= 31 && getContext().checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissionForAlias("bluetooth", call, "bluetoothRoutePermCallback");
            return;
        }
        applyOutputRoute(call, route);
    }

    private static boolean routeNeedsBluetoothPermission(String route) {
        return AudioRouteHelper.ROUTE_BLUETOOTH.equals(route);
    }

    @PermissionCallback
    private void bluetoothRoutePermCallback(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 31 && getContext().checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            call.reject("Nearby devices permission is required to route voice to Bluetooth.");
            return;
        }
        String route = AudioRouteHelper.normalize(call.getString("route", call.getString("output", "bluetooth")));
        applyOutputRoute(call, route);
    }

    private void applyOutputRoute(PluginCall call, String route) {
        outputRoute = route;
        String applied = AudioRouteHelper.apply(getContext(), route);
        String trackWarning = AudioRouteHelper.getLastError();
        stopPcmPlayer();
        abandonVoiceAudioFocus();
        if (connected) requestVoiceAudioFocus();
        JSObject result = AudioRouteHelper.statusObject(getContext());
        result.put("ok", true); result.put("requested", route); result.put("applied", applied);
        boolean sticky = !Boolean.FALSE.equals(call.getBoolean("sticky", true));
        if (sticky) AudioRouteHelper.setSticky(route);
        else AudioRouteHelper.clearSticky(getContext());
        result.put("stickySet", sticky);
        String warning = trackWarning != null ? trackWarning : AudioRouteHelper.getLastError();
        if (warning != null) result.put("warning", warning);
        call.resolve(result);
        emit("route", new JSObject().put("route", route).put("applied", applied).put("warning", warning));
    }

    @PluginMethod public void sendAudio(PluginCall call) {
        String b64 = call.getString("base64", ""); int rate = call.getInt("sampleRate", 24000);
        try {
            byte[] pcm = Base64.decode(b64, Base64.DEFAULT);
            if (("xai".equals(provider) || ("openai".equals(provider) && "websocket".equals(openAiTransport))) && socket != null && connected) {
                if (rate != sessionPcmRate) pcm = resamplePcm(pcm, rate, sessionPcmRate);
                if ("openai".equals(provider)) socket.send(new JSONObject().put("type", "input_audio_buffer.append").put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP)).toString());
                else socket.send(okio.ByteString.of(pcm));
            } else if ("openai".equals(provider) && localAudioTrack != null && connected) {
                // OpenAI direct WebRTC sends live microphone from the native WebRTC audio device.
                // PCM event fallback is intentionally not looped into the track to avoid duplicates.
                call.resolve(new JSObject().put("sent", false).put("transport", "webrtc-audio-track")); return;
            } else { call.reject("Realtime voice is not connected"); return; }
            call.resolve(new JSObject().put("sent", true));
        } catch (Exception e) { call.reject("Could not send realtime audio: " + safeMessage(e), e); }
    }

    @PluginMethod public void sendText(PluginCall call) {
        String text = call.getString("text", ""); if (text == null || text.trim().isEmpty()) { call.reject("text is required"); return; }
        try {
            JSONObject item = new JSONObject().put("type", "conversation.item.create").put("item", new JSONObject().put("type", "message").put("role", "user").put("content", new JSONArray().put(new JSONObject().put("type", "input_text").put("text", text))));
            if (socket != null && connected && ("xai".equals(provider) || ("openai".equals(provider) && "websocket".equals(openAiTransport)))) { socket.send(item.toString()); socket.send(new JSONObject().put("type", "response.create").toString()); }
            else sendDataChannel(item.toString());
            call.resolve(new JSObject().put("sent", true));
        } catch (Exception e) { call.reject("Could not send text: " + safeMessage(e), e); }
    }

    /**
     * Sends a still image during a voice session. OpenAI Realtime accepts image input directly;
     * xAI Realtime does not document image input, so analyze it with xAI Responses then inject
     * the resulting visual context into the active speech-to-speech conversation.
     */
    @PluginMethod public void sendImage(PluginCall call) {
        String b64 = call.getString("base64", "");
        String mime = call.getString("mime", "image/jpeg");
        String prompt = call.getString("prompt", "Describe the important visible details in this image briefly.");
        boolean deferResponse = call.getBoolean("deferResponse", false);
        if (b64 == null || b64.trim().isEmpty()) { call.reject("Image data is empty"); return; }
        if (!"image/jpeg".equals(mime) && !"image/png".equals(mime) && !"image/webp".equals(mime)) { call.reject("Image must be JPEG, PNG, or WebP"); return; }
        if (b64.length() > 4_000_000) { call.reject("Image is too large for realtime voice context"); return; }
        boolean socketTransport = socket != null && connected && ("xai".equals(provider) || ("openai".equals(provider) && "websocket".equals(openAiTransport)));
        boolean openAiWebRtc = "openai".equals(provider) && connected && dataChannel != null && dataChannel.state() == DataChannel.State.OPEN;
        if (!socketTransport && !openAiWebRtc) { call.reject("A connected realtime voice session is required"); return; }
        final String clean = b64.replaceAll("\\s+", "").replaceFirst("^data:[^;]+;base64,", "");
        if (clean.isEmpty()) { call.reject("Image data is empty"); return; }
        final String dataUrl = "data:" + mime + ";base64," + clean;
        final String requestedPrompt = prompt.trim().isEmpty() ? "Describe the important visible details in this image briefly." : prompt.trim();
        if ("xai".equals(provider)) {
            worker.execute(() -> analyzeXaiImageAndInject(call, dataUrl, requestedPrompt, deferResponse));
            return;
        }
        try {
            JSONObject content = new JSONObject().put("type", "input_image").put("image_url", dataUrl);
            JSONObject item = new JSONObject().put("type", "conversation.item.create")
                .put("item", new JSONObject().put("type", "message").put("role", "user")
                    .put("content", new JSONArray().put(new JSONObject().put("type", "input_text").put("text", requestedPrompt)).put(content)));
            if (socketTransport) {
                if (!socket.send(item.toString())) throw new Exception("Realtime socket rejected the image event");
                if (!deferResponse && !socket.send(new JSONObject().put("type", "response.create").toString())) throw new Exception("Realtime socket rejected response.create");
            } else {
                sendDataChannel(item.toString());
                if (!deferResponse) sendDataChannel(new JSONObject().put("type", "response.create").toString());
            }
            call.resolve(new JSObject().put("sent", true).put("provider", "openai").put("transport", socketTransport ? "websocket" : "webrtc").put("mime", mime).put("imageBytes", clean.length() * 3L / 4L));
        } catch (Exception e) { call.reject("Could not send image to OpenAI Realtime: " + safeMessage(e), e); }
    }

    private void analyzeXaiImageAndInject(PluginCall call, String dataUrl, String prompt, boolean deferResponse) {
        try {
            String key = readApiKey("xai");
            if (key == null || key.isEmpty()) throw new Exception("No xAI API key is configured for image understanding");
            JSONArray content = new JSONArray()
                .put(new JSONObject().put("type", "input_image").put("image_url", dataUrl))
                .put(new JSONObject().put("type", "input_text").put("text", prompt));
            JSONObject body = new JSONObject().put("model", "grok-4.7")
                .put("input", new JSONArray().put(new JSONObject().put("role", "user").put("content", content)));
            Request request = new Request.Builder().url("https://api.x.ai/v1/responses")
                .header("Authorization", "Bearer " + key)
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), body.toString())).build();
            String visionText;
            try (Response response = http.newCall(request).execute()) {
                String raw = response.body() == null ? "" : response.body().string();
                if (!response.isSuccessful()) throw new Exception("xAI image analysis failed (HTTP " + response.code() + "): " + providerError(raw));
                visionText = extractResponsesText(new JSONObject(raw));
            }
            if (visionText.trim().isEmpty()) throw new Exception("xAI image analysis returned no description");
            WebSocket activeSocket = socket;
            if (!connected || activeSocket == null || !"xai".equals(provider)) throw new Exception("xAI voice session ended before image analysis completed");
            if (deferResponse) {
                call.resolve(new JSObject().put("sent", true).put("provider", "xai").put("transport", "responses-tool-result").put("imageBytes", dataUrl.length() * 3L / 4L).put("description", visionText));
                return;
            }
            String message = "Visual context from an image the user shared: " + visionText + "\n\nRespond naturally to the user's request using this visual context.";
            JSONObject item = new JSONObject().put("type", "conversation.item.create")
                .put("item", new JSONObject().put("type", "message").put("role", "user")
                    .put("content", new JSONArray().put(new JSONObject().put("type", "input_text").put("text", message))));
            if (!activeSocket.send(item.toString()) || !activeSocket.send(new JSONObject().put("type", "response.create").toString())) throw new Exception("Could not deliver xAI image description to the voice session");
            call.resolve(new JSObject().put("sent", true).put("provider", "xai").put("transport", "responses-to-realtime-text").put("imageBytes", dataUrl.length() * 3L / 4L).put("description", visionText));
        } catch (Exception e) { call.reject("Could not use image with xAI voice: " + safeMessage(e), e); }
    }

    private static String extractResponsesText(JSONObject response) {
        String direct = response.optString("output_text", "");
        if (!direct.isEmpty()) return direct;
        StringBuilder text = new StringBuilder();
        JSONArray output = response.optJSONArray("output");
        if (output == null) return "";
        for (int i = 0; i < output.length(); i++) {
            JSONObject item = output.optJSONObject(i);
            JSONArray parts = item == null ? null : item.optJSONArray("content");
            if (parts == null) continue;
            for (int j = 0; j < parts.length(); j++) {
                JSONObject part = parts.optJSONObject(j);
                if (part != null && ("output_text".equals(part.optString("type")) || "text".equals(part.optString("type")))) {
                    if (text.length() > 0) text.append("\n");
                    text.append(part.optString("text", ""));
                }
            }
        }
        return text.toString();
    }

    private static String providerError(String raw) {
        try { JSONObject error = new JSONObject(raw).optJSONObject("error"); if (error != null) return error.optString("message", "request rejected"); } catch (Exception ignored) {}
        return "request rejected";
    }

    @PluginMethod public void sendToolResult(PluginCall call) {
        String callId = call.getString("callId", ""), result = call.getString("result", "{}");
        if (callId.isEmpty()) { call.reject("callId is required"); return; }
        try {
            JSONObject output = new JSONObject().put("type", "function_call_output").put("call_id", callId).put("output", result);
            JSONObject item = new JSONObject().put("type", "conversation.item.create").put("item", output);
            boolean socketTransport = socket != null && connected && ("xai".equals(provider) || ("openai".equals(provider) && "websocket".equals(openAiTransport)));
            if (socketTransport) socket.send(item.toString()); else sendDataChannel(item.toString());
            if (socketTransport) socket.send(new JSONObject().put("type", "response.create").toString()); else sendDataChannel(new JSONObject().put("type", "response.create").toString());
            call.resolve(new JSObject().put("sent", true));
        } catch (Exception e) { call.reject("Could not send tool result: " + safeMessage(e), e); }
    }

    @PluginMethod public void stop(PluginCall call) { stopInternal(); call.resolve(new JSObject().put("stopped", true)); }

    private void stopInternal() {
        starting = false; connected = false; pendingToolCalls.clear(); iceNegotiationStarted.set(false); pendingSdp = null; pendingSession = null; pendingKey = null;
        try { if (socket != null) socket.close(1000, "session ended"); } catch (Exception ignored) {} socket = null;
        try { if (dataChannel != null) dataChannel.close(); } catch (Exception ignored) {} dataChannel = null;
        try { if (peer != null) peer.close(); } catch (Exception ignored) {} peer = null;
        try { if (localAudioTrack != null) localAudioTrack.dispose(); } catch (Exception ignored) {} localAudioTrack = null;
        try { if (remoteAudioTrack != null) remoteAudioTrack.setEnabled(false); } catch (Exception ignored) {} remoteAudioTrack = null;
        try { if (localAudioSource != null) localAudioSource.dispose(); } catch (Exception ignored) {} localAudioSource = null;
        try { if (factory != null) factory.dispose(); } catch (Exception ignored) {} factory = null;
        try { if (audioDeviceModule != null) audioDeviceModule.release(); } catch (Exception ignored) {} audioDeviceModule = null;
        stopPcmPlayer(); abandonVoiceAudioFocus(); AudioRouteHelper.restore(getContext());
        if (voiceForegroundServiceStarted) { RealtimeVoiceForegroundService.stop(getContext()); voiceForegroundServiceStarted = false; }
        emit("status", new JSObject().put("state", "disconnected").put("provider", provider).put("transport", "openai".equals(provider) ? openAiTransport : "websocket"));
    }

    private void handleProviderEvent(String raw) {
        try {
            JSONObject event = new JSONObject(raw); String type = event.optString("type", "unknown");
            if ("session.updated".equals(type) && "openai".equals(provider) && "websocket".equals(openAiTransport)) {
                connected = true; starting = false;
                emit("status", new JSObject().put("state", "connected").put("provider", provider).put("transport", "websocket").put("outputRoute", outputRoute));
            }
            if ("xai.ready".equals(type) || ("session.created".equals(type) && "xai".equals(provider))) { connected = true; starting = false; emit("status", new JSObject().put("state", "connected").put("provider", provider).put("transport", "websocket").put("outputRoute", outputRoute)); }
            if (("response.output_audio.delta".equals(type) || "response.audio.delta".equals(type)) && ("xai".equals(provider) || ("openai".equals(provider) && "websocket".equals(openAiTransport)))) {
                String audio = event.optString("delta", "");
                if (!audio.isEmpty()) {
                    String audioItemId = event.optString("item_id", lastAudioItemId);
                    if (!audioItemId.isEmpty() && !audioItemId.equals(lastAudioItemId)) lastPlaybackBaseFrames = playbackHeadFrames();
                    lastAudioItemId = audioItemId;
                    lastAudioContentIndex = event.optInt("content_index", lastAudioContentIndex);
                    emit("audio", new JSObject().put("provider", provider).put("direction", "output").put("encoding", "pcm_s16le").put("sampleRate", sessionPcmRate).put("base64", audio));
                    playPcm(audio);
                }
            }
            if (type.equals("response.output_audio.done")) emit("audio", new JSObject().put("provider", provider).put("direction", "output").put("state", "finished").put("encoding", "websocket".equals(openAiTransport) && "openai".equals(provider) ? "pcm_s16le" : "webrtc"));
            if (type.contains("transcription") || type.contains("transcript") || type.contains("text")) {
                String text = event.optString("transcript", event.optString("text", event.optString("delta", "")));
                String role = type.contains("input_audio") ? "user" : "assistant";
                boolean done = type.endsWith(".completed") || type.endsWith(".done");
                String itemId = event.optString("item_id", "");
                if (type.endsWith(".delta") || type.endsWith(".updated")) emit("transcript", new JSObject().put("provider", provider).put("role", role).put("text", text).put("final", false).put("itemId", itemId).put("eventType", type));
                else if (done) emit("transcript", new JSObject().put("provider", provider).put("role", role).put("text", text).put("final", true).put("itemId", itemId).put("eventType", type));
            }
            if (type.equals("response.output_item.added") || type.equals("response.output_item.done")) {
                JSONObject item = event.optJSONObject("item");
                if (item != null && item.optString("type", "").equals("function_call")) {
                    String callId = item.optString("call_id", "");
                    if (!callId.isEmpty()) pendingToolCalls.put(callId, item);
                }
            }
            if (type.equals("response.function_call_arguments.done")) {
                JSONObject item = event.optJSONObject("item");
                String callId = event.optString("call_id", item == null ? "" : item.optString("call_id", ""));
                JSONObject known = callId.isEmpty() ? null : pendingToolCalls.remove(callId);
                String name = event.optString("name", item == null ? "" : item.optString("name", known == null ? "" : known.optString("name", "")));
                if (name.isEmpty() && known != null) name = known.optString("name", "");
                String arguments = event.optString("arguments", item == null ? "{}" : item.optString("arguments", "{}"));
                if (!name.isEmpty() && !callId.isEmpty()) emit("tool_call", new JSObject().put("provider", provider).put("name", name).put("callId", callId).put("arguments", arguments).put("eventType", type));
            }
            if (type.equals("response.done") || type.equals("input_audio_buffer.speech_started") || type.equals("input_audio_buffer.speech_stopped")) emit("event", new JSObject().put("provider", provider).put("event", event));
            if (type.equals("input_audio_buffer.speech_started")) {
                if ("openai".equals(provider) && "websocket".equals(openAiTransport)) {
                    long heardMs = playbackQueuedDurationMs();
                    stopPcmPlayer();
                    if (!lastAudioItemId.isEmpty() && socket != null) socket.send(new JSONObject().put("type", "conversation.item.truncate").put("item_id", lastAudioItemId).put("content_index", lastAudioContentIndex).put("audio_end_ms", heardMs).toString());
                }
                emit("status", new JSObject().put("state", "listening").put("provider", provider).put("transport", openAiTransport));
            }
            if (type.equals("response.created")) emit("event", new JSObject().put("provider", provider).put("event", event));
            if ((type.equals("response.created") || type.equals("response.output_audio.started")) && "xai".equals(provider)) emit("event", new JSObject().put("provider", provider).put("event", event));
            if ("error".equals(type)) emitError(event.optJSONObject("error") != null ? event.optJSONObject("error").optString("message", "Realtime provider error") : "Realtime provider error");
        } catch (Exception e) { emitError("Invalid realtime event"); }
    }

    private void playPcm(String b64) {
        try { playPcm(Base64.decode(b64, Base64.DEFAULT)); }
        catch (Exception e) { emitError("Invalid realtime audio: " + safeMessage(e)); }
    }
    private void playPcm(byte[] data) {
        if (data == null || data.length == 0) return;
        final byte[] chunk = data;
        audioWriter.execute(() -> {
            try {
                synchronized (RealtimeVoicePlugin.this) {
                    if (pcmPlayer == null) {
                        int min = AudioTrack.getMinBufferSize(pcmRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                        if (min <= 0) throw new Exception("Unsupported realtime PCM audio format");
                        pcmPlayer = new android.media.AudioTrack.Builder().setAudioAttributes(AudioRouteHelper.attributesForRoute(outputRoute))
                            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(pcmRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                            .setBufferSizeInBytes(Math.max(min * 2, 8192)).setTransferMode(AudioTrack.MODE_STREAM).build();
                        if (Build.VERSION.SDK_INT >= 23) {
                            android.media.AudioTrack currentPlayer = pcmPlayer;
                            AudioDeviceInfo preferred = AudioRouteHelper.findPreferredDevice(getContext(), outputRoute);
                            if (preferred != null && !currentPlayer.setPreferredDevice(preferred)) emit("route", new JSObject().put("route", outputRoute).put("warning", "AudioTrack could not bind the selected output; Android may use its default route"));
                        }
                        requestVoiceAudioFocus();
                        pcmPlayer.play();
                    }
                    if (pcmPlayer != null) {
                        if (Build.VERSION.SDK_INT >= 26 && voiceAudioFocusRequest != null && !voiceAudioFocusGranted) return;
                        pcmPlayer.write(chunk, 0, chunk.length, AudioTrack.WRITE_BLOCKING);
                        emitPlaybackLevel(chunk);
                    }
                }
            } catch (Exception e) { emitError("Realtime audio playback failed: " + safeMessage(e)); }
        });
    }
    private long playbackHeadFrames() { android.media.AudioTrack track = pcmPlayer; if (track == null) return 0L; try { return Integer.toUnsignedLong(track.getPlaybackHeadPosition()); } catch (Exception e) { return 0L; } }
    private long playbackQueuedDurationMs() { if (pcmRate <= 0) return 0L; return Math.max(0L, (playbackHeadFrames() - lastPlaybackBaseFrames) * 1000L / pcmRate); }
    private void emitPlaybackLevel(byte[] pcm) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastPlaybackLevelAt < 33L) return;
        lastPlaybackLevelAt = now;
        long sum = 0L; int count = pcm.length / 2;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            sum += (long) sample * sample;
        }
        double rms = count == 0 ? 0d : Math.sqrt((double) sum / count) / 32768d;
        double level = Math.max(0d, Math.min(1d, rms * 3.5d));
        lastPlaybackLevel = level;
        emit("playbackLevel", new JSObject().put("provider", provider).put("transport", "websocket").put("level", level).put("speaking", level > 0.012d).put("source", "played-pcm").put("timestampMs", now));
    }
    private void requestVoiceAudioFocus() {
        try {
            android.media.AudioManager manager = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            if (manager == null) return;
            android.media.AudioAttributes attributes = AudioRouteHelper.attributesForRoute(outputRoute);
            if (Build.VERSION.SDK_INT >= 26) {
                android.media.AudioFocusRequest existing = voiceAudioFocusRequest;
                if (existing != null) { manager.requestAudioFocus(existing); return; }
                android.media.AudioFocusRequest request = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes).setOnAudioFocusChangeListener(voiceAudioFocusListener).setWillPauseWhenDucked(true).build();
                int result = manager.requestAudioFocus(request);
                if (result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { voiceAudioFocusRequest = request; voiceAudioFocusGranted = true; }
                else emit("route", new JSObject().put("route", outputRoute).put("warning", "Android did not grant audio focus for voice playback."));
            } else {
                int result = manager.requestAudioFocus(voiceAudioFocusListener, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
                voiceAudioFocusGranted = result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                if (result != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) emit("route", new JSObject().put("route", outputRoute).put("warning", "Android did not grant audio focus for voice playback."));
            }
        } catch (Exception e) { emit("route", new JSObject().put("route", outputRoute).put("warning", "Could not request voice playback audio focus: " + safeMessage(e))); }
    }
    private void abandonVoiceAudioFocus() {
        try {
            android.media.AudioManager manager = (android.media.AudioManager) getContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            if (manager != null && Build.VERSION.SDK_INT >= 26 && voiceAudioFocusRequest != null) manager.abandonAudioFocusRequest(voiceAudioFocusRequest);
            else if (manager != null && Build.VERSION.SDK_INT < 26) manager.abandonAudioFocus(voiceAudioFocusListener);
            voiceAudioFocusRequest = null;
            voiceAudioFocusGranted = false;
        } catch (Exception ignored) {}
    }
    private void stopPcmPlayer() { synchronized (this) { try { if (pcmPlayer != null) { pcmPlayer.pause(); pcmPlayer.flush(); pcmPlayer.release(); } } catch (Exception ignored) {} pcmPlayer = null; } if (lastPlaybackLevel > 0d) { lastPlaybackLevel = 0d; emit("playbackLevel", new JSObject().put("provider", provider).put("level", 0).put("speaking", false).put("source", "playback-stopped")); } }
    private void sendDataChannel(String message) throws Exception { DataChannel dc = dataChannel; if (dc == null || dc.state() != DataChannel.State.OPEN) throw new Exception("Realtime data channel is not connected"); dc.send(new DataChannel.Buffer(java.nio.ByteBuffer.wrap(message.getBytes(StandardCharsets.UTF_8)), false)); }
    private void fail(String message) { starting = false; connected = false; if (voiceForegroundServiceStarted) { RealtimeVoiceForegroundService.stop(getContext()); voiceForegroundServiceStarted = false; } pendingToolCalls.clear(); try { if (socket != null) socket.close(1000, "session error"); } catch (Exception ignored) {} socket = null; try { if (peer != null) peer.close(); } catch (Exception ignored) {} peer = null; try { if (dataChannel != null) dataChannel.close(); } catch (Exception ignored) {} dataChannel = null; try { if (localAudioTrack != null) localAudioTrack.dispose(); } catch (Exception ignored) {} localAudioTrack = null; try { if (localAudioSource != null) localAudioSource.dispose(); } catch (Exception ignored) {} localAudioSource = null; try { if (factory != null) factory.dispose(); } catch (Exception ignored) {} factory = null; try { if (audioDeviceModule != null) audioDeviceModule.release(); } catch (Exception ignored) {} audioDeviceModule = null; stopPcmPlayer(); AudioRouteHelper.restore(getContext()); emitError(message); emit("status", new JSObject().put("state", "error").put("provider", provider)); }
    private void emitError(String message) { emit("error", new JSObject().put("provider", provider).put("message", message)); }
    private void emit(String type, JSObject data) { data.put("type", type); notifyListeners("event", data); }
    private static String normalizeProvider(String p) { if (p == null) return ""; p = p.trim().toLowerCase(Locale.US); return p.equals("openai") || p.equals("xai") ? p : ""; }
    private String readApiKey(String p) {
        if (p.isEmpty()) return null;
        try {
            String packed = storedCredential(p);
            if (packed == null) return null;
            String[] parts = packed.split(":", 2); Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, getOrCreateKeystoreKey(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.DEFAULT)));
            return new String(c.doFinal(Base64.decode(parts[1], Base64.DEFAULT)), StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
    }
    private SecretKey getOrCreateKeystoreKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); if (ks.containsAlias(KEY_ALIAS)) return (SecretKey) ks.getKey(KEY_ALIAS, null);
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build()); return kg.generateKey();
    }
    private static String encode(String s) { try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return "grok-voice-latest"; } }
    private static String safeMessage(Throwable t) { String m = t == null ? null : t.getMessage(); return m == null ? "unknown error" : m; }
    private static byte[] resamplePcm(byte[] in, int sourceRate, int targetRate) {
        if (sourceRate <= 0 || sourceRate == targetRate) return in;
        int srcSamples = in.length / 2;
        if (srcSamples == 0) return new byte[0];
        int outSamples = Math.max(1, (int) Math.round(srcSamples * (double) targetRate / sourceRate)); byte[] out = new byte[outSamples * 2];
        for (int i = 0; i < outSamples; i++) { double pos = i * sourceRate / (double) targetRate; int a = Math.min(srcSamples - 1, (int) pos), b = Math.min(srcSamples - 1, a + 1); double f = pos - a;
            int av = (short) ((in[a * 2] & 255) | (in[a * 2 + 1] << 8)), bv = (short) ((in[b * 2] & 255) | (in[b * 2 + 1] << 8)); int v = (int) Math.round(av + (bv - av) * f); out[i * 2] = (byte) v; out[i * 2 + 1] = (byte) (v >> 8); }
        return out;
    }
    @Override protected void handleOnDestroy() { stopInternal(); worker.shutdownNow(); audioWriter.shutdownNow(); super.handleOnDestroy(); }
}
