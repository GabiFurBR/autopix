package io.github.warleysr.autopix;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.warleysr.autopix.api.AutoPixAPI;
import io.github.warleysr.autopix.api.CheckoutRequest;
import io.github.warleysr.autopix.api.OrderCreationResult;
import io.github.warleysr.autopix.api.OrderStatus;
import io.github.warleysr.autopix.api.Payment;
import io.github.warleysr.autopix.api.PaymentStatus;
import io.github.warleysr.autopix.cart.CartImpl;
import io.github.warleysr.autopix.cart.CartManager;
import io.github.warleysr.autopix.catalog.CatalogManager;
import io.github.warleysr.autopix.catalog.DeliveryConfig;
import io.github.warleysr.autopix.catalog.DeliveryType;
import io.github.warleysr.autopix.catalog.Offer;
import io.github.warleysr.autopix.catalog.OfferType;
import io.github.warleysr.autopix.catalog.Product;
import io.github.warleysr.autopix.delivery.DeliveryManager;
import io.github.warleysr.autopix.domain.CartItem;
import io.github.warleysr.autopix.domain.DonorInfo;
import io.github.warleysr.autopix.domain.Order;
import io.github.warleysr.autopix.domain.OrderItem;
import io.github.warleysr.autopix.domain.OrderProduct;
import io.github.warleysr.autopix.domain.PaymentInfo;
import io.github.warleysr.autopix.domain.PixData;
import io.github.warleysr.autopix.events.AutoPixEventDispatcher;
import io.github.warleysr.autopix.events.DeliveryCompletedEvent;
import io.github.warleysr.autopix.events.PaymentApprovedEvent;
import io.github.warleysr.autopix.events.PaymentCancelledEvent;
import io.github.warleysr.autopix.mercadopago.MercadoPagoAPI;

class FinancialAndOrderStateTest {

    @TempDir
    Path tempDir;

    private File sqliteFile;

    @BeforeEach
    void setUp() throws Exception {
        TestPluginSupport.setStaticPluginInstance(null);
        OrderManager.setSimulatedMainThreadForTesting(null);
        MercadoPagoAPI.clearTestOverrides();
        AutoPixEventDispatcher.clearTestListeners();
        CartManager.clearAll();
        CatalogManager.setSnapshotForTesting(null);
        sqliteFile = tempDir.resolve("fin-state-test.db").toFile();
        TestPluginSupport.initSqlitePool(sqliteFile);
    }

    @AfterEach
    void tearDown() throws Exception {
        TestPluginSupport.setStaticPluginInstance(null);
        OrderManager.setSimulatedMainThreadForTesting(null);
        MercadoPagoAPI.clearTestOverrides();
        AutoPixEventDispatcher.clearTestListeners();
        CartManager.clearAll();
        CatalogManager.setSnapshotForTesting(null);
        OrderManager.shutdown();
    }

    // =========================================================================
    // 1. Monetary Precision & Discounts
    // =========================================================================

