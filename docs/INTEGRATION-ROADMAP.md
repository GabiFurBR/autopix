# BetterAutoPix — Integration Roadmap & Guide

Este guia documenta as integrações oficiais suportadas pelo **BetterAutoPix** (mantido pela **NeoLabs**), preservando o namespace público `io.github.warleysr.autopix.*` para total retrocompatibilidade com scripts e plugins existentes.

---

## 1. Skript & Bukkit Events Bridge (Implementado)

O BetterAutoPix despacha eventos Bukkit imutáveis (`super(false)`) exclusivamente na **thread principal do servidor** através de `AutoPixEventDispatcher`, sob o pacote:

```text
io.github.warleysr.autopix.events
```

Os eventos nunca expõem tokens de acesso do Mercado Pago, chaves PIX, credenciais do banco de dados ou segredos de webhook.

### Eventos de Pedido e Pagamento
- `OrderCreatedEvent`: `getOrderId()`, `getPlayer()`, `getPlayerName()`, `getPlayerUniqueId()`, `getProduct()`, `getAmount()` (`double`), `getPaymentId()`, `getStatus()`, `getCreatedAt()`, `getQrCode()`, `getItems()`
- `OrderCancelledEvent`: `getOrderId()`, `getPlayerUuid()`, `getPlayerName()`, `getPlayer()`, `getTotal()`, `getReason()`
- `OrderExpiredEvent`: `getOrderId()`, `getPlayerUuid()`, `getPlayerName()`, `getPlayer()`, `getTotal()`
- `PaymentApprovedEvent`: `getOrderId()`, `getPlayer()`, `getPlayerName()`, `getPlayerUniqueId()`, `getProduct()`, `getAmount()` (`double`), `getPrice()` (`double`), `getPriceDecimal()` (`BigDecimal`), `getPaymentId()`, `getTransactionId()`, `getStatus()`, `getItems()`
- `PaymentRejectedEvent`: `getOrderId()`, `getPlayer()`, `getPlayerName()`, `getPlayerUniqueId()`, `getProduct()`, `getAmount()`, `getPaidAmount()`, `getPaymentId()`, `getStatus()`, `getReason()`
- `PaymentCancelledEvent`: `getOrderId()`, `getPlayer()`, `getPlayerName()`, `getPlayerUniqueId()`, `getProduct()`, `getAmount()`, `getPaymentId()`, `getStatus()`, `getReason()`
- `PaymentExpiredEvent`, `PaymentFailedEvent`, `PaymentRefundedEvent`

### Eventos de Carrinho, Entrega e Assinatura
- `CartUpdatedEvent`, `CheckoutFailedEvent`
- `DeliveryStartedEvent` (inclui `getClaimToken()`, `getDeliveryType()`, `getHandler()`, `getOrderItem()`), `DeliveryCompletedEvent`, `DeliveryFailedEvent`, `DeliveryNeedsReviewEvent`
- `SubscriptionCreatedEvent`, `SubscriptionRenewedEvent`, `SubscriptionPaymentFailedEvent`, `SubscriptionCancelledEvent`, `SubscriptionSuspendedEvent`

### Exemplo em Skript (`skript-reflect`)

```skript
import:
    io.github.warleysr.autopix.events.PaymentApprovedEvent
    io.github.warleysr.autopix.events.OrderCreatedEvent

on PaymentApprovedEvent:
    set {_player} to event.getPlayerName()
    set {_produto} to event.getProduct()
    set {_valor} to event.getAmount()
    set {_pedido} to event.getOrderId()
    broadcast "&b[BetterAutoPix] &f%{_player}% &aadquiriu &e%{_produto}% &apor &aR$ %{_valor}%&a!"
```

---

## 2. PlaceholderAPI (Implementado)

O identificador registrado é `autopix`. Todos os placeholders são servidos a partir de cache em memória atualizado assincronamente por `OrderManager.refreshStatsCacheNow` e **nunca** executam queries SQL na thread chamadora:

