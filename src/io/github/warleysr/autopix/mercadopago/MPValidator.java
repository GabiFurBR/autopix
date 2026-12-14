package io.github.warleysr.autopix.mercadopago;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import io.github.warleysr.autopix.AutoPix;
import io.github.warleysr.autopix.MSG;
import io.github.warleysr.autopix.OrderManager;
import io.github.warleysr.autopix.SoundManager;
import io.github.warleysr.autopix.api.OrderStatus;
import io.github.warleysr.autopix.domain.Order;
import io.github.warleysr.autopix.domain.OrderItem;
import io.github.warleysr.autopix.domain.OrderProduct;
import io.github.warleysr.autopix.domain.PixData;
import io.github.warleysr.autopix.inventory.InventoryManager;

public class MPValidator {

    private static final int PAGE_SIZE = 50;
    private static final int MAX_SEARCH_OFFSET = 10000;

    private static final Set<String> VALIDATING_TXIDS = ConcurrentHashMap.newKeySet();

    public static void validateTransaction(AutoPix ap, String txid, Player p) {
        if (ap == null || txid == null || p == null) return;
        validateTransactionForPlayer(ap, txid, p.getUniqueId(), p.getName(), p);
    }

    public static boolean validateTransactionForPlayer(AutoPix ap, String txid, UUID playerUuid,
                                                      String playerName, Player onlinePlayer) {
        if (ap == null || txid == null || (playerUuid == null && playerName == null)) return false;
        String normalizedTxId = txid.trim();
        String normalizedLookupId = normalizedTxId.toUpperCase(Locale.ROOT);

        if (!VALIDATING_TXIDS.add(normalizedLookupId)) {
            if (onlinePlayer != null) {
                MSG.sendMessage(onlinePlayer, "processando-pedido");
            }
            return false;
        }

        try {
            OrderManager.TransactionCheck check = OrderManager.checkTransactionStatus(normalizedTxId);
            if (check == OrderManager.TransactionCheck.ALREADY_VALIDATED) {
                if (onlinePlayer != null) {
                    MSG.sendMessage(onlinePlayer, "ja-validado");
                    SoundManager.play(onlinePlayer, SoundManager.PAYMENT_REJECTED);
                }
                return false;
            }
            if (check == OrderManager.TransactionCheck.DB_ERROR) {
                if (onlinePlayer != null) {
                    MSG.sendMessage(onlinePlayer, "erro-validar");
                    SoundManager.play(onlinePlayer, SoundManager.CONNECTION_ERROR);
                }
                return false;
            }

            String token = MercadoPagoAPI.resolveValidToken(ap);
            if (token == null) {
                if (onlinePlayer != null) {
                    MSG.sendMessage(onlinePlayer, "erro-validar");
                    SoundManager.play(onlinePlayer, SoundManager.CONNECTION_ERROR);
                }
                return false;
            }

            List<Order> orders = OrderManager.getOrdersByPlayer(playerUuid, playerName);
            if (orders.isEmpty()) {
                if (onlinePlayer != null) {
                    MSG.sendMessage(onlinePlayer, "pix-nao-validado");
                    SoundManager.play(onlinePlayer, SoundManager.PAYMENT_REJECTED);
                }
                return false;
            }

            String searchBaseUrl = MercadoPagoAPI.getApiBaseUrl() + "/search";

            // Mercado Pago returns up to 50 payments per page. Continue through
            // subsequent pages instead of silently ignoring older valid PIX payments.
            for (int offset = 0; offset <= MAX_SEARCH_OFFSET; offset += PAGE_SIZE) {
                String url = searchBaseUrl + "?sort=date_created&criteria=desc&limit="
                        + PAGE_SIZE + "&offset=" + offset;
                MercadoPagoAPI.HttpResult httpResult = MercadoPagoAPI.executeGetWithRetry(url, token, 8000, 10000);
                int statusCode = httpResult.getStatusCode();
                String responseBody = httpResult.getBody();

                if (statusCode != 200) {
                    ap.getLogger().warning("Falha ao buscar transacoes no Mercado Pago (HTTP "
                            + statusCode + "): "
                            + OrderManager.redactSensitive(MercadoPagoAPI.extractSafeErrorSummary(responseBody)));
                    if (onlinePlayer != null) {
                        MSG.sendMessage(onlinePlayer, "erro-validar");
                        SoundManager.play(onlinePlayer, SoundManager.CONNECTION_ERROR);
                    }
                    return false;
                }

                JSONObject json = (JSONObject) new JSONParser().parse(responseBody);
                JSONArray results = (JSONArray) json.get("results");
                if (results == null || results.isEmpty()) break;

                for (Object resElem : results) {
                    if (!(resElem instanceof JSONObject)) continue;
                    JSONObject paymentJson = (JSONObject) resElem;

                    String status = paymentJson.get("status") != null
                            ? String.valueOf(paymentJson.get("status")) : "";
                    if (!"approved".equalsIgnoreCase(status)) continue;

                    Object currencyObj = paymentJson.get("currency_id");
                    if (currencyObj != null && !String.valueOf(currencyObj).trim().isEmpty()
                            && !"BRL".equalsIgnoreCase(String.valueOf(currencyObj).trim())) {
                        continue;
                    }

                    JSONObject details = (JSONObject) paymentJson.get("transaction_details");
                    if (details == null || details.get("transaction_id") == null) continue;

                    String transaction = String.valueOf(details.get("transaction_id")).trim();
                    String extractedTxId = transaction.regionMatches(true, 0, "PIX", 0, 3)
                            && transaction.length() > 3
                            ? transaction.substring(3) : transaction;
                    if (!extractedTxId.equalsIgnoreCase(normalizedLookupId)) continue;

                    Object paidObj = details.get("total_paid_amount");
                    if (paidObj == null) {
                        paidObj = paymentJson.get("transaction_amount");
                    }
                    if (paidObj == null) continue;

                    BigDecimal paidDecimal;
                    try {
                        BigDecimal rawPaid = new BigDecimal(String.valueOf(paidObj).trim());
                        if (rawPaid.compareTo(new BigDecimal("0.01")) < 0
                                || rawPaid.stripTrailingZeros().scale() > 2) {
                            continue;
                        }
                        paidDecimal = rawPaid.setScale(2, RoundingMode.HALF_UP);
                    } catch (NumberFormatException ignored) {
                        continue;
                    }

                    String paymentId = paymentJson.get("id") != null
                            ? String.valueOf(paymentJson.get("id")) : null;

                    for (Order order : orders) {
                        if (order.isValidated()) continue;
                        OrderStatus orderStatus = order.getStatus();
                        if (orderStatus != null
                                && orderStatus != OrderStatus.CREATED
                                && orderStatus != OrderStatus.PENDING
                                && orderStatus != OrderStatus.PAYMENT_PENDING) {
                            continue;
                        }

                        // Manual orders either have no pix_data row or use a synthetic manual_ payment_id.
                        PixData pd = OrderManager.getPixData(order);
                        if (pd != null && (pd.getPaymentId() == null || !pd.getPaymentId().startsWith("manual_"))) {
                            continue;
                        }

                        List<OrderItem> orderItems = OrderManager.getOrderItems(order.getId());
                        OrderProduct op = (orderItems.isEmpty() && Bukkit.getServer() != null)
                                ? InventoryManager.getProductByOrder(order)
                                : null;
                        if (orderItems.isEmpty() && op == null) continue;

                        BigDecimal expectedTotal = order.getTotal() != null
                                ? order.getTotal().setScale(2, RoundingMode.HALF_UP)
                                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                        if (expectedTotal.compareTo(paidDecimal) != 0) continue;

                        if (OrderManager.approveManualOrder(order, normalizedTxId)) {
                            if (orderItems.isEmpty()) {
                                OrderManager.deliverApprovedOrderOnMainThread(
                                        ap, order, op, paymentId, normalizedTxId);
                            } else {
                                OrderManager.deliverApprovedOrderOnMainThread(
                                        ap, order, orderItems, paymentId, normalizedTxId);
                            }
                            return true;
                        } else {
                            if (onlinePlayer != null) {
                                MSG.sendMessage(onlinePlayer, "erro-validar");
                                SoundManager.play(onlinePlayer, SoundManager.CONNECTION_ERROR);
                            }
                            return false;
                        }
                    }
                }

                if (results.size() < PAGE_SIZE) break;
            }

            if (onlinePlayer != null) {
                MSG.sendMessage(onlinePlayer, "pix-nao-validado");
                SoundManager.play(onlinePlayer, SoundManager.PAYMENT_REJECTED);
            }
            return false;

        } catch (Exception e) {
            ap.getLogger().warning("Erro na validacao manual do PIX para "
                    + (playerName != null ? playerName : String.valueOf(playerUuid))
                    + ": " + OrderManager.redactSensitive(e.getMessage()));
            if (onlinePlayer != null) {
                MSG.sendMessage(onlinePlayer, "erro-validar");
                SoundManager.play(onlinePlayer, SoundManager.CONNECTION_ERROR);
            }
            return false;
        } finally {
            VALIDATING_TXIDS.remove(normalizedLookupId);
        }
    }
}
