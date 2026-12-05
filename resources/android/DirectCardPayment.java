package com.nembestil.pos3.app;

import android.content.SharedPreferences;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Durable local once-only payment submission; result retries never repeat a charge. */
final class DirectCardPayment {
    interface OutcomeListener { void onOutcome(String checkoutId, String outcome); }
    private static final java.util.List<OutcomeListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    static void addListener(OutcomeListener listener) { listeners.add(listener); }
    static void removeListener(OutcomeListener listener) { listeners.remove(listener); }
    private static final String PREFS = "direct-card-payments";
    private static final long RESULT_RETRY_WINDOW_MS = 3 * 60_000L;
    private static final long RESULT_RETRY_INTERVAL_MS = 10_000L;
    private static final Set<String> running = ConcurrentHashMap.newKeySet();
    private static final Set<String> submittedPayments = ConcurrentHashMap.newKeySet();
    private static final Set<String> reporting = ConcurrentHashMap.newKeySet();
    private static final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.ScheduledExecutorService reportRetries = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(operation -> {
        Thread thread = new Thread(operation, "DirectCardPaymentRetry");
        thread.setDaemon(true);
        return thread;
    });
    private static SharedPreferences store(ForwarderService service) { return service.getSharedPreferences(PREFS, 0); }
    private static String key(ForwarderService service, String id) { return service.directPaymentBaseUrl() + ":" + id; }

    static Set<String> activeTerminalIds(ForwarderService service) {
        Set<String> ids = new java.util.HashSet<>();
        String originPrefix = service.directPaymentBaseUrl() + ":";
        for (String attemptKey : running) {
            if (!attemptKey.startsWith(originPrefix)) continue;
            try {
                String raw = store(service).getString(attemptKey, null);
                if (raw != null) ids.add(new JSONObject(raw).getJSONObject("prepared").getString("terminalId"));
            } catch (Exception ignored) { }
        }
        return ids;
    }

    static boolean hasUnresolvedRequest(ForwarderService service, String requestId) {
        String originPrefix = service.directPaymentBaseUrl() + ":";
        for (Map.Entry<String, ?> entry : store(service).getAll().entrySet()) {
            if (!entry.getKey().startsWith(originPrefix)) continue;
            try {
                JSONObject record = new JSONObject((String) entry.getValue());
                if (!record.optBoolean("acknowledged") &&
                    !"not_started".equals(record.optString("state")) &&
                    requestId.equals(record.getJSONObject("prepared").optString("requestId"))) {
                    return true;
                }
            } catch (Exception ignored) { }
        }
        return false;
    }

    static synchronized void start(ForwarderService service, JSONObject prepared) throws Exception {
        String id = prepared.getString("checkoutId");
        java.util.UUID.fromString(id);
        if (!service.directPaymentForwarderId().equals(prepared.getString("forwarderId"))) throw new Exception("Payment belongs to another tablet.");
        String terminalId = prepared.getString("terminalId");
        if (service.directPaymentTarget(terminalId) == null) throw new Exception("This tablet cannot reach the selected terminal.");
        String key = key(service, id);
        if (store(service).contains(key)) { recover(service); return; }
        if (activeTerminalIds(service).contains(terminalId)) throw new Exception("A payment is already running on this terminal.");
        if (prepared.getLong("expiresAt") <= System.currentTimeMillis()) throw new Exception("The payment preparation expired.");
        int api = prepared.getInt("apiVersion");
        String operation = id.replace("-", "");
        validateStep(prepared.getJSONObject("preflight"), "GET", "/api/v" + api + "/DeviceInformation");
        validateStep(prepared.getJSONObject("payment"), "POST", "/api/v" + api + (api == 1 ? "/PaymentsAsync" : "/Payments"));
        validateStep(prepared.getJSONObject("abort"), "POST", "/api/v" + api + "/Abort" + (api == 1 ? "/" + operation : ""));
        if (api == 1) validateStep(prepared.getJSONObject("status"), "GET", "/api/v1/PaymentsAsync/" + operation + "/status");
        else if (api != 2) throw new Exception("Unsupported terminal API.");
        JSONObject body = new JSONObject(prepared.getJSONObject("payment").getString("body"));
        if (!operation.equals(body.getJSONObject("customData").getString("saleAttemptId"))) throw new Exception("Payment identity mismatch.");
        JSONObject record = new JSONObject().put("prepared", prepared).put("state", "started")
            .put("beforeSubmission", true).put("origin", service.directPaymentBaseUrl());
        // Persist the attempt before scheduling. The pre-submission marker is
        // cleared durably before payment POST becomes possible.
        if (!store(service).edit().putString(key, record.toString()).commit()) throw new Exception("Could not persist payment identity.");
        running.add(key);
        service.enqueueDirectPayment(terminalId, () -> execute(service, key, record));
    }