| Placeholder (PT) | Alias (EN) |
| :--- | :--- |
| `%autopix_total_arrecadado%` | `%autopix_total_revenue%` |
| `%autopix_total_arrecadado_formatado%` | `%autopix_total_revenue_formatted%` |
| `%autopix_pagamentos_aprovados%` | `%autopix_approved_count%` |
| `%autopix_pedidos_pendentes%` | `%autopix_pending_count%` |
| `%autopix_jogador_gasto%` | `%autopix_player_spent%` |
| `%autopix_jogador_gasto_formatado%` | `%autopix_player_spent_formatted%` |
| `%autopix_jogador_compras%` | `%autopix_player_orders%` |
| `%autopix_top_<pos>%` | — |
| `%autopix_top_<pos>_nome%` | `%autopix_top_name_<pos>%` |
| `%autopix_top_<pos>_valor%` | `%autopix_top_value_<pos>%` |
| `%autopix_top_<pos>_valor_formatado%` | `%autopix_top_value_formatted_<pos>%` |
| `%autopix_top_<pos>_compras%` | `%autopix_top_orders_<pos>%` |

Plugins como **FancyHolograms**, **TAB** e **AdvancedServerList** podem consumir esses placeholders diretamente sem hooks adicionais.

---

## 3. Notificações Discord (Implementado)

Duas opções não conflitantes estão disponíveis:
1. **Orientada a eventos via Skript**: Escute `PaymentApprovedEvent` no Skript e envie mensagens/embeds via **DiSky** ou **DiscordSRV**.
2. **Discord Webhook nativo**: Habilite `discord.webhook.ativado: true` e configure `discord.webhook.url` (`https://...`) no `config.yml` para envio assíncrono nativo de embeds sem dependências extras, com redação automática da URL secreta em caso de erro nos logs.

---

## 4. Webhooks Mercado Pago & Reconciliação Detalhada (Implementado)

Para servidores que recebem notificações HTTP do Mercado Pago via reverse proxy HTTPS (Nginx / Cloudflare Tunnel) apontando para o receptor loopback (`automatico.webhook.ativado: true` em `127.0.0.1:8090`):

- `WebhookHttpServer` valida o limite de 64 KB (`HTTP 413`), assinatura HMAC-SHA256 (`x-signature` + `x-request-id` + `data.id`) e delega para:
  - `AutoPixAPI.processWebhookNotificationDetailed(...)` -> retorna `AutoPixAPI.WebhookProcessOutcome` (`PROCESSED`, `PERMANENTLY_REJECTED`, `UNAUTHORIZED`, `IGNORED`, `TRANSIENT_FAILURE`)
  - `OrderManager.reconcilePaymentDetailed(...)` -> retorna `OrderManager.ReconciliationOutcome` (`PROCESSED`, `PERMANENTLY_REJECTED`, `TRANSIENT_FAILURE`)
- Rejeições permanentes (`amount_mismatch`, `currency_mismatch`, `reference_mismatch`, pagamento recusado/cancelado) retornam `HTTP 200` ao provedor (marcando o evento em `autopix_webhook_events`) para evitar retentativas infinitas; apenas `TRANSIENT_FAILURE` retorna `HTTP 500`.

---

## 5. Recompensas por Comandos de Console

As entregas configuradas em `config.yml` (`menu.<nome>.produtos.<item>.comandos`) ou `catalog.yml` (`delivery.commands`) executam comandos de console na **thread principal** após a aprovação verificada e claim atômico no outbox (`autopix_deliveries`):

- **LuckPerms**: `lp user {player} parent addtemp vip 30d`
- **Essentials**: `eco give {player} 10000`
- **Oraxen**: `oraxen give {player} custom_item 1`
- **ExecutableItems / ExecutableBlocks / ExecutableEvents**: invoque seus comandos de recompensa via console.
- **Skript**: use entrega `autopix`, `skript` ou `hybrid` com confirmação explícita via `AutoPixAPI.confirmCustomDelivery(...)` / `failCustomDelivery(...)`.
