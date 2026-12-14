package io.github.warleysr.autopix;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.warleysr.autopix.api.AutoPixAPI;
import io.github.warleysr.autopix.api.OrderStatus;
import io.github.warleysr.autopix.domain.Order;
import io.github.warleysr.autopix.domain.OrderItem;
import io.github.warleysr.autopix.domain.PaymentInfo;
import io.github.warleysr.autopix.domain.PixData;
import io.github.warleysr.autopix.events.AutoPixEventDispatcher;
import io.github.warleysr.autopix.events.PaymentApprovedEvent;
import io.github.warleysr.autopix.mercadopago.MPValidator;
import io.github.warleysr.autopix.mercadopago.MercadoPagoAPI;
import io.github.warleysr.autopix.mercadopago.WebhookHttpServer;
import io.github.warleysr.autopix.mercadopago.WebhookValidator;

class MercadoPagoAndWebhookTest {

    @TempDir
    Path tempDir;

    private HttpServer mockMpServer;
    private TestPluginSupport.CapturingLogHandler logHandler;
    private Logger testLogger;

    @BeforeEach
    void setUp() throws Exception {
        TestPluginSupport.setStaticPluginInstance(null);
        OrderManager.setSimulatedMainThreadForTesting(null);
        WebhookHttpServer.stop();
        MercadoPagoAPI.clearTestOverrides();
        AutoPixAPI.setWebhookSecretForTesting(null);
        AutoPixEventDispatcher.clearTestListeners();

        File sqliteFile = tempDir.resolve("mp-webhook-test.db").toFile();
        TestPluginSupport.initSqlitePool(sqliteFile);

        testLogger = Logger.getLogger("MPTest-" + UUID.randomUUID());
        testLogger.setUseParentHandlers(false);
        logHandler = new TestPluginSupport.CapturingLogHandler();
        testLogger.addHandler(logHandler);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mockMpServer != null) {
            mockMpServer.stop(0);
            mockMpServer = null;
        }
        if (testLogger != null && logHandler != null) {
            testLogger.removeHandler(logHandler);
        }
        TestPluginSupport.setStaticPluginInstance(null);
        WebhookHttpServer.stop();
        MercadoPagoAPI.clearTestOverrides();
        AutoPixAPI.setWebhookSecretForTesting(null);
        AutoPixEventDispatcher.clearTestListeners();
        OrderManager.shutdown();
    }

    private static YamlConfiguration configWithToken(String token) {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("token-mp", token);
        cfg.set("automatico.intervalo", 10);
        return cfg;
    }

    // =========================================================================
    // 1. MercadoPagoAPI & MPValidator HTTP Tests
    // =========================================================================

    @Test
    void testMissingOrPlaceholderTokenFailsFastWithoutHttpCall() throws Exception {
        AtomicInteger requests = new AtomicInteger(0);
        mockMpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockMpServer.createContext("/v1/payments", exchange -> {
            requests.incrementAndGet();
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        mockMpServer.start();
        String baseUrl = "http://127.0.0.1:" + mockMpServer.getAddress().getPort() + "/v1/payments";
        MercadoPagoAPI.setApiBaseUrlForTesting(baseUrl);

        assertFalse(MercadoPagoAPI.isValidToken(null));
        assertFalse(MercadoPagoAPI.isValidToken("   "));
        assertFalse(MercadoPagoAPI.isValidToken("SEU TOKEN DO MERCADO PAGO"));

        AutoPix placeholderPlugin = TestPluginSupport.createStubPlugin(
                configWithToken("SEU TOKEN DO MERCADO PAGO"), tempDir.toFile(), true, testLogger);
        AutoPix blankPlugin = TestPluginSupport.createStubPlugin(
                configWithToken("   "), tempDir.toFile(), true, testLogger);

        assertNull(MercadoPagoAPI.createPixPayment(placeholderPlugin, "Steve", "VIP", new BigDecimal("10.00"), "idemp_1"));
        assertNull(MercadoPagoAPI.getPayment(placeholderPlugin, "12345"));
        assertFalse(MercadoPagoAPI.cancelPayment(placeholderPlugin, "12345"));
        assertNull(MercadoPagoAPI.createPixPayment(blankPlugin, "Steve", "VIP", new BigDecimal("10.00"), "idemp_2"));

        UUID uuid = UUID.randomUUID();
        OrderItem item = new OrderItem("vip", "default", "VIP", "vips", 1,
                new BigDecimal("10.00"), new BigDecimal("10.00"), "autopix", null, null,
                Collections.emptyList(), Collections.emptyList());
        OrderManager.createOrderDetailed("Steve", uuid, "VIP", new BigDecimal("10.00"),
                new BigDecimal("10.00"), BigDecimal.ZERO, null, Instant.now().plusSeconds(600), null, List.of(item));

        assertFalse(MPValidator.validateTransactionForPlayer(
                placeholderPlugin, "E1234567890123456789012345678901", uuid, "Steve", null));
        assertEquals(0, requests.get(), "Token ausente ou placeholder jamais deve disparar requisicao HTTP.");
    }

    @Test
    void testRetryBackoffOn429And503SucceedsAnd400And401FailWithoutRetryOrTokenLeak() throws Exception {
        String secretToken = "APP_USR-SECRET-TOKEN-DO-NOT-LOG-99999";
        AtomicInteger createAttempts = new AtomicInteger(0);
        AtomicInteger getAttempts = new AtomicInteger(0);
        AtomicInteger cancelAttempts = new AtomicInteger(0);
        AtomicInteger badAuthAttempts = new AtomicInteger(0);
        AtomicReference<String> capturedIdempotency = new AtomicReference<>();

        mockMpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockMpServer.createContext("/v1/payments", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
            assertEquals("Bearer " + secretToken, authHeader);

            byte[] body;
            int status;
            if ("POST".equalsIgnoreCase(method) && "/v1/payments".equals(path)) {
                capturedIdempotency.set(exchange.getRequestHeaders().getFirst("X-Idempotency-Key"));
                int n = createAttempts.incrementAndGet();
                if (n == 1) {
                    status = 429;
                    body = "{\"message\":\"rate_limit\"}".getBytes(StandardCharsets.UTF_8);
                } else if (n == 2) {
                    status = 503;
                    body = "{\"message\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    status = 201;
                    body = ("{\"id\":987654,\"point_of_interaction\":{\"transaction_data\":{\"qr_code\":\"QR_RETRY_OK\"}}}")
                            .getBytes(StandardCharsets.UTF_8);
                }
            } else if ("GET".equalsIgnoreCase(method) && path.endsWith("/987654")) {
                int n = getAttempts.incrementAndGet();
                if (n == 1) {
                    status = 503;
                    body = "{\"message\":\"temp_error\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    status = 200;
                    body = ("{\"id\":987654,\"status\":\"approved\",\"currency_id\":\"BRL\","
                            + "\"transaction_amount\":29.90,\"transaction_details\":{\"transaction_id\":\"PIXE_RETRY_OK\",\"total_paid_amount\":29.90}}")
                            .getBytes(StandardCharsets.UTF_8);
                }
            } else if ("PUT".equalsIgnoreCase(method) && path.endsWith("/987654")) {
                int n = cancelAttempts.incrementAndGet();
                if (n == 1) {
                    status = 429;
                    body = "{\"message\":\"slow_down\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    status = 200;
                    body = "{\"id\":987654,\"status\":\"cancelled\"}".getBytes(StandardCharsets.UTF_8);
                }
            } else if ("GET".equalsIgnoreCase(method) && path.endsWith("/bad_401")) {
                badAuthAttempts.incrementAndGet();
                status = 401;
                body = ("{\"error\":\"unauthorized\",\"message\":\"Invalid Bearer " + secretToken + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if ("GET".equalsIgnoreCase(method) && path.endsWith("/always_503")) {
                badAuthAttempts.incrementAndGet();
                status = 503;
                body = ("{\"message\":\"down for Bearer " + secretToken + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if ("GET".equalsIgnoreCase(method) && path.endsWith("/bad_400")) {
                badAuthAttempts.incrementAndGet();
                status = 400;
                body = "{\"error\":\"bad_request\",\"message\":\"invalid parameter\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 404;
                body = "{}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        mockMpServer.start();

        String baseUrl = "http://127.0.0.1:" + mockMpServer.getAddress().getPort() + "/v1/payments";
        MercadoPagoAPI.setApiBaseUrlForTesting(baseUrl);
        AutoPix plugin = TestPluginSupport.createStubPlugin(configWithToken(secretToken), tempDir.toFile(), true, testLogger);

        // 1. 429 -> 503 -> 201 on createPixPayment
        PixData created = MercadoPagoAPI.createPixPayment(plugin, "Steve", "VIP", new BigDecimal("29.90"), "idemp_retry_ok");
        assertNotNull(created);
        assertEquals("987654", created.getPaymentId());
        assertEquals("QR_RETRY_OK", created.getQrCode());
        assertEquals(3, createAttempts.get());
        assertEquals("idemp_retry_ok", capturedIdempotency.get());

        // 2. 503 -> 200 on getPayment
        PaymentInfo info = MercadoPagoAPI.getPayment(plugin, "987654");
        assertNotNull(info);
        assertEquals("approved", info.getStatus());
        assertEquals("E_RETRY_OK", info.getTransactionId());
        assertEquals(new BigDecimal("29.90"), info.getPaidAmountDecimal());
        assertEquals(2, getAttempts.get());

        // 3. 429 -> 200 on cancelPayment
        assertTrue(MercadoPagoAPI.cancelPayment(plugin, "987654"));
        assertEquals(2, cancelAttempts.get());

        // 4. Permanent 401 and 400 do NOT retry (1 attempt each)
        badAuthAttempts.set(0);
        assertNull(MercadoPagoAPI.getPayment(plugin, "bad_401"));
        assertEquals(1, badAuthAttempts.get(), "HTTP 401 nao deve sofrer retry.");

        badAuthAttempts.set(0);
        assertNull(MercadoPagoAPI.getPayment(plugin, "bad_400"));
        assertEquals(1, badAuthAttempts.get(), "HTTP 400 nao deve sofrer retry.");

        // 5. Exhausted 503 stops cleanly at MAX_HTTP_ATTEMPTS = 3
        badAuthAttempts.set(0);
        assertNull(MercadoPagoAPI.getPayment(plugin, "always_503"));
        assertEquals(3, badAuthAttempts.get(), "Retries devem ser limitados a 3 tentativas.");

        // 6. Token must NEVER appear in logged warnings
        for (String msg : logHandler.messages) {
            assertFalse(msg.contains(secretToken), "Logs jamais podem expor token-mp: " + msg);
            assertFalse(msg.contains("SECRET-TOKEN-DO-NOT-LOG"), "Logs jamais podem expor parte do token: " + msg);
        }
    }

    @Test
    void testMalformedCreateResponseAndMpValidatorBigDecimalCaseInsensitiveAndManualEligibility() throws Exception {
        String token = "APP_USR-VALIDATOR-TEST-1234";
        AtomicReference<String> searchPayload = new AtomicReference<>("{\"results\":[]}");
        AtomicReference<String> createPayload = new AtomicReference<>("{malformed_json");
        AtomicInteger searchAttempts = new AtomicInteger(0);

        mockMpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockMpServer.createContext("/v1/payments", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            int status;
            byte[] body;
            if ("POST".equalsIgnoreCase(method)) {
                status = 201;
                body = createPayload.get().getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/search")) {
                int n = searchAttempts.incrementAndGet();
                if (n == 1) {
                    status = 429;
                    body = "{\"message\":\"rate_limit\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    status = 200;
                    body = searchPayload.get().getBytes(StandardCharsets.UTF_8);
                }
            } else {
                status = 404;
                body = "{}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        mockMpServer.start();

        MercadoPagoAPI.setApiBaseUrlForTesting("http://127.0.0.1:" + mockMpServer.getAddress().getPort() + "/v1/payments");
        AutoPix plugin = TestPluginSupport.createStubPlugin(configWithToken(token), tempDir.toFile(), true, testLogger);

        // Malformed JSON and missing qr_code return null cleanly
        assertNull(MercadoPagoAPI.createPixPayment(plugin, "Steve", "VIP", new BigDecimal("19.99"), "idemp_malformed"));
        createPayload.set("{\"id\":123,\"point_of_interaction\":{\"transaction_data\":{}}}");
        assertNull(MercadoPagoAPI.createPixPayment(plugin, "Steve", "VIP", new BigDecimal("19.99"), "idemp_no_qr"));

        // Prepare orders for MPValidator:
        // Order A: manual_ PixData, created with "SteveValidator", amount 19.99
        UUID uuid = UUID.randomUUID();
        OrderItem item1999 = new OrderItem("vip_a", "default", "VIP A", "vips", 1,
                new BigDecimal("19.99"), new BigDecimal("19.99"), "autopix", null, null,
                Collections.emptyList(), Collections.emptyList());
        Order manualOrder = OrderManager.createOrderDetailed(
                "SteveValidator", uuid, "VIP A", new BigDecimal("19.99"), new BigDecimal("19.99"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(1800),
                new PixData("manual_validator_1", "QR_MAN_1"), List.of(item1999));

        // Order B: automatic non-manual PixData, amount 19.99 -> must NOT be matched by manual /pix validar
        Order autoOrder = OrderManager.createOrderDetailed(
                "AutoOnlyPlayer", UUID.randomUUID(), "VIP Auto", new BigDecimal("19.99"), new BigDecimal("19.99"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(1800),
                new PixData("999888777", "QR_AUTO_1"), List.of(item1999));

        // 1. Cent mismatch (19.98 vs 19.99) -> rejected
        String txMismatch = "E1111111111111111111111111111111";
        searchPayload.set("{\"results\":[{\"id\":501,\"status\":\"approved\",\"currency_id\":\"BRL\","
                + "\"transaction_amount\":19.98,\"transaction_details\":{\"transaction_id\":\"PIX" + txMismatch
                + "\",\"total_paid_amount\":19.98}}]}");
        searchAttempts.set(0);
        assertFalse(MPValidator.validateTransactionForPlayer(plugin, txMismatch, null, "stevevalidator", null));
        assertFalse(OrderManager.getOrderById(manualOrder.getId()).isValidated());

        // 2. Non-manual automatic order cannot be validated manually even on exact amount
        String txAuto = "E2222222222222222222222222222222";
        searchPayload.set("{\"results\":[{\"id\":502,\"status\":\"approved\",\"currency_id\":\"BRL\","
                + "\"transaction_amount\":19.99,\"transaction_details\":{\"transaction_id\":\"PIX" + txAuto
                + "\",\"total_paid_amount\":19.99}}]}");
        searchAttempts.set(0);
        assertFalse(MPValidator.validateTransactionForPlayer(plugin, txAuto, autoOrder.getPlayerUuid(), "AutoOnlyPlayer", null));
        assertFalse(OrderManager.getOrderById(autoOrder.getId()).isValidated());

        // 3. Exact 19.99 match + case-insensitive player ("stevevalidator" matches "SteveValidator") + retry on 429
        String txExact = "E3333333333333333333333333333333";
        searchPayload.set("{\"results\":[{\"id\":503,\"status\":\"approved\",\"currency_id\":\"BRL\","
                + "\"transaction_amount\":19.99,\"transaction_details\":{\"transaction_id\":\"PIX" + txExact
                + "\",\"total_paid_amount\":19.99}}]}");
        searchAttempts.set(0);
        assertTrue(MPValidator.validateTransactionForPlayer(plugin, txExact, null, "stevevalidator", null));
        assertEquals(2, searchAttempts.get(), "MPValidator deve reutilizar retry/backoff do MercadoPagoAPI.");
        assertEquals(OrderStatus.PAID, OrderManager.getOrderById(manualOrder.getId()).getStatus());
        assertEquals(txExact, OrderManager.getOrderById(manualOrder.getId()).getTransaction());
    }

    // =========================================================================
    // 2. Webhook Hardening (413, 401, 200 on Permanent Rejection, 500 on Transient)
    // =========================================================================

    @Test
    void testWebhookBodyCap413PermanentRejections200AndTransient500Retry() throws Exception {
        Map<String, PaymentInfo> providerPayments = new ConcurrentHashMap<>();
        MercadoPagoAPI.setPaymentLookupOverride((ap, id) -> providerPayments.get(id));

        String secret = "wh_hardening_secret_2026";
        AutoPixAPI.setWebhookSecretForTesting(secret);

        assertTrue(WebhookHttpServer.startEndpoint(null, "127.0.0.1", 0, "/autopix/webhook/mercadopago"));
        int port = WebhookHttpServer.getBoundPort();
        assertTrue(port > 0);
        URI endpoint = URI.create("http://127.0.0.1:" + port + "/autopix/webhook/mercadopago");

        // 1. Body > 64 KB (65537 bytes) -> HTTP 413 Payload Too Large
        String oversizedBody = "{\"data\":{\"id\":\"123\"},\"pad\":\"" + "x".repeat(65600) + "\"}";
        assertEquals(413, postWebhookHttp(endpoint, null, "req-413", oversizedBody));

        // 2. Invalid signature -> HTTP 401
        String smallBody = "{\"id\":9001,\"type\":\"payment\",\"data\":{\"id\":\"mp_perm_amt\"}}";
        assertEquals(401, postWebhookHttp(endpoint, "ts=1,v1=deadbeef", "req-401", smallBody));

        // 3. Permanent rejections (amount_mismatch, currency_mismatch, reference_mismatch):
        //    AutoPixAPI.processWebhookNotification returns false,
        //    WebhookHttpServer returns HTTP 200 (not 500), does NOT deliver, and marks PROCESSED.
        List<PaymentApprovedEvent> approvedEvents = new CopyOnWriteArrayList<>();
        AutoPixEventDispatcher.registerTestListener(ev -> {
            if (ev instanceof PaymentApprovedEvent) approvedEvents.add((PaymentApprovedEvent) ev);
        });

        PixData pdAmt = new PixData("mp_perm_amt", "QR_PERM_AMT");
        Order oAmt = OrderManager.createOrderWithPixData("WhAmt", "VIP", 50.00f, pdAmt);
        providerPayments.put("mp_perm_amt", new PaymentInfo(
                "mp_perm_amt", "E_AMT_BAD", "approved", new BigDecimal("10.00"), "BRL", Integer.toString(oAmt.getId())));

        long nowSec = System.currentTimeMillis() / 1000L;
        String sigAmt = WebhookValidator.computeSignatureHeader("req-perm-amt", "mp_perm_amt", nowSec, secret);
        // Via HTTP -> 200 permanently_rejected
        assertEquals(200, postWebhookHttp(endpoint, sigAmt, "req-perm-amt",
                "{\"id\":9001,\"type\":\"payment\",\"data\":{\"id\":\"mp_perm_amt\"}}"));
        assertFalse(OrderManager.getOrderById(oAmt.getId()).isValidated());
        assertEquals("amount_mismatch", OrderManager.getPixData(oAmt).getStatus());
        try (Connection conn = OrderManager.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT status, last_error FROM autopix_webhook_events WHERE idempotency_key = ?;")) {
            stmt.setString(1, "mp_notif_9001");
            try (ResultSet rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("PROCESSED", rs.getString("status"));
                assertNotNull(rs.getString("last_error"));
            }
        }

        // Direct API contract check: boolean processWebhookNotification returns false on mismatches
        PixData pdCur = new PixData("mp_perm_cur", "QR_PERM_CUR");
        Order oCur = OrderManager.createOrderWithPixData("WhCur", "VIP", 50.00f, pdCur);
        providerPayments.put("mp_perm_cur", new PaymentInfo(
                "mp_perm_cur", "E_CUR_BAD", "approved", new BigDecimal("50.00"), "USD", Integer.toString(oCur.getId())));
        String sigCur = WebhookValidator.computeSignatureHeader("req-perm-cur", "mp_perm_cur", nowSec, secret);
        assertFalse(AutoPixAPI.processWebhookNotification("payment", "mp_perm_cur", "idemp_perm_cur", sigCur, "req-perm-cur", secret));

        PixData pdRef = new PixData("mp_perm_ref", "QR_PERM_REF");
        Order oRef = OrderManager.createOrderWithPixData("WhRef", "VIP", 50.00f, pdRef);
        providerPayments.put("mp_perm_ref", new PaymentInfo(
                "mp_perm_ref", "E_REF_BAD", "approved", new BigDecimal("50.00"), "BRL", "order:999999"));
        String sigRef = WebhookValidator.computeSignatureHeader("req-perm-ref", "mp_perm_ref", nowSec, secret);
        assertFalse(AutoPixAPI.processWebhookNotification("payment", "mp_perm_ref", "idemp_perm_ref", sigRef, "req-perm-ref", secret));

        // 4. Transient provider error -> HTTP 500, allows retry with SAME idempotency_key (mp_notif_9002)
        PixData pdRetry = new PixData("mp_trans_retry", "QR_TRANS_RETRY");
        Order oRetry = OrderManager.createOrderWithPixData("WhRetry", "VIP", 40.00f, pdRetry);
        String sigRetry = WebhookValidator.computeSignatureHeader("req-trans-1", "mp_trans_retry", nowSec, secret);
        String retryBody = "{\"id\":9002,\"type\":\"payment\",\"data\":{\"id\":\"mp_trans_retry\"}}";

        assertEquals(500, postWebhookHttp(endpoint, sigRetry, "req-trans-1", retryBody));
        assertFalse(OrderManager.getOrderById(oRetry.getId()).isValidated());

        providerPayments.put("mp_trans_retry", new PaymentInfo(
                "mp_trans_retry", "E_TRANS_OK", "approved", new BigDecimal("40.00"), "BRL", Integer.toString(oRetry.getId())));
        assertEquals(200, postWebhookHttp(endpoint, sigRetry, "req-trans-1", retryBody));
        assertTrue(OrderManager.getOrderById(oRetry.getId()).isValidated());
        assertEquals(1, approvedEvents.size());
    }

    private static int postWebhookHttp(URI uri, String xSignature, String xRequestId, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            if (xSignature != null) conn.setRequestProperty("x-signature", xSignature);
            if (xRequestId != null) conn.setRequestProperty("x-request-id", xRequestId);
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }
}
