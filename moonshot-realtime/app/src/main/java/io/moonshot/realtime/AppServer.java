package io.moonshot.realtime;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

final class AppServer implements AutoCloseable {
    static final class RequestRejected extends IOException {
        private static final long serialVersionUID = 1L;
        RequestRejected() { super("App Server rejected request"); }
    }
    private final Process process;
    final RequestJournal journal;
    private final BufferedWriter input;
    private final AtomicInteger socketSequence=new AtomicInteger();
    private static String timingId(JSONObject o,String key){
        String id=o==null?"":o.optString(key,"");
        return id.matches("[a-zA-Z0-9_.:-]{1,180}")?id:"";
    }
    private final AtomicInteger nextId = new AtomicInteger();
    private final ConcurrentHashMap<Integer, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    final CompletableFuture<JSONObject> ready;
    final long startedAt = SystemClock.elapsedRealtime();

    AppServer(Context context, BiConsumer<String, JSONObject> event) throws IOException {
        this(context, event, null);
    }

    AppServer(Context context, BiConsumer<String, JSONObject> event, java.util.function.Consumer<String> timing) throws IOException {
        journal=new RequestJournal(context);
        File state = context.getNoBackupFilesDir();
        File home = new File(state, "codex");
        File work = new File(state, "conversation");
        Files.createDirectories(home.toPath());
        Files.createDirectories(work.toPath());
        File ca = new File(context.getCacheDir(), "system-ca.pem");
        writeSystemCertificates(ca);
        File executable = new File(context.getApplicationInfo().nativeLibraryDir, "libcodex_app_server.so");
        if (!executable.canExecute()) throw new IOException("Embedded App Server is unavailable");
        boolean liveSearch = context.getResources().getBoolean(R.bool.diagnostic_cold_wake);
        ProcessBuilder builder = new ProcessBuilder(executable.getAbsolutePath(),
                "-c", "features.realtime_conversation=true",
                "-c", "features.apps=false", "-c", "features.plugins=false", "-c", "features.shell_tool=false",
                "-c", "features.multi_agent=false", "-c", "features.multi_agent_v2=false",
                "-c", "cli_auth_credentials_store=\"file\"", "-c", "forced_login_method=\"chatgpt\"",
                // The APK has no sibling codex-code-mode-host. Model metadata can override code_mode.
                "-c", "features.code_mode.enabled=false", "-c", "features.code_mode_host=false",
                "-c", "features.code_mode.direct_only_tool_namespaces=[\"web\"]",
                "-c", "features.apply_patch_freeform=false",
                "-c", liveSearch ? "web_search=\"live\"" : "web_search=\"disabled\"",
                "-c", "chatgpt_base_url=\"https://chatgpt.com/backend-api/\"",
                "-c", "experimental_realtime_ws_backend_prompt=\"\"",
                "-c", "realtime.session_type=\"conversational\"",
                "app-server", "--listen", "stdio://").directory(work);
        var environment = builder.environment();
        environment.clear();
        environment.put("HOME", state.getAbsolutePath());
        environment.put("CODEX_HOME", home.getAbsolutePath());
        environment.put("CODEX_SQLITE_HOME", home.getAbsolutePath());
        environment.put("TMPDIR", context.getCacheDir().getAbsolutePath());
        environment.put("PATH", "/system/bin");
        environment.put("SSL_CERT_FILE", ca.getAbsolutePath());
        environment.put("LD_LIBRARY_PATH", executable.getParent());
        environment.put("RUST_LOG", "off");
        environment.put("CODEX_SELF_EXE", executable.getAbsolutePath());
        environment.put("CODEX_INTERNAL_APP_SERVER_REMOTE_CONTROL_DISABLED", "1");
        if (timing != null) {
            environment.put("LOG_FORMAT","json");
            environment.put("RUST_LOG","off,codex_api::endpoint::responses_websocket=info,codex_core::session_startup_prewarm=trace,codex_api::responses_websocket_timing=trace,codex_otel.trace_safe=info");
        }
        process = builder.start();
        input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        new Thread(() -> {
            try (InputStream stderr = process.getErrorStream()) {
                if (timing == null) stderr.transferTo(OutputStream.nullOutputStream());
                else {
                    var reader = new BufferedReader(new InputStreamReader(stderr, StandardCharsets.UTF_8));
                    for (String line; (line = reader.readLine()) != null;) {
                        try {
                            JSONObject log = new JSONObject(line);
                            JSONObject f = log.getJSONObject("fields");
                            String op = log.optJSONObject("span") == null ? "" : log.getJSONObject("span").optString("name");
                            if ("codex.websocket_request".equals(f.optString("event.name")))
                                timing.accept("writeMs="+f.optLong("duration_ms",-1));
                            if (log.optString("target").equals("codex_api::responses_websocket_timing")) {
                                timing.accept("ws warm="+f.optBoolean("warmup")+" reused="+f.optBoolean("connection_reused"));
                                JSONObject payload=f.optJSONObject("payload");
                                if(payload==null)try{payload=new JSONObject(f.optString("payload","{}"));}catch(Exception ignored){}
                                JSONObject socket=json("localTimingId",socketSequence.incrementAndGet(),
                                    "thread",timingId(f,"thread_id"),"turn",timingId(f,"turn_id"),
                                    "warmup",f.optBoolean("warmup"),"reused",f.optBoolean("connection_reused"),
                                    "requestStartMs",timingId(f,"request_start_ms"),
                                    "requestId",timingId(f,"request_id").isEmpty()?timingId(payload,"request_id"):timingId(f,"request_id"),
                                    "responseId",timingId(payload,"response_id"),
                                    "previousResponseId",timingId(f,"previous_response_id"));
                                String snapshot=socket.toString();
                                timing.accept("SOCKET_IDS "+snapshot);
                                journal.write("socket_timing",socket);
                                JSONObject metrics=payload==null?null:payload.optJSONObject("timing_metrics");
                                if (metrics!=null) {
                                    JSONObject safe=new JSONObject();
                                    for(String k:java.util.List.of("responses_duration_excl_engine_and_client_tool_time_ms",
                                            "engine_service_total_ms","engine_service_ttft_total_ms","engine_iapi_ttft_total_ms"))
                                        if(Double.isFinite(metrics.optDouble(k))) safe.put(k,metrics.optDouble(k));
                                    timing.accept("server "+safe);
                                }
                            }
                            else if (op.matches("responses_websocket[.](connect|stream_request)|startup_prewarm([.]resolve)?")
                                    && f.optString("message").matches("new|close")) {
                                String marker=op+" "+f.optString("message");
                                journal.write("runtime_network",json("event",marker));
                                timing.accept(marker);
                            }
                        } catch (JSONException | RuntimeException ignored) {}
                    }
                }
            } catch (IOException ignored) {}
        }, "codex-stderr").start();
        new Thread(() -> read(event), "codex-stdout").start();
        ready = request("initialize", json("clientInfo", json("name", "moonshot_realtime",
                "title", "Moonshot Realtime", "version", "0.1.0"),
                "capabilities", json("experimentalApi", true))).thenApply(value -> {
            send(json("method", "initialized"));
            return value;
        });
    }

