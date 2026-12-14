package io.github.warleysr.autopix.inventory;

import java.awt.image.BufferedImage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitRunnable;

import io.github.warleysr.autopix.AutoPix;
import io.github.warleysr.autopix.MSG;
import io.github.warleysr.autopix.api.AutoPixAPI;
import io.github.warleysr.autopix.api.OrderStatus;
import io.github.warleysr.autopix.api.Payment;
import io.github.warleysr.autopix.api.PaymentStatus;
import io.github.warleysr.autopix.cart.CartManager;
import io.github.warleysr.autopix.OrderManager;
import io.github.warleysr.autopix.SoundManager;
import io.github.warleysr.autopix.TimeManager;
import io.github.warleysr.autopix.domain.Order;
import io.github.warleysr.autopix.domain.OrderProduct;
import io.github.warleysr.autopix.domain.OrderItem;
import io.github.warleysr.autopix.domain.CartItem;
import io.github.warleysr.autopix.domain.PixData;
import io.github.warleysr.autopix.events.AutoPixEventDispatcher;
import io.github.warleysr.autopix.events.CheckoutFailedEvent;
import io.github.warleysr.autopix.events.OrderCreatedEvent;
import io.github.warleysr.autopix.events.PaymentCancelledEvent;
import io.github.warleysr.autopix.mercadopago.MercadoPagoAPI;
import io.github.warleysr.autopix.qrcode.ImageCreator;
import io.github.warleysr.autopix.qrcode.PixGenerator;

public class InventoryListener implements Listener {

    private static final class PendingConfirmationSession {
        final String menu;
        final int slot;
        final OrderProduct product;
        final BigDecimal finalPrice;
        final String appliedCoupon;
        final int discountPercent;

        PendingConfirmationSession(String menu, int slot, OrderProduct product,
                                   BigDecimal finalPrice, String appliedCoupon, int discountPercent) {
            this.menu = menu;
            this.slot = slot;
            this.product = product;
            this.finalPrice = finalPrice;
            this.appliedCoupon = appliedCoupon;
            this.discountPercent = discountPercent;
        }
    }

    private static final BigDecimal MIN_ORDER_TOTAL = new BigDecimal("0.01");
    private static final Map<String, PendingConfirmationSession> PENDING_CONFIRMATIONS = new ConcurrentHashMap<>();
    private static final Set<String> SET_DISCOUNT = ConcurrentHashMap.newKeySet();
    private static final Set<String> SET_CART_COUPON = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> LAST_CLICK_MS = new ConcurrentHashMap<>();