    @Test
    void testBigDecimalExactnessInCartDiscountsFloorClampingAndDomainModels() {
        UUID owner = UUID.randomUUID();
        CartItem item1999 = new CartItem(
                "vip:default", "principal", 0, "vip", "default", "VIP", null, "vips",
                "one_time", null, "BRL", new BigDecimal("19.99"), "autopix", null, null, null,
                Collections.emptyList(), Collections.emptyList(), 1);

        // 19.99 * 15% = 2.9985 -> HALF_UP = 3.00 -> total = 16.99
        CartImpl discounted15 = new CartImpl(owner, List.of(item1999), "PROMO15", 15);
        assertEquals(new BigDecimal("19.99"), discounted15.getSubtotal());
        assertEquals(new BigDecimal("3.00"), discounted15.getDiscount());
        assertEquals(new BigDecimal("16.99"), discounted15.getTotal());

        // Floor clamping: 99% coupon over 0.01 must clamp total >= 0.01 and discount = 0.00
        CartItem itemOneCent = new CartItem(
                "cent:default", "principal", 0, "cent", "default", "CentItem", null, "misc",
                "one_time", null, "BRL", new BigDecimal("0.01"), "autopix", null, null, null,
                Collections.emptyList(), Collections.emptyList(), 1);
        CartImpl clamped99 = new CartImpl(owner, List.of(itemOneCent), "VIP99", 99);
        assertEquals(new BigDecimal("0.01"), clamped99.getSubtotal());
        assertEquals(new BigDecimal("0.01"), clamped99.getTotal());
        assertEquals(new BigDecimal("0.00"), clamped99.getDiscount());

        // Coupon percent edge cases: negative -> 0%, >99 -> 99%, null items -> 0.00
        CartImpl negCoupon = new CartImpl(owner, List.of(item1999), "NEG", -10);
        assertEquals(0, negCoupon.getDiscountPercent());
        assertEquals(new BigDecimal("0.00"), negCoupon.getDiscount());
        assertEquals(new BigDecimal("19.99"), negCoupon.getTotal());

        CartImpl overCoupon = new CartImpl(owner, List.of(item1999), "HUGE", 150);
        assertEquals(99, overCoupon.getDiscountPercent());
        assertEquals(new BigDecimal("0.20"), overCoupon.getTotal());
        assertEquals(new BigDecimal("19.79"), overCoupon.getDiscount());

        CartImpl emptyCart = new CartImpl(owner, null, "PROMO15", 15);
        assertEquals(new BigDecimal("0.00"), emptyCart.getSubtotal());
        assertEquals(new BigDecimal("0.00"), emptyCart.getTotal());

        // Domain BigDecimal precision (including large values that float would lose precision on)
        DonorInfo donor = new DonorInfo("RichPlayer", new BigDecimal("1234567.89"), 4);
        assertEquals(new BigDecimal("1234567.89"), donor.getTotalDecimal());
        assertEquals(1234567.89f, donor.getTotal(), 1.0f);
        assertEquals(4, donor.getOrdersCount());

        DonorInfo nullDonor = new DonorInfo("NullPlayer", (BigDecimal) null, 1);
        assertEquals(new BigDecimal("0.00"), nullDonor.getTotalDecimal());

        OrderProduct op = new OrderProduct("MegaPack", new BigDecimal("987654.32"), null,
                Collections.emptyList(), Collections.emptyList());
        assertEquals(new BigDecimal("987654.32"), op.getPriceDecimal());
        assertEquals(987654.32f, op.getPrice(), 1.0f);

        Order order = new Order("Buyer", owner, "MegaPack",
                new BigDecimal("16.99"), new BigDecimal("19.99"), new BigDecimal("3.00"),
                System.currentTimeMillis());
        assertEquals(new BigDecimal("16.99"), order.getTotal());
        assertEquals(new BigDecimal("19.99"), order.getSubtotal());
        assertEquals(new BigDecimal("3.00"), order.getDiscount());
    }

    @Test
    void testApiCheckoutCouponAndInvalidAmountEdgeCases() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("automatico.ativado", true);
        cfg.set("cupons.VIP15.porcentagem", 15);
        AutoPix stub = TestPluginSupport.createStubPlugin(cfg, tempDir.toFile(), true, null);
        TestPluginSupport.setStaticPluginInstance(stub);

        MercadoPagoAPI.setPaymentCreationOverride((ap, player, prod, price, extRef, idemp) ->
                new PixData("mp_coupon_" + idemp, "QR_COUPON_" + price.toPlainString()));

        Product vip = new Product("vip_1999", "VIP 1999", "vips", true,
                new BigDecimal("19.99"),
                List.of(new Offer("default", "vip_1999", OfferType.ONE_TIME, new BigDecimal("19.99"), null, true)),
                new DeliveryConfig(DeliveryType.AUTOPIX, List.of("say {player}"), null));
        CatalogManager.registerProductForTesting(vip);

        UUID uuid = UUID.randomUUID();
        CartItem item = new CartItem(
                "vip_1999:default", "catalog", 0, "vip_1999", "default", "VIP 1999", null, "vips",
                "one_time", null, "BRL", new BigDecimal("19.99"), "autopix", null, null, null,
                Collections.emptyList(), List.of("say {player}"), 1);

