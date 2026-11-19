package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class WebStoreSyncService {

    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static volatile ExecutorService syncExecutor = newSyncExecutor();

    private static Path logFile;

    private WebStoreSyncService() {
    }

    public static void init(Path configDir) {
        ensureExecutor();
        Path dataDir = configDir.resolve("data");
        try {
            Files.createDirectories(dataDir);
            logFile = dataDir.resolve("webstore_sync.log");
            log("WebStore sync log initialized");
        } catch (IOException e) {
            System.err.println("[EasyVip-WebStore] Failed to create log file: " + e.getClass().getSimpleName());
        }
    }

    public static boolean isEnabled() {
        WebStoreConfig cfg = EasyVipConfig.webstore;
        return cfg.enabled && cfg.apiUrl != null && !cfg.apiUrl.isBlank()
                && cfg.apiToken != null && !cfg.apiToken.isBlank();
    }

    public static void syncPlayer(UUID uuid, String username, String ipAddress) {
        if (!isEnabled()) {
            return;
        }

        try {
            ensureExecutor().execute(() -> {
                try {
                    int status = sendPlayerSyncWithRetry(uuid, username, ipAddress);
                    if (status == 200 || status == 201) {
                        log("SYNC_OK | " + username + " | " + uuid + " | HTTP " + status);
                    }
                } catch (Exception e) {
                    log("SYNC_FAIL | " + username + " | " + uuid + " | " + e.getClass().getSimpleName());
                    PersistenceManager.log("WebStore", "sync_failed",
                            "Player " + username + " (" + uuid + "): " + e.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException rejected) {
            log("SYNC_REJECTED | " + uuid + " | executor_saturated");
        }
    }

    public static CompletableFuture<Integer> syncPlayerAsync(UUID uuid, String username, String ipAddress) {
        if (!isEnabled()) {
            return CompletableFuture.completedFuture(0);
        }

        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    int status = sendPlayerSyncWithRetry(uuid, username, ipAddress);
                    if (status == 200 || status == 201) {
                        log("SYNC_OK | " + username + " | " + uuid + " | HTTP " + status);
                    }
                    return status;
                } catch (Exception e) {
                    log("SYNC_FAIL | " + username + " | " + uuid + " | " + e.getClass().getSimpleName());
                    PersistenceManager.log("WebStore", "sync_failed",
                            "Player " + username + " (" + uuid + "): " + e.getClass().getSimpleName());
                    return -1;
                }
            }, ensureExecutor());
        } catch (RejectedExecutionException rejected) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("WebStore sync executor is saturated", rejected));
        }
    }

    private static int sendPlayerSyncWithRetry(UUID uuid, String username, String ipAddress) throws Exception {
        WebStoreConfig cfg = EasyVipConfig.webstore;
        int maxAttempts = Math.max(1, cfg.retryMaxAttempts);
        int delaySeconds = Math.max(1, cfg.retryDelaySeconds);

        String json = buildSyncPayload(uuid, username, ipAddress);

        Exception lastException = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(cfg.playersSyncEndpoint()))
                        .header("Authorization", "Bearer " + cfg.apiToken)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(15))
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build();

                HttpResponse<InputStream> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
                byte[] responseBody;
                try (InputStream body = response.body()) {
                    responseBody = readBoundedResponse(body);
                }
                int status = response.statusCode();

                switch (status) {
                    case 200:
                    case 201:
                        log("SYNC_ATTEMPT | " + username + " | " + uuid + " | HTTP " + status + " | attempt " + attempt);
                        return status;

                    case 401:
                        log("SYNC_401 | " + username + " | " + uuid + " | Token invalido — verifique MINECRAFT_API_TOKEN");
                        PersistenceManager.log("WebStore", "sync_401",
                                "Player " + username + " (" + uuid + "): token invalido");
                        return status;

                    case 422:
                        String digest = bodyDigest(responseBody);
                        log("SYNC_422 | " + username + " | " + uuid + " | response_sha256=" + digest);
                        PersistenceManager.log("WebStore", "sync_422",
                                "Player " + username + " (" + uuid + "): response_sha256=" + digest);
                        return status;

                    case 500:
                    case 502:
                    case 503:
                    case 504:
                        log("SYNC_RETRY | " + username + " | " + uuid + " | HTTP " + status
                                + " | attempt " + attempt + "/" + maxAttempts);
                        lastException = new RuntimeException("HTTP " + status);
                        break;

                    default:
                        log("SYNC_UNEXPECTED | " + username + " | " + uuid + " | HTTP " + status);
                        return status;
                }

                if (attempt < maxAttempts) {
                    TimeUnit.SECONDS.sleep(delaySeconds * (long) Math.pow(2, attempt - 1));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                log("SYNC_NET_ERR | " + username + " | " + uuid + " | " + e.getClass().getSimpleName()
                        + " | attempt " + attempt + "/" + maxAttempts);
                lastException = e;
                if (attempt < maxAttempts) {
                    TimeUnit.SECONDS.sleep(delaySeconds * (long) Math.pow(2, attempt - 1));
                }
            }
        }

        throw lastException != null
                ? new RuntimeException("Sync failed after " + maxAttempts + " tentativas. Ultimo erro: " + lastException.getClass().getSimpleName())
                : new RuntimeException("Sync failed after " + maxAttempts + " tentativas");
    }

    static String buildSyncPayload(UUID uuid, String username, String ipAddress) {
        String serverId = resolveServerId();
        String canonicalUsername = username == null ? "" : username.toLowerCase(Locale.ROOT);
        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"minecraft_uuid\": \"").append(escapeJson(uuid.toString())).append("\",\n");
        json.append("  \"username\": \"").append(escapeJson(username)).append("\",\n");
        json.append("  \"canonical_username\": \"").append(escapeJson(canonicalUsername)).append("\",\n");
        json.append("  \"server_id\": \"").append(escapeJson(serverId)).append("\",\n");
        json.append("  \"identity_status\": \"observed\"");
        if (ipAddress != null && !ipAddress.isBlank()) {
            json.append(",\n  \"ip_address\": \"").append(escapeJson(ipAddress)).append("\"");
        }
        var registry = PersistenceManager.getPlayerVips(uuid);
        var state = new com.google.gson.JsonObject();
        var highest = registry == null ? null : registry.getVips().values().stream()
                .filter(vip -> !vip.isExpired() && EasyVipConfig.tiers.list.containsKey(vip.getTierId()))
                .max(java.util.Comparator.comparingInt(vip -> EasyVipConfig.tiers.list.get(vip.getTierId()).priority)).orElse(null);
        state.addProperty("tier_id", highest == null ? "" : highest.getTierId());
        state.addProperty("priority", highest == null ? 0 : EasyVipConfig.tiers.list.get(highest.getTierId()).priority);
        state.addProperty("expires_at", highest == null ? 0 : highest.getExpiryTime() == -1 ? -1 : highest.getExpiryTime() / 1000);
        state.addProperty("pending_activation", highest != null && highest.isPendingActivateActions());
        int targetXp = highest == null ? 0 : EasyVipConfig.tiers.list.get(highest.getTierId()).mcmmoXp;
        var totals = br.com.pedrodalben.easyvip.reward.McmmoGrantStore.appliedXp(uuid);
        var skills = targetXp > 0 ? br.com.pedrodalben.easyvip.reward.McmmoApi.eligibleSkills() : java.util.List.<String>of();
        boolean allApplied = targetXp > 0 && !skills.isEmpty() && skills.stream().allMatch(skill ->
                totals.getOrDefault(br.com.pedrodalben.easyvip.reward.McmmoBonusRules.canonicalSkill(skill), 0) >= targetXp);
        state.addProperty("rewards_status", br.com.pedrodalben.easyvip.reward.McmmoGrantStore.hasUnresolved(uuid)
                ? "manual_review" : allApplied ? "applied" : "pending");
        state.addProperty("activation_kit_status", highest == null ? "unavailable" :
                br.com.pedrodalben.easyvip.reward.ActivationKitLedger.isClaimed(uuid, highest.getTierId()) ? "claimed" : "available");
        json.append(",\n  \"vip_state\": ").append(state);
        json.append("\n}");
        return json.toString();
    }

    private static String resolveServerId() {
        if (EasyVipConfig.webstore.serverId != null && !EasyVipConfig.webstore.serverId.isBlank()) {
            return EasyVipConfig.webstore.serverId;
        }
        if (EasyVipConfig.fulfillment.serverId != null && !EasyVipConfig.fulfillment.serverId.isBlank()) {
            return EasyVipConfig.fulfillment.serverId;
        }
        return "";
    }

    public static void registerChallenge(UUID uuid, String code) {
        if (!isEnabled()) {
            return;
        }

        try {
            ensureExecutor().execute(() -> {
                try {
                    sendChallenge(uuid, code);
                } catch (Exception e) {
                    log("CHALLENGE_FAIL | " + uuid + " | " + e.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException rejected) {
            log("CHALLENGE_REJECTED | " + uuid + " | executor_saturated");
        }
    }

    private static void sendChallenge(UUID uuid, String code) throws Exception {
        WebStoreConfig cfg = EasyVipConfig.webstore;
        String codeDigest = sha256(code);

        String json = "{\n"
                + "  \"minecraft_uuid\": \"" + escapeJson(uuid.toString()) + "\",\n"
                + "  \"code_digest\": \"" + escapeJson(codeDigest) + "\"\n"
                + "}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(cfg.challengesEndpoint()))
                .header("Authorization", "Bearer " + cfg.apiToken)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<InputStream> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        byte[] responseBody;
        try (InputStream body = response.body()) {
            responseBody = readBoundedResponse(body);
        }
        int status = response.statusCode();

        if (status == 201) {
            log("CHALLENGE_OK | " + uuid);
            PersistenceManager.log("WebStore", "challenge_registered",
                    "Challenge registered for " + uuid);
        } else if (status == 401) {
            log("CHALLENGE_401 | " + uuid + " | Token invalido");
            PersistenceManager.log("WebStore", "challenge_401",
                    "Challenge 401 for " + uuid);
        } else {
            String digest = bodyDigest(responseBody);
            log("CHALLENGE_ERR | " + uuid + " | HTTP " + status + " | response_sha256=" + digest);
            PersistenceManager.log("WebStore", "challenge_error",
                    "Challenge HTTP " + status + " for " + uuid + ": response_sha256=" + digest);
        }
    }

    public static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

    private static String bodyDigest(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(body == null ? new byte[0] : body));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

    static byte[] readBoundedResponse(InputStream body) throws IOException {
        byte[] response = body.readNBytes(MAX_RESPONSE_BYTES + 1);
        if (response.length > MAX_RESPONSE_BYTES) {
            throw new IOException("WebStore response exceeded configured limit");
        }
        return response;
    }

    private static synchronized void log(String message) {
        if (logFile == null) return;

        String line = "[" + LocalDateTime.now().format(TIMESTAMP) + "] " + message + System.lineSeparator();
        try {
            Files.writeString(logFile, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("[EasyVip-WebStore] Failed to write log: " + e.getClass().getSimpleName());
        }

        if (EasyVipConfig.common.debug) {
            System.out.println("[EasyVip-WebStore] " + message);
        }
    }

    /** Stops bounded WebStore work during plugin shutdown; init recreates it on reload. */
    public static synchronized void stop() {
        ExecutorService current = syncExecutor;
        syncExecutor = newSyncExecutor();
        current.shutdownNow();
    }

    private static synchronized ExecutorService ensureExecutor() {
        if (syncExecutor.isShutdown()) {
            syncExecutor = newSyncExecutor();
        }
        return syncExecutor;
    }

    private static ExecutorService newSyncExecutor() {
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(256), runnable -> {
                    Thread thread = new Thread(runnable, "EasyVip-WebStore-Sync-" + System.nanoTime());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    private static String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