    private static void validateStep(JSONObject step, String method, String path) throws Exception {
        if (!method.equals(step.getString("method")) || !path.equals(step.getString("path"))) throw new Exception("Invalid prepared terminal operation.");
    }

    static synchronized void rejectBeforeSubmission(ForwarderService service, JSONObject prepared) {
        try {
            if (!service.directPaymentForwarderId().equals(prepared.getString("forwarderId"))) return;
            String key = key(service, prepared.getString("checkoutId"));
            if (store(service).contains(key)) return;
            JSONObject record = new JSONObject().put("prepared", prepared).put("state", "not_started").put("origin", service.directPaymentBaseUrl());
            setResultDeadline(record);
            if (store(service).edit().putString(key, record.toString()).commit()) reportAsync(service, key, record);
        } catch (Exception ignored) { }
    }

    private static JSONObject request(ForwarderService service, JSONObject record, JSONObject step, int timeout) throws Exception {
        if (!record.getString("origin").equals(service.directPaymentBaseUrl())) throw new Exception("The active installation changed.");
        JSONObject prepared = record.getJSONObject("prepared");
        PaymentTerminalReachability.Target target = service.directPaymentTarget(prepared.getString("terminalId"));
        if (target == null) throw new Exception("The selected terminal is no longer locally available.");
        HttpURLConnection connection = SamportTerminalConnection.open(service, target.ipAddress, target.port, step.getString("path"));
        try {
            connection.setRequestMethod(step.getString("method"));
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(timeout);
            JSONObject headers = step.getJSONObject("headers");
            for (Iterator<String> keys = headers.keys(); keys.hasNext();) { String name = keys.next(); connection.setRequestProperty(name, headers.getString(name)); }
            if (!step.isNull("body")) {
                connection.setDoOutput(true);
                try (OutputStream output = connection.getOutputStream()) { output.write(step.getString("body").getBytes(StandardCharsets.UTF_8)); }
            }
            int status = connection.getResponseCode();
            JSONObject responseHeaders = new JSONObject();
            for (Map.Entry<String, java.util.List<String>> entry : connection.getHeaderFields().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) responseHeaders.put(entry.getKey().toLowerCase(java.util.Locale.ROOT), entry.getValue().get(0));
            }
            return new JSONObject().put("status", status).put("headers", responseHeaders).put("body", read(connection, status));
        } finally { connection.disconnect(); }
    }

    private static String read(HttpURLConnection connection, int status) throws Exception {
        InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (input == null) return "";
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = stream.read(buffer)) != -1) { if (output.size() + count > 512 * 1024) throw new Exception("Terminal response too large."); output.write(buffer, 0, count); }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void setResultDeadline(JSONObject record) throws org.json.JSONException {
        record.put("reportUntil", System.currentTimeMillis() + RESULT_RETRY_WINDOW_MS);
    }

    private static void execute(ForwarderService service, String key, JSONObject record) {
        boolean submitted = false;
        JSONObject prepared = record.optJSONObject("prepared");
        try {
            JSONObject preflight = request(service, record, prepared.getJSONObject("preflight"), 5_000);
            record.put("preflight", preflight);
            JSONObject information = new JSONObject(preflight.getString("body"));
            if (preflight.getInt("status") != 200 || !prepared.getString("terminalId").equals(information.getJSONObject("terminal").getString("id"))) throw new Exception("Terminal identity could not be checked.");
            JSONObject ongoing = information.optJSONObject("ongoingOperation");
            String type = ongoing == null ? "None" : ongoing.optString("type", ongoing.optString("transactionType", "None"));
            boolean idleV1 = prepared.getInt("apiVersion") == 1 && ongoing != null && ongoing.has("operationId") && ongoing.optString("operationId").isEmpty();
            if (!"None".equals(type) && !type.isEmpty() && !idleV1) throw new Exception("The terminal is busy.");
            synchronized (DirectCardPayment.class) {
                if (cancelled.contains(key) || prepared.getLong("expiresAt") <= System.currentTimeMillis()) throw new Exception("Payment cancelled before submission.");
                record.remove("beforeSubmission");
                if (!store(service).edit().putString(key, record.toString()).commit()) {
                    throw new Exception("Could not persist payment submission.");
                }
                submittedPayments.add(key);
                submitted = true;
            }
            reportStartAsync(service, record.getString("origin"), prepared);
            JSONObject response = request(service, record, prepared.getJSONObject("payment"), 5 * 60_000);
            if (prepared.getInt("apiVersion") == 1 && response.getInt("status") == 200) {
                String operation = prepared.getString("checkoutId").replace("-", "");
                if (!operation.equals(new JSONObject(response.getString("body")).optString("operationId"))) throw new Exception("Async payment identity mismatch.");
                long deadline = System.currentTimeMillis() + 5 * 60_000;
                do {
                    if (cancelled.contains(key)) request(service, record, prepared.getJSONObject("abort"), 5_000);
                    response = request(service, record, prepared.getJSONObject("status"), 5_000);
                    if (response.getInt("status") == 200) break;
                    if (response.getInt("status") != 204) throw new Exception("Async payment outcome unavailable.");
                    Thread.sleep(500);
                } while (System.currentTimeMillis() < deadline);
            }
            if (response.getInt("status") != 200) throw new Exception("Payment outcome unavailable.");
            record.put("response", response).put("state", "resolved");
        } catch (Exception exception) {
            try { record.put("state", submitted ? "unknown" : "not_started"); } catch (Exception ignored) { }
        } finally {
            try {
                record.remove("beforeSubmission");
                setResultDeadline(record);
                store(service).edit().putString(key, record.toString()).commit();
            } catch (Exception ignored) { }
            synchronized (DirectCardPayment.class) {
                submittedPayments.remove(key);
                running.remove(key);
                cancelled.remove(key);
            }
            reportAsync(service, key, record);
        }
    }

    static synchronized void cancel(ForwarderService service, String id) throws Exception {
        String key = key(service, id);
        if (!running.contains(key)) return;
        cancelled.add(key);
        String value = store(service).getString(key, null);
        if (value == null || !submittedPayments.contains(key)) return;
        JSONObject record = new JSONObject(value);
        Thread worker = new Thread(() -> {
            try {
                JSONObject prepared = record.getJSONObject("prepared");
                for (int attempt = 0; attempt < 3 && submittedPayments.contains(key); attempt++) {
                    request(service, record, prepared.getJSONObject("abort"), 5_000);
                    Thread.sleep(250);
                }
            }
            catch (Exception ignored) { /* The final payment result remains authoritative. */ }
        }, "DirectCardPaymentAbort");
        worker.setDaemon(true); worker.start();
    }

    static synchronized void recover(ForwarderService service) {
        String originPrefix = service.directPaymentBaseUrl() + ":";
        for (Map.Entry<String, ?> entry : store(service).getAll().entrySet()) {
            if (running.contains(entry.getKey())) continue;
            try {
                JSONObject record = new JSONObject((String) entry.getValue());
                if (record.optBoolean("acknowledged")) {
                    if (record.optLong("expiresAt", Long.MAX_VALUE) < System.currentTimeMillis() - 24 * 60 * 60_000L) store(service).edit().remove(entry.getKey()).commit();
                    continue;
                }
                if (!entry.getKey().startsWith(originPrefix)) continue;
                boolean interrupted = "started".equals(record.optString("state"));
                if (interrupted) {
                    record.put("state", record.optBoolean("beforeSubmission") ? "not_started" : "unknown");
                    record.remove("beforeSubmission");
                }
                boolean needsDeadline = !record.has("reportUntil");
                if (needsDeadline) setResultDeadline(record);
                if (interrupted || needsDeadline) {
                    if (!store(service).edit().putString(entry.getKey(), record.toString()).commit()) continue;
                }
                reportAsync(service, entry.getKey(), record);
            } catch (Exception ignored) { }
        }
    }

    private static JSONObject postResult(String origin, String token, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + "/api/_internal/direct-card-payment").openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(10_000);
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            return status == 200 ? new JSONObject(read(connection, status)) : null;
        } finally {
            connection.disconnect();
        }
    }

    private static void reportStartAsync(ForwarderService service, String origin, JSONObject prepared) {
        final String token = service.directPaymentToken();
        Thread notice = new Thread(() -> {
            try {
                String body = new JSONObject().put("prepared", prepared).put("state", "started").toString();
                postResult(origin, token, body);
            } catch (Exception ignored) { /* The durable result is reported separately. */ }
        }, "DirectCardPaymentStart");
        notice.setDaemon(true);
        notice.start();
    }

    private static void reportAsync(ForwarderService service, String key, JSONObject record) {
        final long deadline = record.optLong("reportUntil");
        final String origin = record.optString("origin");
        long now = System.currentTimeMillis();
        if (deadline <= now || deadline > now + RESULT_RETRY_WINDOW_MS || !origin.equals(service.directPaymentBaseUrl())) {
            return;
        }
        final String token = service.directPaymentToken();
        final String body = record.toString();
        if (!reporting.add(key)) return;
        Thread worker = new Thread(() -> {
            boolean acknowledged = false;
            try {
                JSONObject reply = postResult(origin, token, body);
                if (reply == null || !reply.optBoolean("accepted")) return;
                JSONObject prepared = record.getJSONObject("prepared");
                JSONObject tombstone = new JSONObject()
                    .put("acknowledged", true)
                    .put("expiresAt", prepared.getLong("expiresAt"));
                acknowledged = store(service).edit().putString(key, tombstone.toString()).commit();
                if (acknowledged && "resolved".equals(record.getString("state"))) {
                    JSONObject outcome = new JSONObject(record.getJSONObject("response").getString("body"));
                    for (OutcomeListener listener : listeners) {
                        try { listener.onOutcome(prepared.getString("checkoutId"), outcome.optString("transactionOutcome")); }
                        catch (RuntimeException ignored) { /* UI delivery cannot affect acknowledgement. */ }
                    }
                }
            } catch (Exception ignored) { /* Keep the saved evidence for retry. */ }
            finally {
                if (acknowledged || deadline <= System.currentTimeMillis()) {
                    reporting.remove(key);
                } else {
                    // Keep the reporting claim until the retry so snapshots
                    // and status requests cannot speed up delivery attempts.
                    reportRetries.schedule(() -> {
                        reporting.remove(key);
                        String saved = store(service).getString(key, null);
                        if (saved == null) return;
                        try {
                            JSONObject latest = new JSONObject(saved);
                            if (!latest.optBoolean("acknowledged")) reportAsync(service, key, latest);
                        } catch (org.json.JSONException ignored) { }
                    }, RESULT_RETRY_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
            }
        }, "DirectCardPaymentResult");
        worker.setDaemon(true); worker.start();
    }
}
