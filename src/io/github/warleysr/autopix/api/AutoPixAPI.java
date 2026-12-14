package io.github.warleysr.autopix.api;

import java.awt.image.BufferedImage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import io.github.warleysr.autopix.AutoPix;
import io.github.warleysr.autopix.FoliaScheduler;
import io.github.warleysr.autopix.MSG;
import io.github.warleysr.autopix.OrderManager;
import io.github.warleysr.autopix.SoundManager;
import io.github.warleysr.autopix.TimeManager;
import io.github.warleysr.autopix.api.OrderStatus;
import io.github.warleysr.autopix.cart.CartManager;
import io.github.warleysr.autopix.catalog.CatalogManager;
import io.github.warleysr.autopix.catalog.CustomDonationConfig;
import io.github.warleysr.autopix.catalog.DeliveryConfig;
import io.github.warleysr.autopix.catalog.Offer;
import io.github.warleysr.autopix.catalog.Product;
import io.github.warleysr.autopix.delivery.DeliveryManager;
import io.github.warleysr.autopix.domain.CartItem;
import io.github.warleysr.autopix.domain.Order;
import io.github.warleysr.autopix.domain.OrderItem;
import io.github.warleysr.autopix.domain.OrderProduct;
import io.github.warleysr.autopix.domain.PixData;
import io.github.warleysr.autopix.events.AutoPixEventDispatcher;
import io.github.warleysr.autopix.events.CheckoutFailedEvent;
import io.github.warleysr.autopix.events.OrderCreatedEvent;
import io.github.warleysr.autopix.inventory.InventoryManager;
import io.github.warleysr.autopix.mercadopago.MercadoPagoAPI;
import io.github.warleysr.autopix.mercadopago.WebhookValidator;
import io.github.warleysr.autopix.qrcode.ImageCreator;
import io.github.warleysr.autopix.qrcode.PixGenerator;
import io.github.warleysr.autopix.subscription.SubscriptionManager;

/**
 * Public integration API for Skript, Webhooks, and server integrations.
 * Provides modern asynchronous CompletionStage-based operations and backwards-compatible helpers.
 */
public final class AutoPixAPI {

    public enum WebhookProcessOutcome {
        PROCESSED,
        PERMANENTLY_REJECTED,
        UNAUTHORIZED,
        IGNORED,
        TRANSIENT_FAILURE
    }

    private static final class WebhookLock {
        int activeUsers;
    }

    private static final int MAX_WEBHOOK_LOCKS = 4096;
    private static volatile String webhookSecretOverride;
    private static final ConcurrentHashMap<String, WebhookLock> WEBHOOK_PAYMENT_LOCKS = new ConcurrentHashMap<>();

    private AutoPixAPI() {
    }

    public static void setWebhookSecretForTesting(String secret) {
        webhookSecretOverride = secret;
    }

    public static String getConfiguredWebhookSecret() {
        if (webhookSecretOverride != null) {
            return webhookSecretOverride;
        }
        AutoPix plugin = AutoPix.getInstance();
        if (plugin != null && plugin.getConfig() != null) {
            String autoSecret = plugin.getConfig().getString("automatico.webhook.secret", "");
            if (autoSecret != null && !autoSecret.trim().isEmpty()) {
                return autoSecret.trim();
            }
            String cfgSecret = plugin.getConfig().getString("mercadopago.webhook.secret", "");
            if (cfgSecret != null && !cfgSecret.trim().isEmpty()) {
                return cfgSecret.trim();
            }
        }
        return null;
    }

    private static void requireMainThread() {
        if (Bukkit.getServer() != null && !FoliaScheduler.isServerTickThread()) {
            throw new IllegalStateException("AutoPixAPI deve ser chamada pela thread principal do servidor.");
        }
    }

