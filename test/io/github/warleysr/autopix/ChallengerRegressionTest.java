package io.github.warleysr.autopix;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.warleysr.autopix.api.AutoPixAPI;
import io.github.warleysr.autopix.api.CheckoutRequest;
import io.github.warleysr.autopix.api.OrderCreationResult;
import io.github.warleysr.autopix.api.OrderStatus;
import io.github.warleysr.autopix.cart.CartImpl;
import io.github.warleysr.autopix.cart.CartManager;
import io.github.warleysr.autopix.catalog.CatalogManager;
import io.github.warleysr.autopix.catalog.DeliveryConfig;
import io.github.warleysr.autopix.catalog.DeliveryType;
import io.github.warleysr.autopix.catalog.Offer;
import io.github.warleysr.autopix.catalog.OfferType;
import io.github.warleysr.autopix.catalog.Product;
import io.github.warleysr.autopix.domain.CartItem;
import io.github.warleysr.autopix.domain.DonorInfo;
import io.github.warleysr.autopix.domain.Order;
import io.github.warleysr.autopix.domain.OrderItem;
import io.github.warleysr.autopix.domain.OrderProduct;
import io.github.warleysr.autopix.domain.PaymentInfo;
import io.github.warleysr.autopix.domain.PixData;
import io.github.warleysr.autopix.events.AutoPixEventDispatcher;
import io.github.warleysr.autopix.events.PaymentApprovedEvent;
import io.github.warleysr.autopix.expansion.AutoPixExpansion;
import io.github.warleysr.autopix.inventory.AutoPixInventoryHolder;
import io.github.warleysr.autopix.inventory.InventoryListener;
import io.github.warleysr.autopix.inventory.InventoryManager;
import io.github.warleysr.autopix.mercadopago.MercadoPagoAPI;
import io.github.warleysr.autopix.mercadopago.WebhookHttpServer;
import io.github.warleysr.autopix.mercadopago.WebhookValidator;
import io.github.warleysr.autopix.qrcode.PixGenerator;

class ChallengerRegressionTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        TestPluginSupport.setStaticPluginInstance(null);
        OrderManager.setSimulatedMainThreadForTesting(null);
        WebhookHttpServer.stop();
        MercadoPagoAPI.clearTestOverrides();
        AutoPixAPI.setWebhookSecretForTesting(null);
        AutoPixEventDispatcher.clearTestListeners();
        CartManager.clearAll();
        CatalogManager.setSnapshotForTesting(null);
        AutoPixExpansion.updateTopDonorsCache(Collections.emptyList());
        AutoPixExpansion.updateGlobalStatsCache(BigDecimal.ZERO, 0, 0);
        AutoPixExpansion.updatePlayerStatsCache(Collections.emptyMap());

        File sqliteFile = tempDir.resolve("challenger-test.db").toFile();
        TestPluginSupport.initSqlitePool(sqliteFile);
    }

    @AfterEach
    void tearDown() throws Exception {
        TestPluginSupport.setStaticPluginInstance(null);
        OrderManager.setSimulatedMainThreadForTesting(null);
        WebhookHttpServer.stop();
        MercadoPagoAPI.clearTestOverrides();
        AutoPixAPI.setWebhookSecretForTesting(null);
        AutoPixEventDispatcher.clearTestListeners();
        CartManager.clearAll();
        CatalogManager.setSnapshotForTesting(null);
        OrderManager.shutdown();
    }

    // =========================================================================
    // 1. Boundary & BigDecimal Adversarial Probes
    // =========================================================================

    @Test
    void probeBigDecimalBoundariesAndPrecision() {
        UUID uuid = UUID.randomUUID();
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Item", new BigDecimal("0.00"), null, null, null, null, null, null));
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Item", new BigDecimal("-1.00"), null, null, null, null, null, null));
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Item", new BigDecimal("0.001"), null, null, null, null, null, null));

        Order largeOrder = OrderManager.createOrderDetailed(
                "Rich", uuid, "Mega", new BigDecimal("999999.99"), new BigDecimal("999999.99"),
                BigDecimal.ZERO, null, null, new PixData("mp_999", "QR_999"), null);
        assertNotNull(largeOrder);
        assertEquals(new BigDecimal("999999.99"), OrderManager.getOrderById(largeOrder.getId()).getTotal());

        assertNull(PixGenerator.generatePayload("123456789", "NeoLabs", "VIP", new BigDecimal("0.00")));
        assertNull(PixGenerator.generatePayload("123456789", "NeoLabs", "VIP", new BigDecimal("-1.00")));
        assertNull(PixGenerator.generatePayload("123456789", "NeoLabs", "VIP", new BigDecimal("0.001")));
        assertNotNull(PixGenerator.generatePayload("123456789", "NeoLabs", "VIP", new BigDecimal("999999.99")));

        OrderProduct op = new OrderProduct("Mega", new BigDecimal("999999.99"), null, List.of(), List.of());
        assertEquals(new BigDecimal("999999.99"), op.getPriceDecimal());

        DonorInfo donor = new DonorInfo("RichDonor", new BigDecimal("999999.99"), 1);
        assertEquals(new BigDecimal("999999.99"), donor.getTotalDecimal());

        OrderItem item = new OrderItem("mega", "default", "Mega", "vips", 1,
                new BigDecimal("999999.99"), new BigDecimal("999999.99"), "autopix", null, null, List.of(), List.of());
        assertEquals(new BigDecimal("999999.99"), item.getUnitPriceDecimal());
        assertEquals(new BigDecimal("999999.99"), item.getLineTotalDecimal());
    }

    @Test
    void probeCouponMinimumFloorClampingInApiCreateOrderMatchesCartImpl() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("automatico.ativado", true);
        cfg.set("cupons.VIP99.porcentagem", 99);
        AutoPix stub = TestPluginSupport.createStubPlugin(cfg, tempDir.toFile(), true, null);
        TestPluginSupport.setStaticPluginInstance(stub);

        MercadoPagoAPI.setPaymentCreationOverride((ap, player, prod, price, extRef, idemp) ->
                new PixData("mp_floor_" + idemp, "QR_FLOOR_" + price.toPlainString()));

        Product centProd = new Product("cent_prod", "Cent Item", "misc", true,
                new BigDecimal("0.01"),
                List.of(new Offer("default", "cent_prod", OfferType.ONE_TIME, new BigDecimal("0.01"), null, true)),
                new DeliveryConfig(DeliveryType.AUTOPIX, List.of("say {player}"), null));
        CatalogManager.registerProductForTesting(centProd);

        UUID uuid = UUID.randomUUID();
        CartItem item = new CartItem(
                "cent_prod:default", "catalog", 0, "cent_prod", "default", "Cent Item", null, "misc",
                "one_time", null, "BRL", new BigDecimal("0.01"), "autopix", null, null, null,
                Collections.emptyList(), List.of("say {player}"), 1);

        // CartImpl clamps 0.01 with 99% coupon to total = 0.01, discount = 0.00
        CartImpl cart = new CartImpl(uuid, List.of(item), "VIP99", 99);
        assertEquals(new BigDecimal("0.01"), cart.getTotal());
        assertEquals(new BigDecimal("0.00"), cart.getDiscount());

        // SPEC §2.2: AutoPixAPI.createOrder must apply the SAME minimum total floor rule (0.01)
        CheckoutRequest req = new CheckoutRequest(uuid, "idemp_floor_99", "VIP99", false, null, null, List.of(item));
        OrderCreationResult result = AutoPixAPI.createOrder(req).toCompletableFuture().get();
        assertTrue(result.isSuccessful(),
                "AutoPixAPI.createOrder must clamp discounted 0.01 subtotal to >= 0.01 instead of failing: " + result.getErrorCode());
        assertNotNull(result.getOrder());
        assertEquals(new BigDecimal("0.01"), result.getOrder().getTotal());
        assertEquals(new BigDecimal("0.00"), result.getOrder().getDiscount());
    }

    @Test
    void probeExpansionTopDonorBigDecimalPrecisionAndEdgeCases() {
        AutoPixExpansion expansion = new AutoPixExpansion();
        AutoPixExpansion.updateTopDonorsCache(List.of(
                new DonorInfo("RichDonor", new BigDecimal("999999.99"), 3)));

        // SPEC §2.2 & §2.1: DonorInfo precision must not degrade via float (999999.99f == 1000000.0f)
        assertEquals("999999,99", expansion.onRequest(null, "top_1_valor"),
                "AutoPixExpansion must use DonorInfo.getTotalDecimal() instead of float getTotal().");
        assertEquals("R$ 999999,99", expansion.onRequest(null, "top_1_valor_formatado"));

        // Edge cases
        assertEquals("---", expansion.onRequest(null, "top_99_nome"));
        assertEquals("---", expansion.onRequest(null, "top_abc_nome"));
        assertEquals("---", expansion.onRequest(null, "top_0_nome"));
        assertEquals("---", expansion.onRequest(null, "top_-1_nome"));
        assertEquals("0,00", expansion.onRequest(null, "jogador_gasto"));
        assertEquals("0", expansion.onRequest(null, "jogador_compras"));
    }

    // =========================================================================
    // 2. State Machine & Race Probes
    // =========================================================================

    @Test
    void probeCancelOrderVsConcurrentApprovePaymentRaceOnlyOneWins() throws Exception {
        for (int round = 0; round < 30; round++) {
            final int r = round;
            String payId = "manual_race_" + r;
            PixData pd = new PixData(payId, "QR_RACE_" + r);
            Order order = OrderManager.createOrderWithPixData("RaceUser" + r, "VIP", 25.00f, pd);
            assertNotNull(order);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<Boolean> cancelFuture = pool.submit(() -> {
                ready.countDown();
                start.await();
                return OrderManager.cancelOrder(order.getId(), "race_cancel");
            });
            Future<Boolean> approveFuture = pool.submit(() -> {
                ready.countDown();
                start.await();
                return OrderManager.approvePayment(pd, order, "E_RACE_" + r);
            });
            ready.await();
            start.countDown();
            boolean cancelled = cancelFuture.get();
            boolean approved = approveFuture.get();
            pool.shutdownNow();

            assertTrue(cancelled ^ approved,
                    "Exatamente um de cancelOrder vs approvePayment deve vencer (round " + round
                            + ", cancelled=" + cancelled + ", approved=" + approved + ")");

            Order reloaded = OrderManager.getOrderById(order.getId());
            if (approved) {
                assertEquals(OrderStatus.PAID, reloaded.getStatus());
                assertEquals("approved", OrderManager.getPixData(reloaded).getStatus());
            } else {
                assertEquals(OrderStatus.CANCELLED, reloaded.getStatus());
                assertEquals("cancelled", OrderManager.getPixData(reloaded).getStatus());
            }
        }
    }

    @Test
    void probeCancelOrderWhenMpApprovedReconcilesInsteadOfCancelling() {
        AtomicInteger mpCancelCalls = new AtomicInteger(0);
        PixData pd = new PixData("mp_already_paid_1", "QR_PAID_ALREADY");
        Order order = OrderManager.createOrderWithPixData("PaidBeforeCancel", "VIP", 30.00f, pd);
        assertNotNull(order);

        MercadoPagoAPI.setPaymentLookupOverride((ap, id) ->
                new PaymentInfo(id, "E_MP_APPROVED_1", "approved", new BigDecimal("30.00"), "BRL", Integer.toString(order.getId())));
        MercadoPagoAPI.setPaymentCancellationOverride((ap, id) -> {
            mpCancelCalls.incrementAndGet();
            return true;
        });

        assertFalse(OrderManager.cancelOrder(order.getId(), "player_cancel"));
        assertEquals(0, mpCancelCalls.get());
        Order reloaded = OrderManager.getOrderById(order.getId());
        assertEquals(OrderStatus.PAID, reloaded.getStatus());
        assertTrue(reloaded.isValidated());
        assertEquals("approved", OrderManager.getPixData(reloaded).getStatus());
    }

    @Test
    void probeInvalidOrderStatusTransitionsRejected() {
        PixData pd = new PixData("mp_trans_inv", "QR_INV");
        Order ord = OrderManager.createOrderWithPixData("StateUser", "VIP", 15.00f, pd);
        assertTrue(OrderManager.approvePayment(pd, ord, "E_STATE_1"));
        assertTrue(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.DELIVERED));

        assertFalse(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.PAID));
        assertFalse(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.PENDING));
        assertFalse(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.CANCELLED));

        assertTrue(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.REFUNDED));
        assertFalse(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.DELIVERED));
        assertFalse(OrderManager.updateOrderStatus(ord.getId(), OrderStatus.PAID));
    }

    @Test
    void probeWebhookConcurrentDuplicateNotificationsAndMalformedSecurityCases() throws Exception {
        String payId = "mp_wh_slow_race";
        PixData pd = new PixData(payId, "QR_WH_RACE");
        Order order = OrderManager.createOrderWithPixData("SlowWhPlayer", "VIP", 50.00f, pd);
        assertNotNull(order);

        AtomicInteger lookupCalls = new AtomicInteger(0);
        MercadoPagoAPI.setPaymentLookupOverride((ap, id) -> {
            lookupCalls.incrementAndGet();
            Thread.sleep(150);
            return new PaymentInfo(id, "E_WH_RACE_TX", "approved",
                    new BigDecimal("50.00"), "BRL", Integer.toString(order.getId()));
        });

        List<PaymentApprovedEvent> approvedEvents = new CopyOnWriteArrayList<>();
        AutoPixEventDispatcher.registerTestListener(ev -> {
            if (ev instanceof PaymentApprovedEvent) approvedEvents.add((PaymentApprovedEvent) ev);
        });

        String secret = "wh_race_secret_123";
        AutoPixAPI.setWebhookSecretForTesting(secret);
        assertTrue(WebhookHttpServer.startEndpoint(null, "127.0.0.1", 0, "/autopix/webhook/mercadopago"));
        int port = WebhookHttpServer.getBoundPort();
        URI endpoint = URI.create("http://127.0.0.1:" + port + "/autopix/webhook/mercadopago");

        long nowSec = System.currentTimeMillis() / 1000L;
        String sig1 = WebhookValidator.computeSignatureHeader("req-race-1", payId, nowSec, secret);
        String sig2 = WebhookValidator.computeSignatureHeader("req-race-2", payId, nowSec, secret);
        String body1 = "{\"id\":10001,\"type\":\"payment\",\"data\":{\"id\":\"" + payId + "\"}}";
        String body2 = "{\"id\":10002,\"type\":\"payment\",\"data\":{\"id\":\"" + payId + "\"}}";

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Integer> r1 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return postWebhookHttp(endpoint, sig1, "req-race-1", body1);
        });
        Future<Integer> r2 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return postWebhookHttp(endpoint, sig2, "req-race-2", body2);
        });
        ready.await();
        go.countDown();
        assertEquals(200, r1.get());
        assertEquals(200, r2.get());
        pool.shutdownNow();

        assertEquals(1, approvedEvents.size(), "Notificacoes simultaneas do mesmo data.id nao podem duplicar aprovacao.");
        assertTrue(OrderManager.getOrderById(order.getId()).isValidated());

        // Malformed JSON -> missing_data_id -> 400
        assertEquals(400, postWebhookHttp(endpoint, sig1, "req-bad-json", "{malformed_json"));

        // Missing x-signature -> 401
        assertEquals(401, postWebhookHttp(endpoint, null, "req-nosig", body1));

        // Expired timestamp skew (> 300s past and future) -> 401
        long expiredPast = nowSec - 305L;
        long expiredFuture = nowSec + 305L;
        String expiredSigPast = WebhookValidator.computeSignatureHeader("req-exp-1", payId, expiredPast, secret);
        String expiredSigFuture = WebhookValidator.computeSignatureHeader("req-exp-2", payId, expiredFuture, secret);
        assertEquals(401, postWebhookHttp(endpoint, expiredSigPast, "req-exp-1", body1));
        assertEquals(401, postWebhookHttp(endpoint, expiredSigFuture, "req-exp-2", body1));

        // Negative Content-Length raw HTTP probe -> handled cleanly without server crash
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(3000);
            String rawReq = "POST /autopix/webhook/mercadopago HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Content-Length: -5\r\n"
                    + "Connection: close\r\n\r\n";
            sock.getOutputStream().write(rawReq.getBytes(StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            byte[] buf = new byte[512];
            int n = sock.getInputStream().read(buf);
            assertTrue(n > 0);
            String resp = new String(buf, 0, n, StandardCharsets.US_ASCII);
            assertTrue(resp.contains("HTTP/1.1 4"), "Negative Content-Length should be rejected with 4xx, got: " + resp);
        }
    }

    // =========================================================================
    // 3. Menu / Inventory / QR / Security / YAML Probes
    // =========================================================================

    @Test
    void probeDeliverPaymentMapSafelyNeverOverwritesInventoryOrHotbar() {
        ItemStack mapItem = stubItem(Material.FILLED_MAP);
        ItemStack sword = stubItem(Material.DIAMOND_SWORD);
        ItemStack stone = stubItem(Material.STONE);

        // Case 1: Completely full 36-slot inventory -> returns false, zero items overwritten
        ItemStack[] fullContents = new ItemStack[41];
        for (int i = 0; i < 36; i++) {
            fullContents[i] = i == 0 ? sword : stone;
        }
        AtomicInteger heldSlot = new AtomicInteger(0);
        Player fullPlayer = createPlayerWithInventory(UUID.randomUUID(), "FullPlayer", fullContents, heldSlot);
        assertFalse(InventoryManager.deliverPaymentMapSafely(fullPlayer, mapItem));
        assertEquals(Material.DIAMOND_SWORD, fullContents[0].getType());
        for (int i = 1; i < 36; i++) {
            assertEquals(Material.STONE, fullContents[i].getType());
        }

        // Case 2: Hotbar 0..8 full (held slot 0 = sword), 1 free non-held storage slot (20) -> places at 20, held item untouched
        ItemStack[] oneFreeNonHeld = new ItemStack[41];
        for (int i = 0; i < 36; i++) {
            if (i == 20) continue;
            oneFreeNonHeld[i] = i == 0 ? sword : stone;
        }
        AtomicInteger heldSlot2 = new AtomicInteger(0);
        Player oneFreePlayer = createPlayerWithInventory(UUID.randomUUID(), "OneFreePlayer", oneFreeNonHeld, heldSlot2);
        assertTrue(InventoryManager.deliverPaymentMapSafely(oneFreePlayer, mapItem));
        assertEquals(Material.DIAMOND_SWORD, oneFreeNonHeld[0].getType());
        assertEquals(Material.FILLED_MAP, oneFreeNonHeld[20].getType());
        assertEquals(0, heldSlot2.get(), "Held slot must not change when placed in storage slot.");
    }

    @Test
    void probeInventoryDragCancelledAndHistoryOwnershipAndQuitCleanup() throws Exception {
        InventoryListener listener = new InventoryListener();
        AutoPixInventoryHolder shopHolder = new AutoPixInventoryHolder(AutoPixInventoryHolder.MenuType.SHOP, "principal", null);
        Inventory topInv = (Inventory) Proxy.newProxyInstance(
                Inventory.class.getClassLoader(),
                new Class<?>[]{Inventory.class},
                (p, m, a) -> {
                    if ("getHolder".equals(m.getName())) return shopHolder;
                    if ("getSize".equals(m.getName())) return 54;
                    if ("getType".equals(m.getName())) return InventoryType.CHEST;
                    return defaultValue(m.getReturnType());
                });

        Player p1 = TestPluginSupport.createOnlinePlayerProxy(UUID.randomUUID(), "PlayerOne");
        InventoryView view = (InventoryView) Proxy.newProxyInstance(
                InventoryView.class.getClassLoader(),
                new Class<?>[]{InventoryView.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getTopInventory": return topInv;
                        case "getBottomInventory": return topInv;
                        case "getPlayer": return p1;
                        case "getTitle": return "Loja";
                        case "getType": return InventoryType.CHEST;
                        default: return defaultValue(m.getReturnType());
                    }
                });

        InventoryDragEvent dragEvent = new InventoryDragEvent(
                view, null, stubItem(Material.STONE), false,
                Map.of(0, stubItem(Material.STONE)));
        listener.onDrag(dragEvent);
        assertTrue(dragEvent.isCancelled(), "InventoryDragEvent inside AutoPixInventoryHolder must be cancelled.");

        // Two-player confirmation session isolation & onQuit cleanup probe
        AutoPixInventoryHolder holderA = new AutoPixInventoryHolder(AutoPixInventoryHolder.MenuType.CONFIRM, "confirmar", "PlayerA");
        holderA.setConfirmationSnapshot("principal", 4,
                new OrderProduct("VIP_A", new BigDecimal("10.00"), null, List.of(), List.of()),
                new BigDecimal("10.00"), null, 0);
        AutoPixInventoryHolder holderB = new AutoPixInventoryHolder(AutoPixInventoryHolder.MenuType.CONFIRM, "confirmar", "PlayerB");
        holderB.setConfirmationSnapshot("principal", 5,
                new OrderProduct("VIP_B", new BigDecimal("50.00"), null, List.of(), List.of()),
                new BigDecimal("42.50"), "PROMO15", 15);
        assertEquals("VIP_A", holderA.getConfirmProduct().getProduct());
        assertEquals("VIP_B", holderB.getConfirmProduct().getProduct());
        assertEquals(new BigDecimal("10.00"), holderA.getConfirmFinalPrice());
        assertEquals(new BigDecimal("42.50"), holderB.getConfirmFinalPrice());
        assertEquals("PROMO15", holderB.getConfirmCoupon());

        // History slot orderId ownership check via isOrderOwnedByPlayer reflection / behavior
        // Create an order owned by PlayerA, verify PlayerB clicking HISTORY slot does not cancel it
        UUID uuidA = UUID.randomUUID();
        Order orderA = OrderManager.createOrderDetailed(
                "PlayerA", uuidA, "VIP", new BigDecimal("20.00"), new BigDecimal("20.00"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(600),
                new PixData("manual_own_a", "QR_OWN_A"), null);
        assertNotNull(orderA);

        var method = InventoryListener.class.getDeclaredMethod("isOrderOwnedByPlayer", Order.class, Player.class);
        method.setAccessible(true);
        Player playerA = TestPluginSupport.createOnlinePlayerProxy(uuidA, "PlayerA");
        Player playerB = TestPluginSupport.createOnlinePlayerProxy(UUID.randomUUID(), "PlayerB");
        assertTrue((Boolean) method.invoke(null, orderA, playerA));
        assertFalse((Boolean) method.invoke(null, orderA, playerB));

        // onQuit cleanup clears pending confirmation/discount/cart-coupon maps without NPE
        listener.onQuit(new org.bukkit.event.player.PlayerQuitEvent(
                playerA, Component.text("quit"), org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED));
    }

    @Test
    void probeRedactSensitiveUrlsAndYamlConfigsValidity() {
        String pg = OrderManager.redactSensitive("Error connecting to postgresql://user:secret@host/db");
        assertFalse(pg.contains("secret"));
        assertTrue(pg.contains("postgresql://user:***@host/db"));

        String wh = OrderManager.redactSensitive("Failed POST https://discord.com/api/webhooks/123456/AbCdEf");
        assertFalse(wh.contains("AbCdEf"));
        assertTrue(wh.contains("https://discord.com/api/webhooks/***"));

        String bearer = OrderManager.redactSensitive("401 Bearer APP_USR-1234-secret rejected");
        assertFalse(bearer.contains("APP_USR-1234-secret"));

        String npg = OrderManager.redactSensitive("auth failed for token npg_AbC123xyz");
        assertFalse(npg.contains("npg_AbC123xyz"));

        // YAML syntax validity
        YamlConfiguration pluginYml = YamlConfiguration.loadConfiguration(new File("plugin.yml"));
        assertEquals("BetterAutoPix", pluginYml.getString("name"));
        assertEquals("io.github.warleysr.autopix.AutoPix", pluginYml.getString("main"));
        assertEquals("1.21", pluginYml.getString("api-version"));

        YamlConfiguration configYml = YamlConfiguration.loadConfiguration(new File("config.yml"));
        assertTrue(configYml.isConfigurationSection("database"));
        assertTrue(configYml.isConfigurationSection("sons"));
        assertTrue(configYml.isConfigurationSection("automatico.webhook"));

        YamlConfiguration msgYml = YamlConfiguration.loadConfiguration(new File("mensagens.yml"));
        assertTrue(msgYml.contains("validar-modo-automatico"));
        assertTrue(msgYml.contains("ajuda-autopix"));

        YamlConfiguration catYml = YamlConfiguration.loadConfiguration(new File("catalog.yml"));
        assertTrue(catYml.isConfigurationSection("catalog"));
    }

    private static ItemStack stubItem(Material mat) {
        return new ItemStack() {
            @Override
            public Material getType() {
                return mat;
            }

            @Override
            public boolean hasItemMeta() {
                return false;
            }

            @Override
            public int getAmount() {
                return 1;
            }

            @Override
            public int getMaxStackSize() {
                return 64;
            }
        };
    }

    private static Player createPlayerWithInventory(UUID uuid, String name, ItemStack[] contents, AtomicInteger heldSlot) {
        PlayerInventory inv = (PlayerInventory) Proxy.newProxyInstance(
                PlayerInventory.class.getClassLoader(),
                new Class<?>[]{PlayerInventory.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getHeldItemSlot":
                            return heldSlot.get();
                        case "setHeldItemSlot":
                            heldSlot.set((Integer) args[0]);
                            return null;
                        case "getItem":
                            int idx = (Integer) args[0];
                            return (idx >= 0 && idx < contents.length) ? contents[idx] : null;
                        case "setItem":
                            int sIdx = (Integer) args[0];
                            if (sIdx >= 0 && sIdx < contents.length) {
                                contents[sIdx] = (ItemStack) args[1];
                            }
                            return null;
                        case "getContents":
                            return contents;
                        case "firstEmpty":
                            for (int i = 0; i < 36; i++) {
                                if (contents[i] == null || contents[i].getType() == Material.AIR) {
                                    return i;
                                }
                            }
                            return -1;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });

        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getUniqueId": return uuid;
                        case "getName": return name;
                        case "isOnline": return true;
                        case "getInventory": return inv;
                        default: return defaultValue(method.getReturnType());
                    }
                });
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

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive()) return null;
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == double.class) return 0.0d;
        if (returnType == float.class) return 0.0f;
        if (returnType == short.class) return (short) 0;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == char.class) return '\0';
        return null;
    }
}
