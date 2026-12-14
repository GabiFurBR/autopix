package io.github.warleysr.autopix.mercadopago;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import org.bukkit.entity.Player;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import io.github.warleysr.autopix.AutoPix;
import io.github.warleysr.autopix.OrderManager;
import io.github.warleysr.autopix.domain.OrderProduct;
import io.github.warleysr.autopix.domain.PaymentInfo;
import io.github.warleysr.autopix.domain.PixData;

public class MercadoPagoAPI {

    private static final String DEFAULT_API_URL = "https://api.mercadopago.com/v1/payments";
    private static final String PLACEHOLDER_TOKEN = "SEU TOKEN DO MERCADO PAGO";
    private static final int MAX_HTTP_ATTEMPTS = 3;
    private static final long[] RETRY_BACKOFF_MS = {400L, 1000L};

    private static volatile String apiBaseUrl = DEFAULT_API_URL;

    @FunctionalInterface
    public interface PaymentLookupProvider {
        PaymentInfo getPayment(AutoPix ap, String paymentId) throws Exception;
    }

    @FunctionalInterface
    public interface PaymentCreationProvider {
        PixData createPayment(AutoPix ap, String playerName, String productName, BigDecimal price,
                              String externalReference, String idempotencyKey) throws Exception;
    }

    @FunctionalInterface
    public interface CancellationProvider {
        boolean cancelPayment(AutoPix ap, String paymentId) throws Exception;
    }

    public static final class HttpResult {
        private final int statusCode;
        private final String body;

        public HttpResult(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body != null ? body : "";
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getBody() {
            return body;
        }
    }

    private static volatile PaymentLookupProvider lookupOverride;
    private static volatile PaymentCreationProvider creationOverride;
    private static volatile CancellationProvider cancellationOverride;

    public static void setPaymentLookupOverride(PaymentLookupProvider provider) {
        lookupOverride = provider;
    }

    public static void setPaymentCreationOverride(PaymentCreationProvider provider) {
        creationOverride = provider;
    }

    public static void setPaymentCancellationOverride(CancellationProvider provider) {
        cancellationOverride = provider;
    }

    public static boolean hasCancellationOverride() {
        return cancellationOverride != null;
    }

    public static void setApiBaseUrlForTesting(String baseUrl) {
        apiBaseUrl = (baseUrl != null && !baseUrl.trim().isEmpty()) ? baseUrl.trim() : DEFAULT_API_URL;
    }

    public static String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public static void clearTestOverrides() {
        lookupOverride = null;
        creationOverride = null;
        cancellationOverride = null;
        apiBaseUrl = DEFAULT_API_URL;
    }

    public static boolean isValidToken(String token) {
        if (token == null) return false;
        String trimmed = token.trim();
        return !trimmed.isEmpty() && !PLACEHOLDER_TOKEN.equalsIgnoreCase(trimmed);
    }

    public static String resolveValidToken(AutoPix ap) {
        String raw = (ap != null && ap.getConfig() != null) ? ap.getConfig().getString("token-mp", "") : "";
        if (!isValidToken(raw)) {
            if (ap != null && ap.getLogger() != null) {
                ap.getLogger().warning("Token do Mercado Pago ausente ou nao configurado (token-mp).");
            }
            return null;
        }
        return raw.trim();
    }