        CheckoutRequest req = new CheckoutRequest(uuid, "idemp_coupon_1999", "VIP15", false, null, null, List.of(item));
        OrderCreationResult result = AutoPixAPI.createOrder(req).toCompletableFuture().get();
        assertTrue(result.isSuccessful());
        assertNotNull(result.getOrder());
        assertEquals(new BigDecimal("16.99"), result.getOrder().getTotal());
        assertEquals(new BigDecimal("19.99"), result.getOrder().getSubtotal());
        assertEquals(new BigDecimal("3.00"), result.getOrder().getDiscount());

        // Null / zero / negative / 3+ decimal amounts rejected cleanly
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Prod", null, null, null, null, null, null, null));
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Prod", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, null, null, null));
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Prod", new BigDecimal("-1.00"), new BigDecimal("-1.00"), BigDecimal.ZERO, null, null, null, null));
        assertNull(OrderManager.createOrderDetailed("P", uuid, "Prod", new BigDecimal("10.005"), new BigDecimal("10.005"), BigDecimal.ZERO, null, null, null, null));
    }

    // =========================================================================
    // 2. Order State Machine, CancelOrder, Deliveries & Concurrency
    // =========================================================================

    @Test
    void testCancelOrderUpdatesAllTablesInvokesMpAndSkipsManualOrSubIds() throws Exception {
        UUID uuid = UUID.randomUUID();
        AtomicInteger mpCancelCalls = new AtomicInteger(0);
        Map<String, PaymentInfo> remote = new ConcurrentHashMap<>();
        MercadoPagoAPI.setPaymentLookupOverride((ap, id) -> remote.get(id));
        MercadoPagoAPI.setPaymentCancellationOverride((ap, id) -> {
            mpCancelCalls.incrementAndGet();
            PaymentInfo cur = remote.get(id);
            if (cur != null) {
                remote.put(id, new PaymentInfo(id, null, "cancelled", cur.getPaidAmountDecimal(), "BRL", cur.getExternalReference()));
            }
            return true;
        });

        // 2a. Real MP charge -> calls MP cancel and updates orders + pix_data + payments
        PixData mpPd = new PixData("900111222", "QR_CANCEL_MP");
        Order mpOrder = OrderManager.createOrderDetailed(
                "CancelPlayer", uuid, "VIP", new BigDecimal("29.90"), new BigDecimal("29.90"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(1800), mpPd, null);
        assertNotNull(mpOrder);
        assertTrue(OrderManager.savePayment(
                new Payment("900111222", "900111222", PaymentStatus.PENDING, "QR_CANCEL_MP", "QR_CANCEL_MP", null, null),
                mpOrder.getId(), new BigDecimal("29.90")));
        remote.put("900111222", new PaymentInfo("900111222", null, "pending", new BigDecimal("29.90"), "BRL", Integer.toString(mpOrder.getId())));

        assertTrue(OrderManager.cancelOrder(mpOrder.getId(), "user_request"));
        assertEquals(1, mpCancelCalls.get(), "Pagamento MP real deve ser cancelado remotamente.");
        assertEquals(OrderStatus.CANCELLED, OrderManager.getOrderById(mpOrder.getId()).getStatus());
        assertEquals("cancelled", OrderManager.getPixData(mpOrder).getStatus());
        assertEquals(PaymentStatus.CANCELLED, OrderManager.getPayment("900111222").getStatus());

        // Re-cancelling a CANCELLED order must be rejected
        assertFalse(OrderManager.cancelOrder(mpOrder.getId(), "duplicate"));

        // 2b. manual_ and sub_pay_ IDs skip remote MP cancellation even with override registered
        int callsBeforeManual = mpCancelCalls.get();
        PixData manualPd = new PixData("manual_abc123", "QR_MANUAL_1");
        Order manualOrder = OrderManager.createOrderWithPixData("ManualCancel", "VIP", 15.00f, manualPd);
        assertTrue(OrderManager.cancelOrder(manualOrder.getId(), "manual_cancel"));
        assertEquals(callsBeforeManual, mpCancelCalls.get(), "IDs manual_ nao devem chamar cancelPayment remoto.");
        assertEquals(OrderStatus.CANCELLED, OrderManager.getOrderById(manualOrder.getId()).getStatus());

        PixData subPd = new PixData("sub_pay_xyz789", "QR_SUB_1");
        Order subOrder = OrderManager.createOrderWithPixData("SubCancel", "VIP", 15.00f, subPd);
        assertTrue(OrderManager.cancelOrder(subOrder.getId(), "sub_cancel"));
        assertEquals(callsBeforeManual, mpCancelCalls.get(), "IDs sub_pay_ nao devem chamar cancelPayment remoto.");

        // 2c. Headless without CancellationProvider override also skips remote MP cancellation cleanly
        MercadoPagoAPI.clearTestOverrides();
        PixData headlessPd = new PixData("888777666", "QR_HEADLESS");
        Order headlessOrder = OrderManager.createOrderWithPixData("HeadlessCancel", "VIP", 20.00f, headlessPd);
        assertTrue(OrderManager.cancelOrder(headlessOrder.getId(), "headless"));
        assertEquals(OrderStatus.CANCELLED, OrderManager.getOrderById(headlessOrder.getId()).getStatus());

        // 2d. Cancelling PAID, DELIVERED, EXPIRED orders must fail
        PixData paidPd = new PixData("PAY-NO-CANCEL", "QR_PAID");
        Order paidOrder = OrderManager.createOrderWithPixData("PaidPlayer", "VIP", 20.00f, paidPd);
        assertTrue(OrderManager.approvePayment(paidPd, paidOrder, "E_PAID_NOCANCEL"));
        assertFalse(OrderManager.cancelOrder(paidOrder.getId(), "too_late"));
        assertTrue(OrderManager.updateOrderStatus(paidOrder.getId(), OrderStatus.DELIVERED));
        assertFalse(OrderManager.cancelOrder(paidOrder.getId(), "already_delivered"));

        Order expiredOrder = OrderManager.createOrder("ExpiredPlayer", "VIP", 20.00f);
        assertTrue(OrderManager.updateOrderStatusIfUnpaid(expiredOrder.getId(), OrderStatus.EXPIRED));
        assertFalse(OrderManager.cancelOrder(expiredOrder.getId(), "already_expired"));
    }

    @Test
    void testStateMachineBlocksRegressionsAndOverwriteOfTerminalUnpaidStates() {
        Order cancelled = OrderManager.createOrder("Term1", "VIP", 10.0f);
        assertTrue(OrderManager.updateOrderStatusIfUnpaid(cancelled.getId(), OrderStatus.CANCELLED));
        assertFalse(OrderManager.approveManualOrder(cancelled, "E_SHOULD_FAIL_1"));
        assertFalse(OrderManager.updateOrderStatusIfUnpaid(cancelled.getId(), OrderStatus.EXPIRED));
        assertFalse(OrderManager.updateOrderStatus(cancelled.getId(), OrderStatus.PAID));
        assertFalse(OrderManager.updateOrderStatus(cancelled.getId(), OrderStatus.PENDING));

        Order expired = OrderManager.createOrder("Term2", "VIP", 10.0f);
        assertTrue(OrderManager.updateOrderStatusIfUnpaid(expired.getId(), OrderStatus.EXPIRED));
        assertFalse(OrderManager.approveManualOrder(expired, "E_SHOULD_FAIL_2"));
        assertFalse(OrderManager.updateOrderStatusIfUnpaid(expired.getId(), OrderStatus.CANCELLED));
        assertFalse(OrderManager.updateOrderStatus(expired.getId(), OrderStatus.PENDING));

        Order failed = OrderManager.createOrder("Term3", "VIP", 10.0f);
        assertTrue(OrderManager.updateOrderStatusIfUnpaid(failed.getId(), OrderStatus.FAILED));
        assertFalse(OrderManager.approveManualOrder(failed, "E_SHOULD_FAIL_3"));
        assertFalse(OrderManager.updateOrderStatusIfUnpaid(failed.getId(), OrderStatus.PENDING));

        // Forward transitions PAID -> DELIVERING -> DELIVERED allowed, backward regressions blocked
        PixData pd = new PixData("PAY-FORWARD-1", "QR-FWD");
        Order order = OrderManager.createOrderWithPixData("FwdPlayer", "VIP", 25.00f, pd);
        assertTrue(OrderManager.approvePayment(pd, order, "E_FWD_TX"));
        assertFalse(OrderManager.updateOrderStatus(order.getId(), OrderStatus.PENDING));
        assertFalse(OrderManager.updateOrderStatus(order.getId(), OrderStatus.CANCELLED));
        assertTrue(OrderManager.updateOrderStatus(order.getId(), OrderStatus.DELIVERING));
        assertFalse(OrderManager.updateOrderStatus(order.getId(), OrderStatus.PAID));
        assertTrue(OrderManager.updateOrderStatus(order.getId(), OrderStatus.DELIVERED));
        assertFalse(OrderManager.updateOrderStatus(order.getId(), OrderStatus.CANCELLED));
        assertFalse(OrderManager.updateOrderStatus(order.getId(), OrderStatus.DELIVERING));
        assertEquals(OrderStatus.DELIVERED, OrderManager.getOrderById(order.getId()).getStatus());
    }

    @Test
    void testReconnectDeliveryDoesNotRefireApprovalOrDiscordAndDeliveringTransitionsToDelivered() throws Exception {
        UUID offlineUuid = UUID.randomUUID();
        String playerName = "ReconnectSafe";
        List<OrderItem> items = List.of(
                new OrderItem("coins", "default", "Coins", "gems", 1,
                        new BigDecimal("15.00"), new BigDecimal("15.00"), "autopix", null, null,
                        Collections.emptyList(), Collections.emptyList()));

        PixData pd = new PixData("PAY-RECONNECT-1", "QR-REC-1");
        Order order = OrderManager.createOrderDetailed(
                playerName, offlineUuid, "Coins", new BigDecimal("15.00"), new BigDecimal("15.00"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(1800), pd, items);
        assertTrue(OrderManager.approvePayment(pd, order, "E_RECONNECT_TX"));
        assertTrue(OrderManager.updateOrderStatus(order.getId(), OrderStatus.DELIVERING));

        List<PaymentApprovedEvent> approvedEvents = new CopyOnWriteArrayList<>();
        List<DeliveryCompletedEvent> completedEvents = new CopyOnWriteArrayList<>();
        AutoPixEventDispatcher.registerTestListener(ev -> {
            if (ev instanceof PaymentApprovedEvent) approvedEvents.add((PaymentApprovedEvent) ev);
            if (ev instanceof DeliveryCompletedEvent) completedEvents.add((DeliveryCompletedEvent) ev);
        });

        // Simulate reconnect via DeliveryManager.processPendingDeliveries(Player)
        DeliveryManager.processPendingDeliveries(TestPluginSupport.createOnlinePlayerProxy(offlineUuid, playerName));

        assertTrue(approvedEvents.isEmpty(), "Reconexao nao pode disparar PaymentApprovedEvent novamente.");
        assertEquals(1, completedEvents.size(), "Reconexao deve concluir a entrega pendente no outbox.");
        assertEquals(OrderStatus.DELIVERED, OrderManager.getOrderById(order.getId()).getStatus(),
                "updateOrderStatusIfAllItemsDelivered deve transicionar DELIVERING -> DELIVERED.");
    }

    @Test
    void testDefaultMainThreadExecutorDropsTasksWhenPluginDisabled() throws Exception {
        AutoPix disabledPlugin = TestPluginSupport.createStubPlugin(new YamlConfiguration(), tempDir.toFile(), false, null);
        TestPluginSupport.setStaticPluginInstance(disabledPlugin);

        UUID uuid = UUID.randomUUID();
        List<OrderItem> items = List.of(
                new OrderItem("skript_drop", "default", "Drop Test", "gems", 1,
                        new BigDecimal("10.00"), new BigDecimal("10.00"), "skript", "drop_handler", null,
                        Collections.emptyList(), Collections.emptyList()));
        PixData pd = new PixData("PAY-DROP-1", "QR-DROP");
        Order order = OrderManager.createOrderDetailed(
                "DropPlayer", uuid, "Drop Test", new BigDecimal("10.00"), new BigDecimal("10.00"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(1800), pd, items);
        assertTrue(OrderManager.approvePayment(pd, order, "E_DROP_TX"));

        List<DeliveryCompletedEvent> completed = new CopyOnWriteArrayList<>();
        AutoPixEventDispatcher.registerTestListener(ev -> {
            if (ev instanceof DeliveryCompletedEvent) completed.add((DeliveryCompletedEvent) ev);
        });

        // Start skript delivery synchronously on test thread to get claimToken
        List<String> tokens = new ArrayList<>();
        AutoPixEventDispatcher.registerTestListener(ev -> {
            if (ev instanceof io.github.warleysr.autopix.events.DeliveryStartedEvent) {
                tokens.add(((io.github.warleysr.autopix.events.DeliveryStartedEvent) ev).getClaimToken());
            }
        });
        DeliveryManager.processOrderDeliveryItemsSync(order, items, uuid, cmd -> {});
        assertEquals(1, tokens.size());

        // Confirm custom delivery while AutoPix.getInstance() is disabled -> DB updates, main-thread dispatch is dropped
        assertTrue(DeliveryManager.confirmCustomDelivery(order.getId(), 0, tokens.get(0)));
        assertTrue(completed.isEmpty(), "defaultMainThreadExecutor deve descartar tarefas quando ap != null && !ap.isEnabled().");
    }

    @Test
    void testConcurrentApprovePaymentProducesSingleApprovalAndSingleOutboxRow() throws Exception {
        UUID uuid = UUID.randomUUID();
        List<OrderItem> items = List.of(
                new OrderItem("vip_conc", "default", "VIP Conc", "vips", 1,
                        new BigDecimal("25.00"), new BigDecimal("25.00"), "autopix", null, null,
                        Collections.emptyList(), List.of("say {player}")));
        PixData pd = new PixData("PAY-RACE-20", "QR-RACE-20");
        Order order = OrderManager.createOrderDetailed(
                "RacePlayer", uuid, "VIP Conc", new BigDecimal("25.00"), new BigDecimal("25.00"),
                BigDecimal.ZERO, null, Instant.now().plusSeconds(1800), pd, items);
        assertNotNull(order);

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger approvals = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    PixData localPd = new PixData("PAY-RACE-20", "QR-RACE-20");
                    localPd.setOrderId(order.getId());
                    Order localOrder = OrderManager.getOrderById(order.getId());
                    if (OrderManager.approvePayment(localPd, localOrder, "E_RACE_TX_" + idx)) {
                        approvals.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        ready.await();
        start.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdownNow();

        assertEquals(1, approvals.get());
        try (Connection conn = OrderManager.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) AS cnt FROM autopix_deliveries WHERE order_id = ?;")) {
            stmt.setInt(1, order.getId());
            try (ResultSet rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("cnt"), "Outbox deve ter exatamente 1 linha apos aprovacoes concorrentes.");
            }
        }
    }

    @Test
    void testOfflinePendingOrderExpirationReconcilesApprovedAndExpiresPending() throws Exception {
        Map<String, PaymentInfo> remote = new ConcurrentHashMap<>();
        AtomicInteger remoteCancels = new AtomicInteger(0);
        MercadoPagoAPI.setPaymentLookupOverride((ap, id) -> remote.get(id));
        MercadoPagoAPI.setPaymentCancellationOverride((ap, id) -> {
            remoteCancels.incrementAndGet();
            PaymentInfo cur = remote.get(id);
            if (cur != null) {
                remote.put(id, new PaymentInfo(id, null, "cancelled", cur.getPaidAmountDecimal(), "BRL", cur.getExternalReference()));
            }
            return true;
        });

        List<PaymentCancelledEvent> expiredEvents = new CopyOnWriteArrayList<>();
        AutoPixEventDispatcher.registerTestListener(ev -> {
            if (ev instanceof PaymentCancelledEvent) expiredEvents.add((PaymentCancelledEvent) ev);
        });

        // Order 1: expired timestamp, offline player, MP says 'pending' -> cancelled remotely + EXPIRED
        UUID u1 = UUID.randomUUID();
        PixData pd1 = new PixData("mp_exp_pend_1", "QR_EXP_1");
        Order o1 = OrderManager.createOrderDetailed(
                "OfflineExp1", u1, "VIP1", new BigDecimal("20.00"), new BigDecimal("20.00"),
                BigDecimal.ZERO, null, Instant.now().minus(5, ChronoUnit.MINUTES), pd1, null);
        OrderManager.savePayment(
                new Payment("mp_exp_pend_1", "mp_exp_pend_1", PaymentStatus.PENDING, "QR_EXP_1", "QR_EXP_1", null, null),
                o1.getId(), new BigDecimal("20.00"));
        remote.put("mp_exp_pend_1", new PaymentInfo("mp_exp_pend_1", null, "pending", new BigDecimal("20.00"), "BRL", Integer.toString(o1.getId())));

        // Order 2: expired timestamp, offline player, MP says 'approved' -> reconciled to PAID instead of expired
        UUID u2 = UUID.randomUUID();
        PixData pd2 = new PixData("mp_exp_appr_2", "QR_EXP_2");
        Order o2 = OrderManager.createOrderDetailed(
                "OfflineExp2", u2, "VIP2", new BigDecimal("30.00"), new BigDecimal("30.00"),
                BigDecimal.ZERO, null, Instant.now().minus(5, ChronoUnit.MINUTES), pd2, null);
        remote.put("mp_exp_appr_2", new PaymentInfo("mp_exp_appr_2", "E_EXP_APPR_2", "approved", new BigDecimal("30.00"), "BRL", Integer.toString(o2.getId())));

        // Order 3: NOT expired -> must remain PENDING
        UUID u3 = UUID.randomUUID();
        PixData pd3 = new PixData("mp_active_3", "QR_ACT_3");
        Order o3 = OrderManager.createOrderDetailed(
                "OfflineActive3", u3, "VIP3", new BigDecimal("40.00"), new BigDecimal("40.00"),
                BigDecimal.ZERO, null, Instant.now().plus(20, ChronoUnit.MINUTES), pd3, null);
        remote.put("mp_active_3", new PaymentInfo("mp_active_3", null, "pending", new BigDecimal("40.00"), "BRL", Integer.toString(o3.getId())));

        // Order 4: legacy expires_at = NULL with backdated created timestamp -> must expire
        PixData pd4 = new PixData("manual_legacy_exp_4", "QR_LEG_EXP_4");
        Order o4 = OrderManager.createOrderDetailed(
                "OfflineLegacy4", UUID.randomUUID(), "VIP4", new BigDecimal("10.00"), new BigDecimal("10.00"),
                BigDecimal.ZERO, null, null, pd4, null);
        try (Connection conn = OrderManager.getConnection();
             PreparedStatement stmt = conn.prepareStatement("UPDATE autopix_orders SET created = ? WHERE id = ?;")) {
            stmt.setTimestamp(1, Timestamp.from(Instant.now().minus(45, ChronoUnit.MINUTES)));
            stmt.setInt(2, o4.getId());
            stmt.executeUpdate();
        }

        OrderManager.processOrderExpirations(null);

        assertEquals(1, remoteCancels.get(), "Apenas a cobranca MP pendente expirada deve ser cancelada remotamente.");
        assertEquals(OrderStatus.EXPIRED, OrderManager.getOrderById(o1.getId()).getStatus());
        assertEquals("cancelled", OrderManager.getPixData(o1).getStatus());
        assertEquals(PaymentStatus.EXPIRED, OrderManager.getPayment("mp_exp_pend_1").getStatus());

        assertEquals(OrderStatus.PAID, OrderManager.getOrderById(o2.getId()).getStatus());
        assertTrue(OrderManager.getOrderById(o2.getId()).isValidated());

        assertEquals(OrderStatus.PENDING, OrderManager.getOrderById(o3.getId()).getStatus());
        assertEquals(OrderStatus.EXPIRED, OrderManager.getOrderById(o4.getId()).getStatus());
        assertEquals(2, expiredEvents.size());
    }
}