    private static final DateTimeFormatter COUPON_DATE_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    @SuppressWarnings("deprecation")
    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        Inventory topInv = e.getView().getTopInventory();
        if (topInv == null) return;
        InventoryHolder holder = topInv.getHolder();
        if (holder instanceof AutoPixInventoryHolder) {
            e.setCancelled(true);
            return;
        }
        String title = e.getView().getTitle();
        if (InventoryManager.getMenuByTitle(title) != null
                || title.equals(InventoryManager.getConfirmTitle())
                || title.equals(InventoryManager.getHistoryTitle())) {
            e.setCancelled(true);
        }
    }

    @SuppressWarnings("deprecation")
    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        final Player p = (Player) e.getWhoClicked();
        final String playerKey = p.getName().toLowerCase(Locale.ROOT);

        Inventory topInv = e.getView().getTopInventory();
        InventoryHolder holder = topInv != null ? topInv.getHolder() : null;
        AutoPixInventoryHolder apHolder = (holder instanceof AutoPixInventoryHolder)
                ? (AutoPixInventoryHolder) holder
                : null;

        String menu = apHolder != null && apHolder.getMenuType() == AutoPixInventoryHolder.MenuType.SHOP
                ? apHolder.getMenuName()
                : InventoryManager.getMenuByTitle(e.getView().getTitle());

        boolean isCartMenu = apHolder != null
                && apHolder.getMenuType() == AutoPixInventoryHolder.MenuType.CART;
        boolean isConfirmMenu = (apHolder != null && apHolder.getMenuType() == AutoPixInventoryHolder.MenuType.CONFIRM)
                || e.getView().getTitle().equals(InventoryManager.getConfirmTitle());

        boolean isHistoryMenu = (apHolder != null && apHolder.getMenuType() == AutoPixInventoryHolder.MenuType.HISTORY)
                || e.getView().getTitle().equals(InventoryManager.getHistoryTitle());

        if (menu != null) {
            e.setCancelled(true);
            if (e.getClickedInventory() == null || !e.getClickedInventory().equals(topInv)) return;
            if (e.getCurrentItem() == null || e.getCurrentItem().getType() == Material.AIR) return;
            if (isClickDebounced(playerKey)) return;

            if (InventoryManager.isHistoryButton(menu, e.getSlot())) {
                InventoryManager.openHistoryMenu(p);
                return;
            }
            if (InventoryManager.isCartButton(menu, e.getSlot())) {
                InventoryManager.openCartMenu(p);
                return;
            }

            final OrderProduct op = InventoryManager.getOrderProduct(menu, e.getSlot());
            if (op == null) return;

            if (e.isRightClick()) {
                BigDecimal basePrice = op.getPriceDecimal();
                if (!PixGenerator.isValidCurrencyAmount(basePrice)) {
                    p.sendMessage("§b[BetterAutoPix] §cProduto com preço inválido para compra.");
                    SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                    return;
                }
                PendingConfirmationSession session = new PendingConfirmationSession(
                        menu, e.getSlot(), op, basePrice, null, 0);
                PENDING_CONFIRMATIONS.put(playerKey, session);
                InventoryManager.openConfirmation(p, menu, e.getSlot(), op, basePrice, null, 0);
                SoundManager.play(p, SoundManager.SELECT_PRODUCT);
                return;
            }

            if (!CartManager.add(p, menu, e.getSlot(), 1)) {
                p.sendMessage("§b[BetterAutoPix] §cNão foi possível adicionar este produto ao carrinho.");
                SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                return;
            }
            SoundManager.play(p, SoundManager.SELECT_PRODUCT);
            p.sendMessage("§b[BetterAutoPix] §a" + op.getProduct()
                    + " §7foi adicionado ao carrinho. §e/pix carrinho");
        } else if (isCartMenu) {
            e.setCancelled(true);
            if (e.getClickedInventory() == null || !e.getClickedInventory().equals(topInv)) return;
            if (e.getCurrentItem() == null || e.getCurrentItem().getType() == Material.AIR) return;
            if (isClickDebounced(playerKey)) return;

            if (e.getSlot() == 45) {
                InventoryManager.openMenu(p, "principal");
                return;
            }
            if (e.getSlot() == 47) {
                p.closeInventory();
                SET_CART_COUPON.add(playerKey);
                MSG.sendMessage(p, "inserir-cupom");
                return;
            }
            if (e.getSlot() == 49) {
                CartManager.clear(p);
                InventoryManager.openCartMenu(p);
                SoundManager.play(p, SoundManager.PAYMENT_CANCELLED);
                return;
            }
            if (e.getSlot() == 53) {
                if (!AutoPixAPI.checkout(p, true)) {
                    SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                }
                return;
            }

            String cartKey = apHolder != null ? apHolder.getCartEntry(e.getSlot()) : null;
            if (cartKey == null) return;
            boolean changed;
            if (e.isShiftClick() && e.isRightClick()) {
                changed = CartManager.remove(p, cartKey);
            } else if (e.isRightClick()) {
                changed = CartManager.changeQuantity(p, cartKey, -1);
            } else if (e.isLeftClick()) {
                changed = CartManager.changeQuantity(p, cartKey, 1);
            } else {
                changed = false;
            }
            if (changed) InventoryManager.openCartMenu(p);
        } else if (isConfirmMenu) {
            e.setCancelled(true);
            if (e.getClickedInventory() == null || !e.getClickedInventory().equals(topInv)) return;
            if (e.getCurrentItem() == null || e.getCurrentItem().getType() == Material.AIR) return;
            if (isClickDebounced(playerKey)) return;

            if (e.getSlot() == InventoryManager.getCancelSlot()) {
                PENDING_CONFIRMATIONS.remove(playerKey);
                p.closeInventory();
                SoundManager.play(p, SoundManager.SELECT_PRODUCT);
                return;
            }
            if (e.getSlot() == InventoryManager.getDiscountSlot()) {
                PendingConfirmationSession session = resolveConfirmationSession(apHolder, playerKey);
                if (session == null || session.product == null) {
                    p.closeInventory();
                    return;
                }
                PENDING_CONFIRMATIONS.put(playerKey, session);
                p.closeInventory();
                SET_DISCOUNT.add(playerKey);
                SoundManager.play(p, SoundManager.SELECT_PRODUCT);
                MSG.sendMessage(p, "inserir-cupom");
                return;
            }
            if (e.getSlot() != InventoryManager.getConfirmSlot()) return;

            p.closeInventory();

            PendingConfirmationSession session = resolveConfirmationSession(apHolder, playerKey);
            PENDING_CONFIRMATIONS.remove(playerKey);
            if (session == null || session.product == null) return;

            final String selectedMenu = session.menu;
            final OrderProduct op = (session.menu != null && session.slot >= 0)
                    ? (InventoryManager.getOrderProduct(session.menu, session.slot) != null
                        ? InventoryManager.getOrderProduct(session.menu, session.slot)
                        : session.product)
                    : session.product;
            if (op == null) return;

            final BigDecimal subtotal = op.getPriceDecimal();
            BigDecimal computedFinal = session.finalPrice != null ? session.finalPrice.setScale(2, RoundingMode.HALF_UP) : subtotal;
            if (subtotal.compareTo(MIN_ORDER_TOTAL) >= 0 && computedFinal.compareTo(MIN_ORDER_TOTAL) < 0) {
                computedFinal = MIN_ORDER_TOTAL;
            }
            if (!PixGenerator.isValidCurrencyAmount(computedFinal)) {
                MSG.sendMessage(p, "erro");
                SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                return;
            }
            final BigDecimal finalPrice = computedFinal;
            final BigDecimal discountAmount = subtotal.subtract(finalPrice).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            final String appliedCoupon = session.appliedCoupon;

            if (!OrderManager.tryAcquireCreateLock(p.getName())) {
                MSG.sendMessage(p, "processando-pedido");
                return;
            }

            if (!TimeManager.canExecute(AutoPix.getInstance(), p, "create")) {
                OrderManager.releaseCreateLock(p.getName());
                return;
            }

            SoundManager.play(p, SoundManager.CONFIRM_PURCHASE);
            final AutoPix plugin = AutoPix.getInstance();
            if (plugin == null) {
                OrderManager.releaseCreateLock(p.getName());
                return;
            }
            final UUID playerUuid = p.getUniqueId();
            final String playerName = p.getName();
            final String idempotencyKey = "confirm_" + playerUuid + "_" + System.nanoTime();
            final List<OrderItem> orderItems = Collections.singletonList(new OrderItem(
                    op.getProduct(),
                    "default",
                    op.getProduct(),
                    null,
                    selectedMenu != null ? selectedMenu : "general",
                    "ONE_TIME",
                    null,
                    "BRL",
                    1,
                    subtotal,
                    finalPrice,
                    "autopix",
                    null,
                    null,
                    op.getPreCommands(),
                    op.getCommands()
            ));

            new BukkitRunnable() {
                @Override
                public void run() {
                    PixData createdPixData = null;
                    boolean automaticMode = plugin.getConfig().getBoolean("automatico.ativado", true);
                    boolean orderPersisted = false;
                    try {
                        boolean generateMap = plugin.getConfig().getBoolean("pix.mapa", true);
                        int maxMinutes = Math.max(1, plugin.getConfig().getInt("mapa.tempo-pagar", 30));
                        Instant expiresAt = Instant.now().plusSeconds(maxMinutes * 60L);

                        String qrPayload;
                        String paymentId;
                        if (automaticMode) {
                            Order lastOrder = OrderManager.getLastOrder(playerName);
                            if (lastOrder != null && !lastOrder.isValidated()
                                    && (lastOrder.getStatus() == OrderStatus.CREATED
                                    || lastOrder.getStatus() == OrderStatus.PENDING
                                    || lastOrder.getStatus() == OrderStatus.PAYMENT_PENDING)) {
                                PixData pd = OrderManager.getPixData(lastOrder);
                                long elapsedMin = TimeUnit.MILLISECONDS.toMinutes(
                                        Math.max(0L, System.currentTimeMillis() - lastOrder.getCreated().getTime()));
                                if (pd != null && pd.isPending() && elapsedMin < maxMinutes) {
                                    TimeManager.resetDelay(playerName, "create");
                                    MSG.sendMessage(p, "cancelar-primeiro");
                                    SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                                    return;
                                }
                            }

                            MSG.sendMessage(p, "criando-mapa");
                            MSG.sendActionBar(p, "actionbar-gerando", "{produto}", op.getProduct());
                            createdPixData = MercadoPagoAPI.createPixPayment(
                                    plugin, playerName, op.getProduct(), finalPrice, idempotencyKey);
                            if (createdPixData == null) {
                                TimeManager.resetDelay(playerName, "create");
                                MSG.sendMessage(p, "erro");
                                SoundManager.play(p, SoundManager.CONNECTION_ERROR);
                                return;
                            }
                            qrPayload = createdPixData.getQrCode();
                            paymentId = createdPixData.getPaymentId();
                        } else {
                            MSG.sendMessage(p, "criando-mapa");
                            MSG.sendActionBar(p, "actionbar-gerando", "{produto}", op.getProduct());
                            qrPayload = PixGenerator.generatePayload(
                                    AutoPix.getPixKey(), AutoPix.getPixName(), op.getProduct(), finalPrice);
                            paymentId = "manual_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                            if (qrPayload != null && !qrPayload.trim().isEmpty()) {
                                createdPixData = new PixData(paymentId, qrPayload);
                            }
                        }

                        if (qrPayload == null || qrPayload.trim().isEmpty()) {
                            TimeManager.resetDelay(playerName, "create");
                            if (createdPixData != null && automaticMode) {
                                try {
                                    MercadoPagoAPI.cancelPayment(plugin, createdPixData.getPaymentId());
                                } catch (Exception ignored) {
                                }
                            }
                            MSG.sendMessage(p, "erro");
                            SoundManager.play(p, SoundManager.CONNECTION_ERROR);
                            return;
                        }

                        Order ord = OrderManager.createOrderDetailed(
                                playerName, playerUuid, op.getProduct(), finalPrice, subtotal,
                                discountAmount, appliedCoupon, expiresAt, createdPixData, orderItems, idempotencyKey);
                        if (ord == null) {
                            TimeManager.resetDelay(playerName, "create");
                            if (createdPixData != null && automaticMode) {
                                try {
                                    MercadoPagoAPI.cancelPayment(plugin, createdPixData.getPaymentId());
                                } catch (Exception cancelEx) {
                                    plugin.getLogger().warning("Nao foi possivel cancelar cobranca orfa #"
                                            + createdPixData.getPaymentId() + " no Mercado Pago: " + cancelEx.getMessage());
                                }
                            }
                            MSG.sendMessage(p, "erro");
                            SoundManager.play(p, SoundManager.CONNECTION_ERROR);
                            return;
                        }

                        Payment payment = new Payment(
                                paymentId, paymentId, PaymentStatus.PENDING,
                                qrPayload, qrPayload, null, expiresAt);
                        OrderManager.savePayment(payment, ord.getId(), finalPrice);
                        orderPersisted = true;
                        OrderManager.refreshStatsCacheAsync(plugin);

                        final BufferedImage qr = (automaticMode || generateMap)
                                ? ImageCreator.generateQR(qrPayload)
                                : null;
                        final String finalPaymentId = createdPixData != null ? createdPixData.getPaymentId() : null;
                        final OrderProduct mapProduct = new OrderProduct(
                                op.getProduct(), finalPrice, op.getIcon(), op.getPreCommands(), op.getCommands());

                        new BukkitRunnable() {
                            @Override
                            public void run() {
                                for (String preCmd : op.getPreCommands()) {
                                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                                            preCmd.replace("{player}", playerName));
                                }

                                if (p.isOnline()) {
                                    if ((automaticMode || generateMap) && qr != null) {
                                        ItemStack map = ImageCreator.generateMap(qr, p, mapProduct);
                                        if (!InventoryManager.deliverPaymentMapSafely(p, map)) {
                                            MSG.sendMessage(p, "mao-vazia");
                                        }
                                    }

                                    SoundManager.play(p, SoundManager.GENERATE_QR);
                                    MSG.sendTitle(p, "titulo-qr", "subtitulo-qr", 10, 70, 20,
                                            "{produto}", op.getProduct(),
                                            "{tempo}", Integer.toString(maxMinutes));
                                    MSG.sendActionBar(p, "actionbar-pendente",
                                            "{produto}", op.getProduct(),
                                            "{tempo}", Integer.toString(maxMinutes));
                                }

                                AutoPixEventDispatcher.dispatch(new OrderCreatedEvent(
                                        ord.getId(), ord.getPlayer(), playerUuid,
                                        ord.getProduct(), ord.getTotal().doubleValue(), finalPaymentId,
                                        "pending", ord.getCreated().getTime(), qrPayload, orderItems));
                            }
                        }.runTask(plugin);

                    } catch (Exception ex) {
                        if (!orderPersisted && createdPixData != null && automaticMode) {
                            try {
                                MercadoPagoAPI.cancelPayment(plugin, createdPixData.getPaymentId());
                            } catch (Exception ignored) {
                            }
                        }
                        TimeManager.resetDelay(playerName, "create");
                        plugin.getLogger().warning("Erro ao gerar pedido PIX para " + playerName + ": " + ex.getMessage());
                        MSG.sendMessage(p, "erro");
                        SoundManager.play(p, SoundManager.CONNECTION_ERROR);
                    } finally {
                        OrderManager.releaseCreateLock(playerName);
                    }
                }
            }.runTaskAsynchronously(plugin);
        } else if (isHistoryMenu) {
            e.setCancelled(true);
            if (e.getClickedInventory() == null || !e.getClickedInventory().equals(topInv)) return;
            if (e.getCurrentItem() == null || e.getCurrentItem().getType() == Material.AIR) return;
            if (isClickDebounced(playerKey)) return;

            if (e.getSlot() == 27) {
                InventoryManager.openMenu(p, "principal");
                return;
            }
            if (e.getSlot() == 35) {
                p.closeInventory();
                InventoryManager.openInfo(p);
                return;
            }

            if (e.getSlot() >= 0 && e.getSlot() < 27 && e.getCurrentItem().getType() == Material.CLOCK) {
                Integer clickedOrderId = apHolder != null ? apHolder.getHistoryOrderId(e.getSlot()) : null;
                if (clickedOrderId == null) return;
                AutoPix plugin = AutoPix.getInstance();
                if (plugin == null) return;

                if (e.isShiftClick()) {
                    p.closeInventory();
                    if (!TimeManager.canExecute(plugin, p, "cancel")) {
                        return;
                    }
                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        Order targetOrder = OrderManager.getOrderById(clickedOrderId);
                        if (targetOrder == null || targetOrder.isValidated()
                                || !isOrderOwnedByPlayer(targetOrder, p)
                                || (targetOrder.getStatus() != OrderStatus.CREATED
                                    && targetOrder.getStatus() != OrderStatus.PENDING
                                    && targetOrder.getStatus() != OrderStatus.PAYMENT_PENDING)) {
                            MSG.sendMessage(p, "sem-pedido-pendente");
                            return;
                        }
                        PixData pd = OrderManager.getPixData(targetOrder);
                        if (!OrderManager.cancelOrder(targetOrder.getId(), "cancelled_by_player")) {
                            MSG.sendMessage(p, "erro-cancelar");
                            SoundManager.play(p, SoundManager.CONNECTION_ERROR);
                            return;
                        }
                        OrderManager.refreshStatsCacheAsync(plugin);
                        TimeManager.resetDelay(p.getName(), "create");
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            InventoryManager.removeUnpaidMaps(p);
                            SoundManager.play(p, SoundManager.PAYMENT_CANCELLED);
                            MSG.sendActionBar(p, "actionbar-cancelado");
                            MSG.sendMessage(p, "cancelado");
                            InventoryManager.refreshOpenInventory(p);
                            AutoPixEventDispatcher.dispatch(new PaymentCancelledEvent(
                                    targetOrder.getId(), targetOrder.getPlayer(), p.getUniqueId(),
                                    targetOrder.getProduct(), targetOrder.getTotal().doubleValue(),
                                    pd != null ? pd.getPaymentId() : null,
                                    "cancelled", "cancelled_by_player"));
                        });
                    });
                } else {
                    p.closeInventory();
                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        Order targetOrder = OrderManager.getOrderById(clickedOrderId);
                        if (targetOrder != null && !targetOrder.isValidated()
                                && isOrderOwnedByPlayer(targetOrder, p)
                                && (targetOrder.getStatus() == OrderStatus.CREATED
                                    || targetOrder.getStatus() == OrderStatus.PENDING
                                    || targetOrder.getStatus() == OrderStatus.PAYMENT_PENDING)) {
                            PixData pd = OrderManager.getPixData(targetOrder);
                            if (pd != null && pd.isPending()) {
                                InventoryManager.restorePendingMapToPlayer(p, targetOrder, pd);
                            }
                        }
                    });
                }
            }
        } else if (InventoryManager.isPaymentMap(e.getCurrentItem()) || InventoryManager.isPaymentMap(e.getCursor())) {
            e.setCancelled(true);
        }
    }

    private static PendingConfirmationSession resolveConfirmationSession(AutoPixInventoryHolder apHolder, String playerKey) {
        if (apHolder != null && apHolder.getConfirmProduct() != null) {
            return new PendingConfirmationSession(
                    apHolder.getConfirmMenu(),
                    apHolder.getConfirmSlot(),
                    apHolder.getConfirmProduct(),
                    apHolder.getConfirmFinalPrice(),
                    apHolder.getConfirmCoupon(),
                    apHolder.getConfirmDiscountPercent());
        }
        return PENDING_CONFIRMATIONS.get(playerKey);
    }

    private static boolean isOrderOwnedByPlayer(Order order, Player player) {
        if (order == null || player == null) return false;
        if (order.getPlayerUuid() != null && order.getPlayerUuid().equals(player.getUniqueId())) {
            return true;
        }
        return order.getPlayer() != null && order.getPlayer().equalsIgnoreCase(player.getName());
    }

    @EventHandler
    public void onCheckoutFailed(CheckoutFailedEvent event) {
        Player player = Bukkit.getPlayer(event.getPlayerUniqueId());
        if (player == null || !player.isOnline()) {
            player = Bukkit.getPlayerExact(event.getPlayerName());
        }
        if (player == null || !player.isOnline()) return;

        if ("pending_order".equalsIgnoreCase(event.getReason())) {
            MSG.sendMessage(player, "cancelar-primeiro");
        } else {
            MSG.sendMessage(player, "erro");
        }
        SoundManager.play(player, SoundManager.CONNECTION_ERROR);
    }

    private static boolean isClickDebounced(String playerKey) {
        long now = System.currentTimeMillis();
        Long last = LAST_CLICK_MS.get(playerKey);
        if (last != null && (now - last) < 250L) {
            return true;
        }
        LAST_CLICK_MS.put(playerKey, now);
        return false;
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent e) {
        ItemStack item = e.getItemDrop().getItemStack();
        if (InventoryManager.isPaymentMap(item)) {
            if (item.getItemMeta().hasLore()) {
                e.setCancelled(true);
            } else {
                e.getItemDrop().remove();
            }
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.hasItem() && InventoryManager.isPaymentMap(e.getItem())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        e.getDrops().removeIf(InventoryManager::isPaymentMap);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        final Player p = e.getPlayer();
        OrderManager.markPlayerOnline(p.getName(), p.getUniqueId());
        CartManager.preloadCartAsync(p.getUniqueId());
        io.github.warleysr.autopix.delivery.DeliveryManager.processPendingDeliveries(p);

        final AutoPix plugin = AutoPix.getInstance();
        if (plugin == null) return;

        new BukkitRunnable() {
            @Override
            public void run() {
                if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
                    return;
                }
                Order order = OrderManager.getLastOrder(p.getName());
                if (order == null) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (p.isOnline()) InventoryManager.removeUnpaidMaps(p);
                    });
                    return;
                }

                int maxMinutes = Math.max(1, plugin.getConfig().getInt("mapa.tempo-pagar", 30));
                long elapsedMinutes = TimeUnit.MILLISECONDS.toMinutes(
                        Math.max(0L, System.currentTimeMillis() - order.getCreated().getTime()));

                if (order.isValidated() || elapsedMinutes >= maxMinutes) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (p.isOnline()) InventoryManager.removeUnpaidMaps(p);
                    });
                    return;
                }

                List<OrderItem> savedItems = OrderManager.getOrderItems(order.getId());
                OrderProduct op = savedItems.isEmpty()
                        ? InventoryManager.getProductByOrder(order)
                        : new OrderProduct(order.getProduct(), order.getTotal(), null,
                                java.util.Collections.emptyList(), java.util.Collections.emptyList());
                if (op == null) return;

                PixData pd = OrderManager.getPixData(order);
                if (pd == null || !pd.isPending()) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (p.isOnline()) InventoryManager.removeUnpaidMaps(p);
                    });
                    return;
                }

                final long remainingMinutes = Math.max(1L, maxMinutes - elapsedMinutes);
                try {
                    final BufferedImage qrCode = ImageCreator.generateQR(pd.getQrCode());
                    new BukkitRunnable() {
                        @Override
                        public void run() {
                            if (!p.isOnline()) return;
                            int mapSlot = InventoryManager.findPaymentMapSlot(p);
                            if (mapSlot >= 0) {
                                ItemStack map = ImageCreator.generateMap(qrCode, p, op);
                                p.getInventory().setItem(mapSlot, map);
                            }
                            MSG.sendMessage(p, "pedido-recuperado-join",
                                    "{produto}", order.getProduct(),
                                    "{tempo}", Long.toString(remainingMinutes),
                                    "{id}", Integer.toString(order.getId()));
                            MSG.sendActionBar(p, "actionbar-pendente",
                                    "{produto}", order.getProduct(),
                                    "{tempo}", Long.toString(remainingMinutes));
                        }
                    }.runTask(plugin);
                } catch (Exception ex) {
                    plugin.getLogger().warning("Erro ao recuperar QR Code no login de "
                            + p.getName() + ": " + ex.getMessage());
                }
            }
        }.runTaskAsynchronously(plugin);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        String playerKey = p.getName().toLowerCase(Locale.ROOT);
        OrderManager.markPlayerOffline(p.getName());
        PENDING_CONFIRMATIONS.remove(playerKey);
        SET_DISCOUNT.remove(playerKey);
        SET_CART_COUPON.remove(playerKey);
        LAST_CLICK_MS.remove(playerKey);
    }

    @SuppressWarnings("deprecation")
    @EventHandler
    public void onChat(AsyncPlayerChatEvent e) {
        if (e.isCancelled()) return;
        Player p = e.getPlayer();
        String playerKey = p.getName().toLowerCase(Locale.ROOT);

        if (SET_CART_COUPON.contains(playerKey)) {
            e.setCancelled(true);
            String rawCoupon = e.getMessage().trim();
            if (rawCoupon.equalsIgnoreCase("cancelar")) {
                SET_CART_COUPON.remove(playerKey);
                MSG.sendMessage(p, "compra-cancelada");
                SoundManager.play(p, SoundManager.PAYMENT_CANCELLED);
                return;
            }

            FileConfiguration cfg = AutoPix.getInstance().getConfig();
            String coupon = findCouponKeyIgnoreCase(cfg, rawCoupon);
            if (coupon == null) {
                MSG.sendMessage(p, "cupom-invalido");
                SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                return;
            }

            List<CartItem> cartItems = CartManager.getItems(p);
            if (cartItems.isEmpty()) {
                SET_CART_COUPON.remove(playerKey);
                MSG.sendMessage(p, "compra-cancelada");
                return;
            }

            if (cfg.isSet("cupons." + coupon + ".validade")) {
                String expire = cfg.getString("cupons." + coupon + ".validade", "").trim();
                if (!expire.isEmpty()) {
                    try {
                        LocalDate expireDate = LocalDate.parse(expire, COUPON_DATE_FORMAT);
                        if (LocalDate.now().isAfter(expireDate)) {
                            MSG.sendMessage(p, "cupom-expirado");
                            SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                            return;
                        }
                    } catch (DateTimeParseException ex) {
                        AutoPix.getInstance().getLogger().warning("Data de validade invalida no cupom "
                                + coupon + ": " + expire);
                    }
                }
            }

            List<String> allowed = cfg.getStringList("cupons." + coupon + ".itens");
            boolean appliesToAll = !allowed.isEmpty();
            for (CartItem item : cartItems) {
                if (!isProductAllowedForCoupon(allowed, item.getProduct())) {
                    appliesToAll = false;
                    break;
                }
            }
            if (!appliesToAll) {
                MSG.sendMessage(p, "cupom-nao-aplicavel");
                SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                return;
            }

            int discount = Math.max(1, Math.min(99, cfg.getInt("cupons." + coupon + ".porcentagem", 0)));
            CartManager.applyDiscount(p, coupon, discount);
            SET_CART_COUPON.remove(playerKey);
            final String totalFormatted = String.format(Locale.ROOT, "%.2f", CartManager.getTotal(p)).replace('.', ',');
            SoundManager.play(p, SoundManager.CONFIRM_PURCHASE);
            Bukkit.getScheduler().runTask(AutoPix.getInstance(), () -> {
                if (p.isOnline()) {
                    p.sendMessage("§b[BetterAutoPix] §aCupom " + coupon + " aplicado: -" + discount
                            + "%. Total: §fR$ " + totalFormatted);
                    InventoryManager.openCartMenu(p);
                }
            });
            return;
        }

        if (!SET_DISCOUNT.contains(playerKey)) return;

        e.setCancelled(true);

        String rawCoupon = e.getMessage().trim();
        if (rawCoupon.equalsIgnoreCase("cancelar")) {
            SET_DISCOUNT.remove(playerKey);
            PENDING_CONFIRMATIONS.remove(playerKey);
            MSG.sendMessage(p, "compra-cancelada");
            SoundManager.play(p, SoundManager.PAYMENT_CANCELLED);
            return;
        }

        FileConfiguration cfg = AutoPix.getInstance().getConfig();
        String matchedCoupon = findCouponKeyIgnoreCase(cfg, rawCoupon);
        if (matchedCoupon == null) {
            MSG.sendMessage(p, "cupom-invalido");
            SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
            return;
        }

        PendingConfirmationSession session = PENDING_CONFIRMATIONS.get(playerKey);
        if (session == null || session.product == null) {
            SET_DISCOUNT.remove(playerKey);
            return;
        }
        OrderProduct op = (session.menu != null && session.slot >= 0)
                ? (InventoryManager.getOrderProduct(session.menu, session.slot) != null
                    ? InventoryManager.getOrderProduct(session.menu, session.slot)
                    : session.product)
                : session.product;
        if (op == null) {
            SET_DISCOUNT.remove(playerKey);
            PENDING_CONFIRMATIONS.remove(playerKey);
            return;
        }

        if (!isProductAllowedForCoupon(cfg.getStringList("cupons." + matchedCoupon + ".itens"), op.getProduct())) {
            MSG.sendMessage(p, "cupom-nao-aplicavel");
            SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
            return;
        }

        if (cfg.isSet("cupons." + matchedCoupon + ".validade")) {
            String expire = cfg.getString("cupons." + matchedCoupon + ".validade", "").trim();
            if (!expire.isEmpty()) {
                try {
                    LocalDate expireDate = LocalDate.parse(expire, COUPON_DATE_FORMAT);
                    if (LocalDate.now().isAfter(expireDate)) {
                        MSG.sendMessage(p, "cupom-expirado");
                        SoundManager.play(p, SoundManager.PAYMENT_REJECTED);
                        return;
                    }
                } catch (DateTimeParseException ex) {
                    AutoPix.getInstance().getLogger().warning("Data de validade invalida no cupom "
                            + matchedCoupon + ": " + expire);
                }
            }
        }

        int discount = Math.max(1, Math.min(99, cfg.getInt("cupons." + matchedCoupon + ".porcentagem", 0)));
        BigDecimal subtotal = op.getPriceDecimal();
        BigDecimal discountAmount = subtotal.multiply(BigDecimal.valueOf(discount))
                .divide(BigDecimal.valueOf(100L), 2, RoundingMode.HALF_UP);
        BigDecimal newPrice = subtotal.subtract(discountAmount).setScale(2, RoundingMode.HALF_UP);
        if (subtotal.compareTo(MIN_ORDER_TOTAL) >= 0 && newPrice.compareTo(MIN_ORDER_TOTAL) < 0) {
            newPrice = MIN_ORDER_TOTAL;
        }

        SET_DISCOUNT.remove(playerKey);
        PENDING_CONFIRMATIONS.put(playerKey, new PendingConfirmationSession(
                session.menu, session.slot, op, newPrice, matchedCoupon, discount));

        String formattedValue = String.format(Locale.ROOT, "%.2f", newPrice).replace('.', ',');
        MSG.sendMessage(p, "cupom-aplicado",
                "{porcentagem}", Integer.toString(discount),
                "{valor}", formattedValue,
                "{produto}", op.getProduct());
        SoundManager.play(p, SoundManager.CONFIRM_PURCHASE);

        final BigDecimal finalPrice = newPrice;
        final String couponName = matchedCoupon;
        final int finalDiscount = discount;
        new BukkitRunnable() {
            @Override
            public void run() {
                if (p.isOnline()) {
                    InventoryManager.openConfirmation(p, session.menu, session.slot, op, finalPrice, couponName, finalDiscount);
                }
            }
        }.runTask(AutoPix.getInstance());
    }

    private static String findCouponKeyIgnoreCase(FileConfiguration cfg, String input) {
        ConfigurationSection section = cfg.getConfigurationSection("cupons");
        if (section == null || input == null) return null;
        for (String key : section.getKeys(false)) {
            if (key.equalsIgnoreCase(input.trim())) {
                return key;
            }
        }
        return null;
    }

    private static boolean isProductAllowedForCoupon(List<String> allowedItems, String productName) {
        if (allowedItems == null || productName == null) return false;
        for (String item : allowedItems) {
            if (item != null && item.trim().equalsIgnoreCase(productName.trim())) {
                return true;
            }
        }
        return false;
    }
}