    private static String encodePathSegment(String segment) {
        return URLEncoder.encode(segment.trim(), StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean isRetryableStatusCode(int statusCode) {
        return statusCode == 429 || statusCode == 500 || statusCode == 502
                || statusCode == 503 || statusCode == 504;
    }

    public static HttpResult executeGetWithRetry(String url, String token, int connectTimeoutMs, int readTimeoutMs)
            throws IOException {
        return executeHttpWithRetry("GET", url, token, null, Collections.emptyMap(), connectTimeoutMs, readTimeoutMs);
    }

    public static HttpResult executeHttpWithRetry(String method, String url, String token, String jsonBody,
                                                  Map<String, String> extraHeaders,
                                                  int connectTimeoutMs, int readTimeoutMs) throws IOException {
        IOException lastIo = null;
        for (int attempt = 1; attempt <= MAX_HTTP_ATTEMPTS; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
                connection.setRequestMethod(method);
                connection.setConnectTimeout(connectTimeoutMs);
                connection.setReadTimeout(readTimeoutMs);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Authorization", "Bearer " + token);
                if (extraHeaders != null) {
                    for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                        if (entry.getKey() != null && entry.getValue() != null) {
                            connection.setRequestProperty(entry.getKey(), entry.getValue());
                        }
                    }
                }
                if (jsonBody != null) {
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    try (DataOutputStream outputStream = new DataOutputStream(connection.getOutputStream())) {
                        outputStream.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                        outputStream.flush();
                    }
                }

                int statusCode = connection.getResponseCode();
                String responseBody = readBody(connection, statusCode);
                if (isRetryableStatusCode(statusCode) && attempt < MAX_HTTP_ATTEMPTS) {
                    sleepBackoff(attempt);
                    continue;
                }
                return new HttpResult(statusCode, responseBody);
            } catch (IOException ex) {
                lastIo = ex;
                if (attempt >= MAX_HTTP_ATTEMPTS || Thread.currentThread().isInterrupted()) {
                    throw ex;
                }
                sleepBackoff(attempt);
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
        throw lastIo != null ? lastIo : new IOException("Falha HTTP apos tentativas esgotadas.");
    }

    private static void sleepBackoff(int attempt) {
        if (attempt <= 0 || attempt > RETRY_BACKOFF_MS.length) return;
        try {
            Thread.sleep(RETRY_BACKOFF_MS[attempt - 1]);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unchecked")
    public static String buildCreatePaymentJson(String playerName, String productName,
                                                float price, String notificationUrl) {
        if (!Float.isFinite(price)) {
            throw new IllegalArgumentException("O valor do pagamento deve ser finito.");
        }
        BigDecimal roundedPrice = new BigDecimal(Float.toString(price));
        return buildCreatePaymentJson(playerName, productName, roundedPrice, playerName, notificationUrl);
    }

    @SuppressWarnings("unchecked")
    public static String buildCreatePaymentJson(String playerName, String productName,
                                                BigDecimal price, String externalReference,
                                                String notificationUrl) {
        if (price == null || price.compareTo(new BigDecimal("0.01")) < 0 || price.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("O valor do pagamento deve ser positivo e possuir no maximo 2 casas decimais.");
        }
        JSONObject payer = new JSONObject();
        payer.put("entity_type", "individual");
        payer.put("type", "customer");
        String safeUser = (playerName != null ? playerName.replaceAll("[^a-zA-Z0-9._-]", "") : "player");
        if (safeUser.isEmpty()) safeUser = "player";
        payer.put("email", safeUser + "@autopix.com");

        BigDecimal roundedPrice = price.setScale(2, RoundingMode.UNNECESSARY);

        JSONObject root = new JSONObject();
        root.put("description", productName != null ? productName : "Produto");
        root.put("payer", payer);
        root.put("external_reference", externalReference != null && !externalReference.trim().isEmpty()
                ? externalReference.trim()
                : (playerName != null ? playerName : "player"));
        root.put("payment_method_id", "pix");
        root.put("transaction_amount", roundedPrice);

        if (notificationUrl != null) {
            String trimmedUrl = notificationUrl.trim();
            if (trimmedUrl.startsWith("https://")) {
                root.put("notification_url", trimmedUrl);
            }
        }

        return root.toJSONString();
    }

    public static PixData createPixPayment(AutoPix ap, Player p, OrderProduct product, float price) throws Exception {
        if (product == null || p == null) return null;
        return createPixPayment(ap, p.getName(), product.getProduct(), price);
    }

    public static PixData createPixPayment(AutoPix ap, Player p, String productName, float price) throws Exception {
        return p == null ? null : createPixPayment(ap, p.getName(), productName, price);
    }

    public static PixData createPixPayment(AutoPix ap, String playerName, String productName, float price) throws Exception {
        return createPixPayment(ap, playerName, productName, price, UUID.randomUUID().toString());
    }

    public static PixData createPixPayment(AutoPix ap, String playerName, String productName,
                                           float price, String idempotencyKey) throws Exception {
        if (!Float.isFinite(price) || price < 0.01f) return null;
        BigDecimal bdPrice = new BigDecimal(Float.toString(price));
        return createPixPayment(ap, playerName, productName, bdPrice, playerName, idempotencyKey);
    }

    public static PixData createPixPayment(AutoPix ap, String playerName, String productName,
                                           BigDecimal price, String idempotencyKey) throws Exception {
        return createPixPayment(ap, playerName, productName, price, playerName, idempotencyKey);
    }

    public static PixData createPixPayment(AutoPix ap, String playerName, String productName,
                                           BigDecimal price, String externalReference,
                                           String idempotencyKey) throws Exception {
        if (playerName == null || productName == null || productName.trim().isEmpty()
                || price == null || price.compareTo(new BigDecimal("0.01")) < 0
                || price.stripTrailingZeros().scale() > 2) {
            return null;
        }

        BigDecimal normalizedPrice = price.setScale(2, RoundingMode.UNNECESSARY);

        PaymentCreationProvider override = creationOverride;
        if (override != null) {
            return override.createPayment(ap, playerName, productName,
                    normalizedPrice, externalReference, idempotencyKey);
        }

        if (ap == null) return null;
        String token = resolveValidToken(ap);
        if (token == null) return null;

        String notificationUrl = ap.getConfig().getString("automatico.notificacoes", null);
        String jsonBody = buildCreatePaymentJson(playerName, productName, normalizedPrice, externalReference, notificationUrl);
        String safeIdempotencyKey = idempotencyKey != null && !idempotencyKey.trim().isEmpty()
                ? idempotencyKey.trim() : UUID.randomUUID().toString();

        try {
            HttpResult result = executeHttpWithRetry(
                    "POST",
                    apiBaseUrl,
                    token,
                    jsonBody,
                    Collections.singletonMap("X-Idempotency-Key", safeIdempotencyKey),
                    8000,
                    10000);

            if (result.getStatusCode() != 201) {
                String apiError = extractSafeErrorSummary(result.getBody());
                ap.getLogger().warning("Falha ao criar cobranca PIX no Mercado Pago (HTTP "
                        + result.getStatusCode() + "): " + OrderManager.redactSensitive(apiError));
                return null;
            }

            return parseCreatedPixData(result.getBody());
        } catch (Exception ex) {
            ap.getLogger().warning("Erro de comunicacao ao criar cobranca PIX no Mercado Pago: "
                    + OrderManager.redactSensitive(ex.getMessage()));
            return null;
        }
    }

    public static PixData parseCreatedPixData(String responseBody) throws Exception {
        if (responseBody == null || responseBody.trim().isEmpty()) {
            return null;
        }
        JSONObject json = (JSONObject) new JSONParser().parse(responseBody);
        Object idObj = json.get("id");
        if (idObj == null) return null;
        String paymentId = String.valueOf(idObj);

        JSONObject poi = (JSONObject) json.get("point_of_interaction");
        if (poi == null) return null;
        JSONObject txData = (JSONObject) poi.get("transaction_data");
        if (txData == null) return null;
        String qr = (String) txData.get("qr_code");
        if (qr == null || qr.trim().isEmpty()) return null;

        return new PixData(paymentId, qr);
    }

    public static PaymentInfo getPayment(AutoPix ap, String id) {
        if (id == null || id.trim().isEmpty()) return null;

        PaymentLookupProvider override = lookupOverride;
        if (override != null) {
            try {
                return override.getPayment(ap, id.trim());
            } catch (Exception ex) {
                if (ap != null) {
                    ap.getLogger().warning("Erro ao consultar pagamento #" + id + " no provedor: "
                            + OrderManager.redactSensitive(ex.getMessage()));
                }
                return null;
            }
        }

        if (ap == null) return null;
        String token = resolveValidToken(ap);
        if (token == null) return null;

        try {
            int intervalMs = Math.max(2000, ap.getConfig().getInt("automatico.intervalo", 10) * 1000 - 500);
            int timeoutMs = Math.min(8000, intervalMs);
            String url = apiBaseUrl + "/" + encodePathSegment(id);

            HttpResult result = executeGetWithRetry(url, token, timeoutMs, timeoutMs);
            if (result.getStatusCode() != 200) {
                if (result.getStatusCode() != 404) {
                    ap.getLogger().warning("Falha ao consultar pagamento #" + id.trim() + " no Mercado Pago (HTTP "
                            + result.getStatusCode() + "): "
                            + OrderManager.redactSensitive(extractSafeErrorSummary(result.getBody())));
                }
                return null;
            }
            return parsePaymentInfo(id.trim(), result.getBody());
        } catch (Exception e) {
            ap.getLogger().warning("Erro ao consultar pagamento #" + id + " no Mercado Pago: "
                    + OrderManager.redactSensitive(e.getMessage()));
        }
        return null;
    }

    public static PaymentInfo parsePaymentInfo(String paymentId, String responseBody) throws Exception {
        if (responseBody == null || responseBody.trim().isEmpty()) {
            return null;
        }
        JSONObject json = (JSONObject) new JSONParser().parse(responseBody);
        Object statusObj = json.get("status");
        if (statusObj == null) return null;
        String status = String.valueOf(statusObj);

        String pixId = null;
        BigDecimal paid = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        JSONObject details = (JSONObject) json.get("transaction_details");
        if (details != null) {
            Object paidObj = details.get("total_paid_amount");
            if (paidObj != null) {
                try {
                    paid = new BigDecimal(String.valueOf(paidObj)).setScale(2, RoundingMode.HALF_UP);
                } catch (NumberFormatException ignored) {
                }
            }
            Object rawTxId = details.get("transaction_id");
            if (rawTxId != null) {
                String txStr = String.valueOf(rawTxId).trim();
                if (txStr.startsWith("PIX") && txStr.length() > 3) {
                    pixId = txStr.substring(3);
                } else if (!txStr.isEmpty()) {
                    pixId = txStr;
                }
            }
        }

        if (paid.compareTo(BigDecimal.ZERO) <= 0) {
            Object amountObj = json.get("transaction_amount");
            if (amountObj != null) {
                try {
                    paid = new BigDecimal(String.valueOf(amountObj)).setScale(2, RoundingMode.HALF_UP);
                } catch (NumberFormatException ignored) {
                }
            }
        }

        String currencyId = "BRL";
        Object curObj = json.get("currency_id");
        if (curObj != null && !String.valueOf(curObj).trim().isEmpty()) {
            currencyId = String.valueOf(curObj).trim().toUpperCase();
        }

        String externalReference = null;
        Object extRefObj = json.get("external_reference");
        if (extRefObj != null && !String.valueOf(extRefObj).trim().isEmpty()) {
            externalReference = String.valueOf(extRefObj).trim();
        }

        if ("approved".equalsIgnoreCase(status) && (pixId == null || pixId.isEmpty())) {
            if (paymentId != null && !paymentId.trim().isEmpty()) {
                pixId = "MP-" + paymentId.trim();
            }
        }

        return new PaymentInfo(paymentId, pixId, status, paid, currencyId, externalReference);
    }

    public static boolean cancelPayment(AutoPix ap, String paymentId) throws Exception {
        if (paymentId == null || paymentId.trim().isEmpty()) return false;

        CancellationProvider override = cancellationOverride;
        if (override != null) {
            return override.cancelPayment(ap, paymentId.trim());
        }

        if (ap == null) return false;
        String token = resolveValidToken(ap);
        if (token == null) return false;

        String jsonBody = "{\"status\":\"cancelled\"}";
        String url = apiBaseUrl + "/" + encodePathSegment(paymentId);

        try {
            HttpResult result = executeHttpWithRetry(
                    "PUT",
                    url,
                    token,
                    jsonBody,
                    Collections.emptyMap(),
                    8000,
                    10000);
            boolean success = result.getStatusCode() == 200;

            if (!success) {
                ap.getLogger().warning("Nao foi possivel cancelar o pagamento #" + paymentId
                        + " no Mercado Pago (HTTP " + result.getStatusCode() + "): "
                        + OrderManager.redactSensitive(extractSafeErrorSummary(result.getBody())));
            }
            return success;
        } catch (Exception ex) {
            ap.getLogger().warning("Erro ao cancelar pagamento #" + paymentId + " no Mercado Pago: "
                    + OrderManager.redactSensitive(ex.getMessage()));
            return false;
        }
    }

    public static String readBody(HttpURLConnection connection, int statusCode) {
        if (connection == null) return "";
        InputStream stream = null;
        try {
            stream = (statusCode >= 200 && statusCode < 400)
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            if (stream == null) return "";

            StringBuilder response = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    response.append(line);
                }
            }
            return response.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String extractSafeErrorSummary(String responseBody) {
        if (responseBody == null || responseBody.trim().isEmpty()) {
            return "sem detalhes retornados pela API";
        }
        try {
            JSONObject json = (JSONObject) new JSONParser().parse(responseBody);
            Object message = json.get("message");
            Object error = json.get("error");
            if (message != null && error != null) {
                return error + " - " + message;
            }
            if (message != null) {
                return String.valueOf(message);
            }
            if (error != null) {
                return String.valueOf(error);
            }
        } catch (Exception ignored) {
        }
        return "resposta inesperada da API";
    }
}