    CompletableFuture<JSONObject> request(String method, JSONObject params) {
        int id = nextId.incrementAndGet();
        var future = new CompletableFuture<JSONObject>();
        pending.put(id, future);
        future.whenComplete((v,e)->journal.result(id,method,v,e));
        future.orTimeout(25, TimeUnit.SECONDS).whenComplete((value, error) -> pending.remove(id));
        try {
            send(json("id", id, "method", method, "params", params));
        } catch (RejectedExecutionException error) {
            future.completeExceptionally(new IOException("App Server stopped"));
        }
        return future;
    }

    private void send(JSONObject message) {
        writer.execute(() -> {
            try {
                input.write(message.toString());
                input.newLine();
                input.flush();
                if("turn/start".equals(message.optString("method")))
                    android.util.Log.i("MoonshotAlexa","TURN_FLUSHED rpc="+message.optInt("id")+" ns="+System.nanoTime());
                journal.sent(message);
            } catch (IOException error) {
                close();
            }
        });
    }

    private void read(BiConsumer<String, JSONObject> event) {
        try (var output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = output.readLine()) != null;) {
                JSONObject message = new JSONObject(line);
                if (message.has("id") && message.has("method")) {
                    send(json("id", message.get("id"), "error", json("code", -32601,
                            "message", "Server-initiated requests are disabled")));
                } else if (message.has("id")) {
                    var future = pending.get(message.optInt("id"));
                    if (future == null) continue;
                    JSONObject result = message.optJSONObject("result");
                    if (result == null) future.completeExceptionally(new RequestRejected());
                    else future.complete(result);
                } else {
                    JSONObject params = message.optJSONObject("params");
                    if (params != null) {
                        journal.event(message.optString("method"),params);
                        event.accept(message.optString("method"), params);
                    }
                }
            }
        } catch (IOException | JSONException | RejectedExecutionException ignored) {
        } finally {
            close();
            event.accept("runtime-exited", new JSONObject());
        }
    }

    static JSONObject json(Object... fields) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        } catch (JSONException error) {
            throw new IllegalArgumentException(error);
        }
        return result;
    }

    private static void writeSystemCertificates(File destination) throws IOException {
        File directory = new File("/apex/com.android.conscrypt/cacerts");
        if (!directory.isDirectory()) directory = new File("/system/etc/security/cacerts");
        File[] certificates = directory.listFiles(File::isFile);
        if (certificates == null || certificates.length == 0) throw new IOException("System CAs unavailable");
        Arrays.sort(certificates);
        AtomicFile bundle = new AtomicFile(destination);
        FileOutputStream output = bundle.startWrite();
        try {
            for (File certificate : certificates) {
                Files.copy(certificate.toPath(), output);
                output.write('\n');
            }
            bundle.finishWrite(output);
        } catch (IOException error) {
            bundle.failWrite(output);
            throw error;
        }
    }

    boolean isAlive() { return process.isAlive(); }

    @Override public void close() {
        writer.shutdownNow();
        process.destroy();
        pending.values().forEach(future -> future.completeExceptionally(new IOException("App Server stopped")));
    }
}