    private static boolean isAvailable() {
        if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
            return false;
        }
        AutoPix plugin = AutoPix.getInstance();
        if (plugin != null) {
            return plugin.isEnabled();
        }
        return true;
    }

    private static <T> void completeOnMainThread(AutoPix plugin, CompletableFuture<T> future, T value) {
        if (plugin != null && plugin.isEnabled() && Bukkit.getServer() != null && !FoliaScheduler.isServerTickThread()) {
            FoliaScheduler.runGlobal(plugin, () -> future.complete(value));
        } else {
            future.complete(value);
        }
    }

    private static void runAsyncOrNow(AutoPix plugin, Runnable task) {
        if (plugin != null && plugin.isEnabled() && Bukkit.getServer() != null) {
            FoliaScheduler.runAsync(plugin, task);
        } else {
            task.run();
        }
    }

    // =========================================================================
    // Modern Asynchronous API (CompletionStage / CompletableFuture)
    // =========================================================================

    public static CompletionStage<OrderCreationResult> createOrder(CheckoutRequest request) {
        CompletableFuture<OrderCreationResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future,
                    OrderCreationResult.failure("service_unavailable", "O banco de dados do BetterAutoPix ainda não está pronto."));
            return future;
        }

        if (request == null) {
            completeOnMainThread(plugin, future,
                    OrderCreationResult.failure("invalid_request", "Requisição de checkout nula."));
            return future;
        }

        UUID playerUuid = request.getPlayerUuid();
        if (playerUuid == null) {
            completeOnMainThread(plugin, future,
                    OrderCreationResult.failure("missing_player", "UUID do jogador não informado."));
            return future;
        }

        runAsyncOrNow(plugin, () -> {
            try {
                if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
                    completeOnMainThread(plugin, future,
                            OrderCreationResult.failure("service_unavailable", "Serviço temporariamente indisponível."));
                    return;
                }

                String idempotencyKey = request.getIdempotencyKey() != null && !request.getIdempotencyKey().trim().isEmpty()
                        ? request.getIdempotencyKey().trim()
                        : null;

                if (idempotencyKey != null) {
                    Order existingOrder = OrderManager.getOrderByIdempotencyKey(idempotencyKey);
                    if (existingOrder != null) {
                        Payment existingPayment = OrderManager.getPaymentByOrderId(existingOrder.getId());
                        completeOnMainThread(plugin, future, OrderCreationResult.success(existingOrder, existingPayment));
                        return;
                    }
                }

                List<OrderItem> orderItems = new ArrayList<>();
                BigDecimal subtotal = BigDecimal.ZERO;
                String couponCode = null;
                boolean isCustomDonation = request.getCustomDonationAmount() != null;

                if (isCustomDonation) {
                    CustomDonationConfig donationCfg = CatalogManager.getCustomDonationConfig();
                    if (donationCfg == null || !donationCfg.isEnabled()) {
                        completeOnMainThread(plugin, future,
                                OrderCreationResult.failure("donations_disabled", "Doações personalizadas estão desativadas."));
                        return;
                    }
                    BigDecimal validatedDonation;
                    try {
                        validatedDonation = donationCfg.validateAndNormalize(request.getCustomDonationAmount());
                    } catch (IllegalArgumentException ex) {
                        completeOnMainThread(plugin, future,
                                OrderCreationResult.failure("invalid_donation_amount", ex.getMessage()));
                        return;
                    }

                    DeliveryConfig deliv = donationCfg.getDelivery();
                    String delivType = deliv != null && deliv.getType() != null
                            ? deliv.getType().name().toLowerCase(Locale.ROOT)
                            : "skript";
                    String delivHandler = deliv != null && deliv.getHandler() != null
                            ? deliv.getHandler()
                            : "custom_donation_reward";
                    List<String> cmds = deliv != null ? deliv.getCommands() : Collections.emptyList();
                    String categoryId = donationCfg.getCategory() != null ? donationCfg.getCategory() : "donations";
                    String productTitle = String.format(Locale.ROOT, "Doacao Personalizada R$ %.2f", validatedDonation);

                    OrderItem donationItem = new OrderItem(
                            "custom_donation",
                            "custom",
                            productTitle,
                            "Doacao de valor livre validada pelo servidor",
                            categoryId,
                            "ONE_TIME",
                            null,
                            "BRL",
                            1,
                            validatedDonation,
                            validatedDonation,
                            delivType,
                            delivHandler,
                            null,
                            Collections.emptyList(),
                            cmds
                    );
                    orderItems.add(donationItem);
                    subtotal = validatedDonation;
                    if (idempotencyKey == null) {
                        idempotencyKey = "donation_" + playerUuid + "_" + validatedDonation.toPlainString() + "_" + System.nanoTime();
                    }
                } else {
                    Cart cart = CartManager.getCart(playerUuid);
                    List<CartItem> cartItems = request.getCustomItems() != null && !request.getCustomItems().isEmpty()
                            ? request.getCustomItems()
                            : new ArrayList<>(cart.getItems());

                    if (cartItems.isEmpty()) {
                        completeOnMainThread(plugin, future,
                                OrderCreationResult.failure("empty_cart", "O carrinho está vazio."));
                        return;
                    }

                    for (CartItem item : cartItems) {
                        if (item.getQuantity() <= 0) {
                            completeOnMainThread(plugin, future,
                                    OrderCreationResult.failure("invalid_quantity", "Quantidade inválida no carrinho."));
                            return;
                        }
                        OrderItem snapshotItem = revalidateCartItemForCheckout(item);
                        if (snapshotItem == null) {
                            completeOnMainThread(plugin, future,
                                    OrderCreationResult.failure("invalid_catalog_item",
                                            "O produto ou oferta '" + item.getProductId() + "' não está mais disponível ou é inválido."));
                            return;
                        }
                        subtotal = subtotal.add(snapshotItem.getLineTotalDecimal()).setScale(2, RoundingMode.HALF_UP);
                        orderItems.add(snapshotItem);
                    }

                    couponCode = request.getCoupon() != null ? request.getCoupon() : cart.getCoupon();
                    if (idempotencyKey == null) {
                        idempotencyKey = CartManager.getCheckoutIdempotencyKey(playerUuid);
                    }

                    Order existingByCartKey = OrderManager.getOrderByIdempotencyKey(idempotencyKey);
                    if (existingByCartKey != null) {
                        Payment existingPayment = OrderManager.getPaymentByOrderId(existingByCartKey.getId());
                        completeOnMainThread(plugin, future, OrderCreationResult.success(existingByCartKey, existingPayment));
                        return;
                    }
                }

                int discountPercent = 0;
                if (!isCustomDonation && couponCode != null && !couponCode.trim().isEmpty()) {
                    discountPercent = CartManager.validateCouponPercent(couponCode);
                }

                BigDecimal discount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                BigDecimal calcTotal = subtotal.setScale(2, RoundingMode.HALF_UP);
                BigDecimal minTotal = new BigDecimal("0.01");
                if (discountPercent > 0 && subtotal.compareTo(BigDecimal.ZERO) > 0) {
                    discount = subtotal.multiply(BigDecimal.valueOf(discountPercent))
                            .divide(BigDecimal.valueOf(100L), 2, RoundingMode.HALF_UP);
                    calcTotal = subtotal.subtract(discount).setScale(2, RoundingMode.HALF_UP);
                    if (subtotal.compareTo(minTotal) >= 0 && calcTotal.compareTo(minTotal) < 0) {
                        calcTotal = minTotal;
                        discount = subtotal.subtract(calcTotal).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                    }
                }

                final BigDecimal total = calcTotal;
                if (!PixGenerator.isValidCurrencyAmount(total)) {
                    completeOnMainThread(plugin, future,
                            OrderCreationResult.failure("invalid_total", "O valor total do pedido deve ser de pelo menos R$ 0,01 e com no máximo 2 casas decimais."));
                    return;
                }

                String playerName = resolvePlayerName(playerUuid);
                String summary = buildSummary(orderItems);

                boolean automaticMode = plugin == null || plugin.getConfig() == null
                        || plugin.getConfig().getBoolean("automatico.ativado", true);
                int maxMinutes = (plugin != null && plugin.getConfig() != null)
                        ? Math.max(1, plugin.getConfig().getInt("mapa.tempo-pagar", 30))
                        : 30;
                Instant expiresAt = Instant.now().plusSeconds(maxMinutes * 60L);

                PixData pixData = null;
                String qrPayload = null;
                String paymentId = null;

                if (automaticMode) {
                    pixData = MercadoPagoAPI.createPixPayment(plugin, playerName, summary, total, idempotencyKey);
                    if (pixData == null) {
                        completeOnMainThread(plugin, future,
                                OrderCreationResult.failure("mercadopago_error", "Falha ao gerar cobrança no Mercado Pago."));
                        return;
                    }
                    qrPayload = pixData.getQrCode();
                    paymentId = pixData.getPaymentId();
                } else {
                    try {
                        String pixKey = AutoPix.getPixKey() != null ? AutoPix.getPixKey() : "123456789";
                        String pixName = AutoPix.getPixName() != null ? AutoPix.getPixName() : "BetterAutoPix";
                        qrPayload = PixGenerator.generatePayload(pixKey, pixName, summary, total);
                    } catch (Exception ex) {
                        qrPayload = null;
                    }
                    paymentId = "manual_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                    if (qrPayload != null) {
                        pixData = new PixData(paymentId, qrPayload);
                    }
                }

                if (qrPayload == null || qrPayload.trim().isEmpty()) {
                    if (pixData != null && automaticMode) {
                        try { MercadoPagoAPI.cancelPayment(plugin, pixData.getPaymentId()); } catch (Exception ignored) {}
                    }
                    completeOnMainThread(plugin, future,
                            OrderCreationResult.failure("empty_qr", "QR code retornado vazio."));
                    return;
                }

                Payment payment = new Payment(
                        paymentId, paymentId, PaymentStatus.PENDING,
                        qrPayload, qrPayload, null, expiresAt);

                Order order = OrderManager.createOrderDetailed(
                        playerName, playerUuid, summary, total, subtotal, discount,
                        couponCode, expiresAt, pixData, orderItems, idempotencyKey);

                if (order == null) {
                    if (pixData != null && automaticMode) {
                        try { MercadoPagoAPI.cancelPayment(plugin, pixData.getPaymentId()); } catch (Exception ignored) {}
                    }
                    completeOnMainThread(plugin, future,
                            OrderCreationResult.failure("database_error", "Erro ao salvar o pedido no banco de dados."));
                    return;
                }

                OrderManager.savePayment(payment, order.getId(), total);

                final String finalQr = qrPayload;
                final PixData finalPix = pixData;
                final float finalTotalFloat = total.floatValue();
                final Order finalOrder = order;
                final String finalPlayerName = playerName;
                final boolean clearPlayerCart = !isCustomDonation;

                final BufferedImage preRenderedQr;
                if (Bukkit.getServer() != null && request.isGiveMap() && finalQr != null && !finalQr.isEmpty()) {
                    BufferedImage tmpQr = null;
                    try {
                        tmpQr = ImageCreator.generateQR(finalQr);
                    } catch (Exception ignored) {
                    }
                    preRenderedQr = tmpQr;
                } else {
                    preRenderedQr = null;
                }

                Runnable postCreateMainThread = () -> {
                    AutoPixEventDispatcher.dispatch(new OrderCreatedEvent(
                            finalOrder.getId(), finalPlayerName, playerUuid, summary, finalTotalFloat,
                            finalPix != null ? finalPix.getPaymentId() : null,
                            "pending", finalOrder.getCreated().getTime(), finalQr, orderItems));

                    if (clearPlayerCart) {
                        CartManager.clearCart(playerUuid);
                    }

                    if (Bukkit.getServer() != null && plugin != null && plugin.isEnabled() && preRenderedQr != null) {
                        Player onlineP = Bukkit.getPlayer(playerUuid);
                        if (onlineP != null && onlineP.isOnline()) {
                            FoliaScheduler.runForEntityNowOrSchedule(plugin, onlineP, () -> {
                                if (!onlineP.isOnline()) return;
                                try {
                                    OrderProduct mapProduct = new OrderProduct(summary, total, null,
                                            Collections.emptyList(), Collections.emptyList());
                                    org.bukkit.inventory.ItemStack map = ImageCreator.generateMap(preRenderedQr, onlineP, mapProduct);
                                    if (!InventoryManager.deliverPaymentMapSafely(onlineP, map)) {
                                        MSG.sendMessage(onlineP, "mao-vazia");
                                    }
                                    SoundManager.play(onlineP, SoundManager.GENERATE_QR);
                                } catch (Exception ignored) {
                                }
                            });
                        }
                    }

                    future.complete(OrderCreationResult.success(finalOrder, payment));
                };

                if (Bukkit.getServer() == null || FoliaScheduler.isServerTickThread()) {
                    postCreateMainThread.run();
                } else if (plugin != null && plugin.isEnabled()) {
                    FoliaScheduler.runGlobal(plugin, postCreateMainThread);
                } else {
                    future.complete(OrderCreationResult.success(finalOrder, payment));
                }
            } catch (Exception ex) {
                if (plugin != null) {
                    plugin.getLogger().warning("Erro durante checkout assíncrono: " + ex.getMessage());
                }
                completeOnMainThread(plugin, future, OrderCreationResult.failure("exception", ex.getMessage()));
            }
        });

        return future;
    }

    private static OrderItem revalidateCartItemForCheckout(CartItem item) {
        if (item == null) return null;
        Product catalogProduct = CatalogManager.getProduct(item.getProductId());
        if (catalogProduct != null) {
            if (!catalogProduct.isEnabled()) {
                return null;
            }
            BigDecimal authoritativePrice;
            String offerType = item.getOfferType();
            String duration = item.getDuration();
            String offerId = item.getOfferId() != null ? item.getOfferId() : "default";

            if (catalogProduct.hasOffers()) {
                Offer offer = catalogProduct.getOffer(offerId);
                if (offer == null || !offer.isEnabled()) {
                    return null;
                }
                authoritativePrice = offer.getPrice();
                offerType = offer.getType().name();
                duration = offer.getDurationString();
            } else {
                if (!"default".equalsIgnoreCase(offerId) && !offerId.equalsIgnoreCase(catalogProduct.getId())) {
                    return null;
                }
                authoritativePrice = catalogProduct.getPrice();
                offerType = "ONE_TIME";
            }

            if (authoritativePrice == null || authoritativePrice.compareTo(new BigDecimal("0.01")) < 0) {
                return null;
            }

            BigDecimal unitPrice = authoritativePrice.setScale(2, RoundingMode.HALF_UP);
            BigDecimal lineTotal = unitPrice.multiply(BigDecimal.valueOf(item.getQuantity())).setScale(2, RoundingMode.HALF_UP);
            DeliveryConfig deliv = catalogProduct.getDelivery();
            String delivType = deliv != null && deliv.getType() != null
                    ? deliv.getType().name().toLowerCase(Locale.ROOT)
                    : item.getDeliveryType();
            String delivHandler = deliv != null ? deliv.getHandler() : item.getDeliveryHandler();
            List<String> cmds = deliv != null ? deliv.getCommands() : item.getCommands();

            return new OrderItem(
                    catalogProduct.getId(),
                    offerId,
                    catalogProduct.getName(),
                    catalogProduct.getDescription(),
                    catalogProduct.getCategory(),
                    offerType,
                    duration,
                    "BRL",
                    item.getQuantity(),
                    unitPrice,
                    lineTotal,
                    delivType,
                    delivHandler,
                    item.getCommercialSnapshot(),
                    item.getPreCommands(),
                    cmds
            );
        }

        if (item.getUnitPriceDecimal() == null || item.getUnitPriceDecimal().compareTo(new BigDecimal("0.01")) < 0) {
            return null;
        }
        return item.toOrderItem();
    }

    private static String resolvePlayerName(UUID playerUuid) {
        if (playerUuid == null) return "Unknown";
        if (Bukkit.getServer() != null) {
            try {
                Player online = Bukkit.getPlayer(playerUuid);
                if (online != null && online.getName() != null) {
                    return online.getName();
                }
                OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(playerUuid);
                if (offlinePlayer != null && offlinePlayer.getName() != null) {
                    return offlinePlayer.getName();
                }
            } catch (Exception ignored) {
            }
        }
        return playerUuid.toString().substring(0, 8);
    }

    public static CompletionStage<Order> getOrder(String orderId) {
        CompletableFuture<Order> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, null);
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, OrderManager.getOrder(orderId)));
        return future;
    }

    public static CompletionStage<Payment> getPayment(String paymentId) {
        CompletableFuture<Payment> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, null);
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, OrderManager.getPayment(paymentId)));
        return future;
    }

    public static CompletionStage<String> getPixCopyPaste(String orderId) {
        CompletableFuture<String> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, null);
            return future;
        }
        runAsyncOrNow(plugin, () -> {
            Order order = OrderManager.getOrder(orderId);
            if (order == null) {
                completeOnMainThread(plugin, future, null);
                return;
            }
            PixData pd = OrderManager.getPixData(order);
            if (pd != null) {
                completeOnMainThread(plugin, future, pd.getQrCode());
                return;
            }
            Payment p = OrderManager.getPaymentByOrderId(order.getId());
            completeOnMainThread(plugin, future, p != null ? p.getCopyPasteCode() : null);
        });
        return future;
    }

    public static CompletionStage<CartResult> addToCart(UUID uuid, String productId, String offerId, int quantity) {
        CompletableFuture<CartResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, CartResult.failure("service_unavailable", null));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, CartManager.addToCart(uuid, productId, offerId, quantity)));
        return future;
    }

    public static CompletionStage<CartResult> removeFromCart(UUID uuid, String productId, String offerId, int quantity) {
        CompletableFuture<CartResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, CartResult.failure("service_unavailable", null));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, CartManager.removeFromCart(uuid, productId, offerId, quantity)));
        return future;
    }

    public static CompletionStage<CartResult> clearCart(UUID uuid) {
        CompletableFuture<CartResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, CartResult.failure("service_unavailable", null));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, CartManager.clearCart(uuid)));
        return future;
    }

    public static CompletionStage<Cart> getCart(UUID uuid) {
        CompletableFuture<Cart> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, null);
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, CartManager.getCart(uuid)));
        return future;
    }

    public static CompletionStage<CartResult> applyCoupon(UUID uuid, String couponCode) {
        CompletableFuture<CartResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, CartResult.failure("service_unavailable", null));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, CartManager.applyCoupon(uuid, couponCode)));
        return future;
    }

    public static CompletionStage<CartResult> removeCoupon(UUID uuid) {
        CompletableFuture<CartResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, CartResult.failure("service_unavailable", null));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, CartManager.removeCoupon(uuid)));
        return future;
    }

    public static CompletionStage<SubscriptionResult> createSubscription(UUID uuid, String productId, String planId) {
        CompletableFuture<SubscriptionResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, SubscriptionResult.failure("service_unavailable"));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.createSubscription(uuid, productId, planId)));
        return future;
    }

    public static CompletionStage<SubscriptionResult> renewSubscription(String subscriptionId) {
        CompletableFuture<SubscriptionResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, SubscriptionResult.failure("service_unavailable"));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.renewSubscription(subscriptionId)));
        return future;
    }

    public static CompletionStage<SubscriptionResult> payOrRenewSubscription(String subscriptionId) {
        CompletableFuture<SubscriptionResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, SubscriptionResult.failure("service_unavailable"));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.payOrRenewSubscription(subscriptionId)));
        return future;
    }

    public static CompletionStage<List<SubscriptionInvoice>> getSubscriptionInvoices(String subscriptionId) {
        CompletableFuture<List<SubscriptionInvoice>> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, Collections.emptyList());
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.getSubscriptionInvoices(subscriptionId)));
        return future;
    }

    public static CompletionStage<SubscriptionResult> cancelSubscription(String subscriptionId, boolean cancelImmediately) {
        CompletableFuture<SubscriptionResult> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, SubscriptionResult.failure("service_unavailable"));
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.cancelSubscription(subscriptionId, cancelImmediately)));
        return future;
    }

    public static CompletionStage<Subscription> getSubscription(String subscriptionId) {
        CompletableFuture<Subscription> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, null);
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.getSubscription(subscriptionId)));
        return future;
    }

    public static CompletionStage<List<Subscription>> getPlayerSubscriptions(UUID uuid) {
        CompletableFuture<List<Subscription>> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, Collections.emptyList());
            return future;
        }
        runAsyncOrNow(plugin, () -> completeOnMainThread(plugin, future, SubscriptionManager.getPlayerSubscriptions(uuid)));
        return future;
    }

    public static CompletionStage<Boolean> cancelOrder(String orderId, String reason) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable()) {
            completeOnMainThread(plugin, future, false);
            return future;
        }
        runAsyncOrNow(plugin, () -> {
            try {
                int id = Integer.parseInt(orderId.trim());
                completeOnMainThread(plugin, future, OrderManager.cancelOrder(id, reason));
            } catch (Exception ex) {
                completeOnMainThread(plugin, future, false);
            }
        });
        return future;
    }

    public static CompletionStage<Boolean> confirmCustomDelivery(int orderId, int itemIndex, String claimToken) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
            completeOnMainThread(plugin, future, false);
            return future;
        }
        runAsyncOrNow(plugin, () -> {
            boolean confirmed = DeliveryManager.confirmCustomDelivery(orderId, itemIndex, claimToken);
            completeOnMainThread(plugin, future, confirmed);
        });
        return future;
    }

    public static CompletionStage<Boolean> confirmCustomDelivery(String orderId, String orderItemId, String claimToken) {
        try {
            int parsedOrderId = Integer.parseInt(orderId != null ? orderId.trim() : "-1");
            int parsedItemIndex = Integer.parseInt(orderItemId != null ? orderItemId.trim() : "-1");
            return confirmCustomDelivery(parsedOrderId, parsedItemIndex, claimToken);
        } catch (NumberFormatException ex) {
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            completeOnMainThread(AutoPix.getInstance(), future, false);
            return future;
        }
    }

    public static CompletionStage<Boolean> failCustomDelivery(int orderId, int itemIndex, String claimToken, String reason) {
        return failCustomDelivery(orderId, itemIndex, claimToken, reason, true);
    }

    public static CompletionStage<Boolean> failCustomDelivery(int orderId, int itemIndex, String claimToken,
                                                              String reason, boolean retryable) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        AutoPix plugin = AutoPix.getInstance();
        if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
            completeOnMainThread(plugin, future, false);
            return future;
        }
        runAsyncOrNow(plugin, () -> {
            boolean recorded = DeliveryManager.failCustomDelivery(orderId, itemIndex, claimToken, reason, retryable);
            completeOnMainThread(plugin, future, recorded);
        });
        return future;
    }

    public static CompletionStage<Boolean> failCustomDelivery(String orderId, String orderItemId, String claimToken, String reason) {
        return failCustomDelivery(orderId, orderItemId, claimToken, reason, true);
    }

    public static CompletionStage<Boolean> failCustomDelivery(String orderId, String orderItemId, String claimToken,
                                                              String reason, boolean retryable) {
        try {
            int parsedOrderId = Integer.parseInt(orderId != null ? orderId.trim() : "-1");
            int parsedItemIndex = Integer.parseInt(orderItemId != null ? orderItemId.trim() : "-1");
            return failCustomDelivery(parsedOrderId, parsedItemIndex, claimToken, reason, retryable);
        } catch (NumberFormatException ex) {
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            completeOnMainThread(AutoPix.getInstance(), future, false);
            return future;
        }
    }

    // =========================================================================
    // Webhook Notification Handler (Authenticated, Provider-Verified & Idempotent)
    // =========================================================================

    /**
     * Legacy 3-argument webhook notification entry point.
     * Refuses execution unless a webhook secret is configured AND valid signature headers are provided
     * via the authenticated overload.
     */
    public static boolean processWebhookNotification(String topic, String paymentId, String idempotencyKey) {
        return processWebhookNotification(topic, paymentId, idempotencyKey, null, null, getConfiguredWebhookSecret());
    }

    /**
     * Authenticated webhook notification entry point using the configured webhook secret.
     */
    public static boolean processWebhookNotification(String topic, String paymentId, String idempotencyKey,
                                                     String xSignature, String xRequestId) {
        return processWebhookNotification(topic, paymentId, idempotencyKey, xSignature, xRequestId, getConfiguredWebhookSecret());
    }

    /**
     * Authenticated and independently verified webhook notification handler.
     *
     * Security guarantees:
     * 1. Rejects notifications when no webhook secret is configured or when HMAC-SHA256 signature verification fails.
     * 2. Deduplicates already-completed notifications by idempotency_key.
     * 3. Never marks a notification as PROCESSED before provider verification and order reconciliation succeed.
     * 4. Uses the webhook solely as a trigger to consult MercadoPagoAPI.getPayment() directly, validating
     *    that the payment exists in the provider, currency == BRL, external reference matches, and BigDecimal
     *    paid amount equals the expected order total.
     */
    public static boolean processWebhookNotification(String topic, String paymentId, String idempotencyKey,
                                                     String xSignature, String xRequestId, String webhookSecret) {
        return processWebhookNotificationDetailed(
                topic, paymentId, idempotencyKey, xSignature, xRequestId, webhookSecret)
                == WebhookProcessOutcome.PROCESSED;
    }

    /**
     * Detailed authenticated webhook notification handler distinguishing permanent rejections
     * (e.g., rejected/cancelled provider status or amount/currency/reference mismatches) from
     * transient provider/database failures so HTTP receivers can return 200 vs 500 accurately.
     */
    public static WebhookProcessOutcome processWebhookNotificationDetailed(
            String topic, String paymentId, String idempotencyKey,
            String xSignature, String xRequestId, String webhookSecret) {
        if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
            return WebhookProcessOutcome.TRANSIENT_FAILURE;
        }
        if (paymentId == null || paymentId.trim().isEmpty()) {
            return WebhookProcessOutcome.IGNORED;
        }
        if (topic != null && !topic.trim().isEmpty()) {
            String normalizedTopic = topic.trim().toLowerCase(Locale.ROOT);
            if (!normalizedTopic.equals("payment")
                    && !normalizedTopic.equals("payment.updated")
                    && !normalizedTopic.equals("payment.created")) {
                return WebhookProcessOutcome.IGNORED;
            }
        }

        String trimmedPaymentId = paymentId.trim();
        if (webhookSecret == null || webhookSecret.trim().isEmpty()) {
            AutoPix plugin = AutoPix.getInstance();
            if (plugin != null) {
                plugin.getLogger().warning("Webhook recusado para pagamento #" + trimmedPaymentId
                        + ": segredo de webhook nao configurado.");
            }
            return WebhookProcessOutcome.UNAUTHORIZED;
        }

        if (!WebhookValidator.validateSignature(xSignature, xRequestId, trimmedPaymentId, webhookSecret.trim())) {
            AutoPix plugin = AutoPix.getInstance();
            if (plugin != null) {
                plugin.getLogger().warning("Webhook recusado para pagamento #" + trimmedPaymentId
                        + ": assinatura HMAC-SHA256 invalida ou ausente.");
            }
            return WebhookProcessOutcome.UNAUTHORIZED;
        }

        String trimmedRequestId = xRequestId != null ? xRequestId.trim() : "";
        String reqKey = "wh_" + trimmedPaymentId + "_" + trimmedRequestId;
        String key = (idempotencyKey != null && !idempotencyKey.trim().isEmpty())
                ? idempotencyKey.trim()
                : reqKey;

        WebhookLock paymentLock = WEBHOOK_PAYMENT_LOCKS.compute(trimmedPaymentId, (k, existing) -> {
            WebhookLock lock = existing != null ? existing : new WebhookLock();
            lock.activeUsers++;
            return lock;
        });
        try {
            synchronized (paymentLock) {
                String eventId = UUID.randomUUID().toString();
                try (Connection connection = OrderManager.getConnection()) {
                    String checkSql = "SELECT event_id, status, last_error FROM autopix_webhook_events "
                            + "WHERE idempotency_key = ? OR idempotency_key = ?;";
                    try (PreparedStatement checkStmt = connection.prepareStatement(checkSql)) {
                        checkStmt.setString(1, key);
                        checkStmt.setString(2, reqKey);
                        try (ResultSet rs = checkStmt.executeQuery()) {
                            String reusableEventId = null;
                            while (rs.next()) {
                                String existingStatus = rs.getString("status");
                                if ("PROCESSED".equalsIgnoreCase(existingStatus)) {
                                    String lastError = rs.getString("last_error");
                                    if (lastError != null && !lastError.trim().isEmpty()) {
                                        return WebhookProcessOutcome.PERMANENTLY_REJECTED;
                                    }
                                    return WebhookProcessOutcome.PROCESSED;
                                }
                                if (reusableEventId == null) {
                                    reusableEventId = rs.getString("event_id");
                                }
                            }
                            if (reusableEventId != null) {
                                eventId = reusableEventId;
                                try (PreparedStatement updateProcessing = connection.prepareStatement(
                                        "UPDATE autopix_webhook_events SET status = 'PROCESSING', last_error = NULL WHERE event_id = ?;")) {
                                    updateProcessing.setString(1, eventId);
                                    updateProcessing.executeUpdate();
                                }
                            } else {
                                String insertSql = "INSERT INTO autopix_webhook_events "
                                        + "(event_id, idempotency_key, topic, payment_id, status, payload, processed_at, created_at) "
                                        + "VALUES (?, ?, ?, ?, 'PROCESSING', ?, NULL, CURRENT_TIMESTAMP);";
                                try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
                                    insert.setString(1, eventId);
                                    insert.setString(2, key);
                                    insert.setString(3, topic != null ? topic : "payment");
                                    insert.setString(4, trimmedPaymentId);
                                    insert.setString(5, "payment_id=" + trimmedPaymentId
                                            + ";notification_key=" + key + ";request_id=" + trimmedRequestId);
                                    insert.executeUpdate();
                                }
                            }
                        }
                    }
                } catch (SQLException ex) {
                    AutoPix plugin = AutoPix.getInstance();
                    if (plugin != null) {
                        plugin.getLogger().warning("Erro ao registrar inicio de webhook para pagamento #"
                                + trimmedPaymentId + ": " + ex.getMessage());
                    }
                    return WebhookProcessOutcome.TRANSIENT_FAILURE;
                }

                OrderManager.ReconciliationOutcome reconciliationOutcome;
                String errorReason = null;
                try {
                    reconciliationOutcome = OrderManager.reconcilePaymentDetailed(
                            AutoPix.getInstance(), trimmedPaymentId);
                    if (reconciliationOutcome == null) {
                        reconciliationOutcome = OrderManager.ReconciliationOutcome.TRANSIENT_FAILURE;
                        errorReason = "Resultado nulo na reconciliacao do pagamento.";
                    } else if (reconciliationOutcome == OrderManager.ReconciliationOutcome.PERMANENTLY_REJECTED) {
                        errorReason = "Reconciliacao recusada definitivamente pelo provedor ou validacao de pagamento.";
                    } else if (reconciliationOutcome == OrderManager.ReconciliationOutcome.TRANSIENT_FAILURE) {
                        errorReason = "Falha transitoria ao consultar provedor ou atualizar banco.";
                    }
                } catch (Exception ex) {
                    errorReason = ex.getMessage();
                    reconciliationOutcome = OrderManager.ReconciliationOutcome.TRANSIENT_FAILURE;
                }

                try (Connection connection = OrderManager.getConnection()) {
                    if (reconciliationOutcome == OrderManager.ReconciliationOutcome.PROCESSED) {
                        String completeSql = "UPDATE autopix_webhook_events "
                                + "SET status = 'PROCESSED', processed_at = CURRENT_TIMESTAMP, last_error = NULL "
                                + "WHERE event_id = ?;";
                        try (PreparedStatement stmt = connection.prepareStatement(completeSql)) {
                            stmt.setString(1, eventId);
                            if (stmt.executeUpdate() <= 0) {
                                return WebhookProcessOutcome.TRANSIENT_FAILURE;
                            }
                        }
                        return WebhookProcessOutcome.PROCESSED;
                    } else if (reconciliationOutcome == OrderManager.ReconciliationOutcome.PERMANENTLY_REJECTED) {
                        String rejectSql = "UPDATE autopix_webhook_events "
                                + "SET status = 'PROCESSED', processed_at = CURRENT_TIMESTAMP, last_error = ? "
                                + "WHERE event_id = ?;";
                        try (PreparedStatement stmt = connection.prepareStatement(rejectSql)) {
                            stmt.setString(1, errorReason != null ? errorReason : "permanently_rejected");
                            stmt.setString(2, eventId);
                            if (stmt.executeUpdate() <= 0) {
                                return WebhookProcessOutcome.TRANSIENT_FAILURE;
                            }
                        }
                        return WebhookProcessOutcome.PERMANENTLY_REJECTED;
                    } else {
                        String failSql = "DELETE FROM autopix_webhook_events WHERE event_id = ? AND status <> 'PROCESSED';";
                        try (PreparedStatement stmt = connection.prepareStatement(failSql)) {
                            stmt.setString(1, eventId);
                            stmt.executeUpdate();
                        }
                        return WebhookProcessOutcome.TRANSIENT_FAILURE;
                    }
                } catch (SQLException ex) {
                    AutoPix plugin = AutoPix.getInstance();
                    if (plugin != null) {
                        plugin.getLogger().warning("Erro ao finalizar status de webhook para pagamento #"
                                + trimmedPaymentId + " (" + errorReason + "): " + ex.getMessage());
                    }
                    return WebhookProcessOutcome.TRANSIENT_FAILURE;
                }
            }
        } finally {
            releaseWebhookLock(trimmedPaymentId);
        }
    }

    private static void releaseWebhookLock(String paymentId) {
        WEBHOOK_PAYMENT_LOCKS.computeIfPresent(paymentId, (k, existing) -> {
            existing.activeUsers = Math.max(0, existing.activeUsers - 1);
            if (existing.activeUsers <= 0 && WEBHOOK_PAYMENT_LOCKS.size() > MAX_WEBHOOK_LOCKS) {
                return null;
            }
            return existing;
        });
        if (WEBHOOK_PAYMENT_LOCKS.size() > MAX_WEBHOOK_LOCKS) {
            for (String candidateKey : WEBHOOK_PAYMENT_LOCKS.keySet()) {
                if (WEBHOOK_PAYMENT_LOCKS.size() <= MAX_WEBHOOK_LOCKS) {
                    break;
                }
                WEBHOOK_PAYMENT_LOCKS.computeIfPresent(candidateKey, (k, lock) ->
                        lock.activeUsers <= 0 ? null : lock);
            }
        }
    }

    // =========================================================================
    // Legacy / Bukkit Menu Compatibility Methods
    // =========================================================================

    public static boolean addToCart(Player player, String menu, int slot, int quantity) {
        requireMainThread();
        return isAvailable() && CartManager.add(player, menu, slot, quantity);
    }

    public static boolean removeFromCart(Player player, String itemKey) {
        requireMainThread();
        return isAvailable() && CartManager.remove(player, itemKey);
    }

    public static boolean changeQuantity(Player player, String itemKey, int delta) {
        requireMainThread();
        return isAvailable() && CartManager.changeQuantity(player, itemKey, delta);
    }

    public static boolean setQuantity(Player player, String itemKey, int quantity) {
        requireMainThread();
        return isAvailable() && CartManager.setQuantity(player, itemKey, quantity);
    }

    public static List<CartItem> getCartItems(Player player) {
        return CartManager.getItems(player);
    }

    public static float getCartSubtotal(Player player) {
        return CartManager.getSubtotal(player).floatValue();
    }

    public static BigDecimal getCartSubtotalDecimal(Player player) {
        return CartManager.getSubtotal(player);
    }

    public static float getCartTotal(Player player) {
        return CartManager.getTotal(player).floatValue();
    }

    public static BigDecimal getCartTotalDecimal(Player player) {
        return CartManager.getTotal(player);
    }

    public static int getCartItemCount(Player player) {
        return CartManager.getItemCount(player);
    }

    public static String getCartCoupon(Player player) {
        return CartManager.getCouponName(player);
    }

    public static boolean applyCartDiscount(Player player, String couponName, int percent) {
        requireMainThread();
        if (!isAvailable() || player == null || CartManager.getItems(player).isEmpty()
                || couponName == null || couponName.trim().isEmpty()
                || percent < 1 || percent > 99) return false;
        CartManager.applyDiscount(player, couponName.trim(), percent);
        return true;
    }

    public static void clearCart(Player player) {
        requireMainThread();
        CartManager.clear(player);
    }

    public static void openShopMenu(Player player) {
        requireMainThread();
        if (isAvailable() && player != null) InventoryManager.openMenu(player, "principal");
    }

    public static void openCartMenu(Player player) {
        requireMainThread();
        if (isAvailable() && player != null) InventoryManager.openCartMenu(player);
    }

    public static boolean checkout(Player player) {
        return checkout(player, false);
    }

    public static boolean checkout(Player player, boolean giveMap) {
        requireMainThread();
        AutoPix plugin = AutoPix.getInstance();
        if (!isAvailable() || plugin == null || player == null || !player.isOnline()) return false;

        List<OrderItem> orderItems = CartManager.createOrderSnapshot(player);
        if (orderItems.isEmpty()) {
            player.sendMessage("§b[BetterAutoPix] §cSeu carrinho está vazio.");
            return false;
        }

        final BigDecimal subtotal = CartManager.getSubtotal(player).setScale(2, RoundingMode.HALF_UP);
        final BigDecimal total = CartManager.getTotal(player).setScale(2, RoundingMode.HALF_UP);
        if (!PixGenerator.isValidCurrencyAmount(total)) {
            player.sendMessage("§b[BetterAutoPix] §cO total do carrinho precisa ser de pelo menos R$ 0,01.");
            return false;
        }
        final BigDecimal discount = subtotal.subtract(total).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        final String couponCode = CartManager.getCouponName(player);

        if (!OrderManager.tryAcquireCreateLock(player.getName())) {
            MSG.sendMessage(player, "processando-pedido");
            return false;
        }
        if (!TimeManager.canExecute(plugin, player, "create")) {
            OrderManager.releaseCreateLock(player.getName());
            return false;
        }

        final String playerName = player.getName();
        final UUID playerUuid = player.getUniqueId();
        final String summary = buildSummary(orderItems);
        final String checkoutIdempotencyKey = CartManager.getCheckoutIdempotencyKey(player);
        final boolean automaticMode = plugin.getConfig().getBoolean("automatico.ativado", true);
        final boolean generateMap = giveMap
                && (automaticMode || plugin.getConfig().getBoolean("pix.mapa", true));
        final int maxMinutes = Math.max(1, plugin.getConfig().getInt("mapa.tempo-pagar", 30));

        player.closeInventory();
        MSG.sendMessage(player, "criando-mapa");
        MSG.sendActionBar(player, "actionbar-gerando", "{produto}", summary);

        FoliaScheduler.runAsync(plugin, () -> {
            PixData pixData = null;
            boolean orderPersisted = false;
            boolean releaseLockNow = true;
            try {
                if (!plugin.isEnabled() || !OrderManager.isDatabaseReady()) return;

                Order existingByKey = OrderManager.getOrderByIdempotencyKey(checkoutIdempotencyKey);
                if (existingByKey != null) {
                    PixData existingPix = OrderManager.getPixData(existingByKey);
                    String existingQr = existingPix != null ? existingPix.getQrCode() : null;
                    if (existingQr == null) {
                        Payment existingPay = OrderManager.getPaymentByOrderId(existingByKey.getId());
                        if (existingPay != null) existingQr = existingPay.getQrCode();
                    }
                    final String reuseQr = existingQr;
                    final BufferedImage reuseImg = (generateMap && reuseQr != null && !reuseQr.isEmpty())
                            ? ImageCreator.generateQR(reuseQr)
                            : null;
                    CartManager.clear(player);
                    FoliaScheduler.runForEntity(plugin, player, () -> {
                        try {
                            if (reuseImg != null && player.isOnline()) {
                                OrderProduct mapProduct = new OrderProduct(summary, existingByKey.getTotal(), null,
                                        Collections.emptyList(), Collections.emptyList());
                                org.bukkit.inventory.ItemStack map = ImageCreator.generateMap(reuseImg, player, mapProduct);
                                if (!InventoryManager.deliverPaymentMapSafely(player, map)) {
                                    MSG.sendMessage(player, "mao-vazia");
                                }
                                SoundManager.play(player, SoundManager.GENERATE_QR);
                            }
                        } finally {
                            OrderManager.releaseCreateLock(playerName);
                        }
                    }, () -> OrderManager.releaseCreateLock(playerName));
                    releaseLockNow = false;
                    return;
                }

                if (automaticMode) {
                    Order lastOrder = OrderManager.getLastOrder(playerName);
                    if (lastOrder != null && !lastOrder.isValidated()
                            && (lastOrder.getStatus() == OrderStatus.CREATED
                            || lastOrder.getStatus() == OrderStatus.PENDING
                            || lastOrder.getStatus() == OrderStatus.PAYMENT_PENDING)) {
                        PixData previousPix = OrderManager.getPixData(lastOrder);
                        long elapsed = TimeUnit.MILLISECONDS.toMinutes(
                                Math.max(0L, System.currentTimeMillis() - lastOrder.getCreated().getTime()));
                        if (previousPix != null && previousPix.isPending() && elapsed < maxMinutes) {
                            fireCheckoutFailed(playerName, playerUuid, "pending_order");
                            return;
                        }
                    }
                }

                Instant expiresAt = Instant.now().plusSeconds(maxMinutes * 60L);
                String qrPayload;
                String paymentId;
                if (automaticMode) {
                    pixData = MercadoPagoAPI.createPixPayment(plugin, playerName, summary, total,
                            checkoutIdempotencyKey);
                    if (pixData == null) {
                        fireCheckoutFailed(playerName, playerUuid, "mercadopago_error");
                        return;
                    }
                    qrPayload = pixData.getQrCode();
                    paymentId = pixData.getPaymentId();
                } else {
                    qrPayload = PixGenerator.generatePayload(
                            AutoPix.getPixKey(), AutoPix.getPixName(), summary, total);
                    paymentId = "manual_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                    if (qrPayload != null && !qrPayload.trim().isEmpty()) {
                        pixData = new PixData(paymentId, qrPayload);
                    }
                }

                if (qrPayload == null || qrPayload.trim().isEmpty()) {
                    if (pixData != null && automaticMode) {
                        try { MercadoPagoAPI.cancelPayment(plugin, pixData.getPaymentId()); }
                        catch (Exception ignored) { }
                    }
                    fireCheckoutFailed(playerName, playerUuid, "empty_qr");
                    return;
                }

                BufferedImage qrImage = generateMap ? ImageCreator.generateQR(qrPayload) : null;

                Order order = OrderManager.createOrderDetailed(
                        playerName, playerUuid, summary, total, subtotal, discount,
                        couponCode, expiresAt, pixData, orderItems, checkoutIdempotencyKey);
                if (order == null) {
                    if (pixData != null && automaticMode) {
                        try {
                            if (!MercadoPagoAPI.cancelPayment(plugin, pixData.getPaymentId())) {
                                plugin.getLogger().severe("Cobranca PIX orfa #" + pixData.getPaymentId()
                                        + " nao foi cancelada apos falha ao persistir o pedido.");
                            }
                        } catch (Exception cancelException) {
                            plugin.getLogger().severe("Falha ao cancelar cobranca PIX orfa #"
                                    + pixData.getPaymentId() + ": " + cancelException.getMessage());
                        }
                    }
                    fireCheckoutFailed(playerName, playerUuid, "database_error");
                    return;
                }

                Payment payment = new Payment(
                        paymentId, paymentId, PaymentStatus.PENDING,
                        qrPayload, qrPayload, null, expiresAt);
                OrderManager.savePayment(payment, order.getId(), total);
                OrderManager.refreshStatsCacheAsync(plugin);

                orderPersisted = true;
                Order createdOrder = order;
                PixData createdPixData = pixData;

                FoliaScheduler.runGlobal(plugin, () -> {
                    try {
                        AutoPixEventDispatcher.dispatch(new OrderCreatedEvent(
                                createdOrder.getId(), playerName, playerUuid, summary, total.doubleValue(),
                                createdPixData != null ? createdPixData.getPaymentId() : null,
                                "pending", createdOrder.getCreated().getTime(), qrPayload, orderItems));
                        CartManager.clear(player);

                        for (OrderItem item : orderItems) {
                            for (String command : item.getPreCommands()) {
                                String rendered = renderCommand(command, playerName, item);
                                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), rendered);
                            }
                        }

                        if (generateMap && qrImage != null && player.isOnline()) {
                            FoliaScheduler.runForEntity(plugin, player, () -> {
                                if (!player.isOnline()) return;
                                try {
                                    OrderProduct mapProduct = new OrderProduct(summary, total, null,
                                            Collections.emptyList(), Collections.emptyList());
                                    org.bukkit.inventory.ItemStack map =
                                            ImageCreator.generateMap(qrImage, player, mapProduct);
                                    if (!InventoryManager.deliverPaymentMapSafely(player, map)) {
                                        MSG.sendMessage(player, "mao-vazia");
                                    }
                                    SoundManager.play(player, SoundManager.GENERATE_QR);
                                    MSG.sendTitle(player, "titulo-qr", "subtitulo-qr", 10, 70, 20,
                                            "{produto}", summary, "{tempo}", Integer.toString(maxMinutes));
                                    MSG.sendActionBar(player, "actionbar-pendente",
                                            "{produto}", summary, "{tempo}", Integer.toString(maxMinutes));
                                } catch (Exception deliveryException) {
                                    plugin.getLogger().severe("Pedido #" + createdOrder.getId()
                                            + " foi salvo, mas a exibicao local do QR falhou: " + deliveryException.getMessage());
                                }
                            });
                        }

                    } catch (Exception deliveryException) {
                        plugin.getLogger().severe("Pedido #" + createdOrder.getId()
                                + " foi salvo, mas a exibicao local do QR falhou: " + deliveryException.getMessage());
                    } finally {
                        OrderManager.releaseCreateLock(playerName);
                    }
                });
                releaseLockNow = false;
            } catch (Exception exception) {
                if (!orderPersisted && pixData != null && automaticMode) {
                    try {
                        if (!MercadoPagoAPI.cancelPayment(plugin, pixData.getPaymentId())) {
                            plugin.getLogger().severe("Cobranca PIX orfa #" + pixData.getPaymentId()
                                    + " nao foi cancelada apos falha no checkout.");
                        }
                    } catch (Exception cancelException) {
                        plugin.getLogger().severe("Falha ao cancelar cobranca PIX orfa #"
                                + pixData.getPaymentId() + ": " + cancelException.getMessage());
                    }
                }
                plugin.getLogger().warning("Erro ao finalizar carrinho de " + playerName + ": " + exception.getMessage());
                fireCheckoutFailed(playerName, playerUuid, "checkout_error");
            } finally {
                if (releaseLockNow) OrderManager.releaseCreateLock(playerName);
            }
        });

        return true;
    }

    private static void fireCheckoutFailed(String playerName, UUID playerUuid, String reason) {
        AutoPix plugin = AutoPix.getInstance();
        if (plugin == null || !plugin.isEnabled()) return;
        FoliaScheduler.runGlobal(plugin, () -> {
            TimeManager.resetDelay(playerName, "create");
            AutoPixEventDispatcher.dispatch(new CheckoutFailedEvent(playerName, playerUuid, reason));
        });
    }

    private static String buildSummary(List<OrderItem> items) {
        if (items.size() == 1 && items.get(0).getQuantity() == 1) {
            return truncate(items.get(0).getProduct(), 64);
        }
        return truncate("Carrinho (" + items.stream().mapToInt(OrderItem::getQuantity).sum() + " itens)", 64);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String renderCommand(String command, String playerName, OrderItem item) {
        return command.replace("{player}", playerName)
                .replace("{produto}", item.getProduct())
                .replace("{quantidade}", Integer.toString(item.getQuantity()))
                .replace("{preco}", String.format(Locale.ROOT, "%.2f", item.getLineTotalDecimal()).replace('.', ','))
                .replace('&', '§');
    }
}
