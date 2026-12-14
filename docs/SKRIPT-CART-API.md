# BetterAutoPix — Cart & Skript API

Este documento descreve o fluxo nativo de loja/carrinho/confirmação direta e a fachada pública de integração disponível no **BetterAutoPix**.

---

## Fluxo Nativo de Loja, Confirmação Direta e Carrinho

Os jogadores podem abrir a loja com `/comprarpix` (`APMenuCommand`) ou `/pix menu` (`AutoPixCommand`).

### Interações no Menu da Loja (`SHOP`)
- **Clique esquerdo** em um produto: adiciona `1` unidade ao carrinho (`CartManager.add`).
- **Clique direito** em um produto: abre diretamente o menu de confirmação (`menu.confirmar`), exibindo resumo do pedido, opção de aplicar cupom no chat e botão para gerar o QR Code PIX daquele produto.
- Botão de **Carrinho** (`CHEST`): inserido automaticamente em cada menu de loja configurado para abrir `/pix carrinho`.
- Botão de **Histórico**: configurado por menu via `menu.<nome>.historico.slot` para abrir `/pix historico`.

### Menu do Carrinho (`/pix carrinho`)
- **Clique esquerdo** em um item: adicionar `+1`.
- **Clique direito** em um item: remover `-1`.
- **Shift + clique direito**: remover a linha inteira do carrinho.
- **Aplicar cupom** (slot 47): digitar o código do cupom no chat (ou `cancelar`).
- **Limpar carrinho** (slot 49): remove todos os itens.
- **Finalizar compra** (slot 53): gera uma única cobrança PIX para o total consolidado do carrinho.

O menu nativo e a API pública compartilham o mesmo estado de carrinho (`CartManager`) com cache em memória e persistência em banco (`autopix_carts` e `autopix_cart_items`).

Cupons usam a seção `cupons.<nome>` do `config.yml`. A porcentagem (`1–99`), a validade (`dd/MM/yyyy`) e a lista `itens` são validadas antes de aplicar o desconto (calculado em `BigDecimal` com piso mínimo de `R$ 0,01` quando o subtotal for `>= R$ 0,01`).

---

## API Pública (`AutoPixAPI`)

Classe principal (namespace preservado para retrocompatibilidade):

```java
io.github.warleysr.autopix.api.AutoPixAPI
```

### Métodos de Carrinho & Checkout Legado/Bukkit (Thread Principal)

Os métodos abaixo que alteram o carrinho ou iniciam checkout devem ser chamados na **thread principal do Bukkit**:

| Método | Finalidade |
| :--- | :--- |
| `addToCart(Player, String menu, int slot, int quantity)` | Adiciona o produto configurado no slot (base 0) do menu especificado. |
| `removeFromCart(Player, String itemKey)` | Remove uma linha pelo `CartItem.getKey()`. |
| `changeQuantity(Player, String itemKey, int delta)` | Altera a quantidade da linha (remove se `<= 0`). |
| `setQuantity(Player, String itemKey, int quantity)` | Define a quantidade exata, ou remove se `<= 0`. |
| `getCartItems(Player)` | Retorna snapshot imutável dos `CartItem` do carrinho. |
| `getCartSubtotal(Player)` | Retorna o subtotal (`float`) antes de descontos. |
| `getCartSubtotalDecimal(Player)` | Retorna o subtotal exato (`BigDecimal`, escala 2). |
| `getCartTotal(Player)` | Retorna o total final (`float`) após desconto. |
| `getCartTotalDecimal(Player)` | Retorna o total final exato (`BigDecimal`, escala 2). |
| `getCartItemCount(Player)` | Retorna a soma das quantidades dos itens no carrinho. |
| `getCartCoupon(Player)` | Retorna o cupom aplicado, ou `null`. |
| `applyCartDiscount(Player, String couponName, int percent)` | Aplica desconto de `1–99%` (valide a elegibilidade do cupom antes de chamar). |
| `clearCart(Player)` | Esvazia o carrinho. |
| `openShopMenu(Player)` | Abre o menu `principal` da loja. |
| `openCartMenu(Player)` | Abre o menu GUI do carrinho. |
| `checkout(Player)` | Inicia checkout sem entregar mapa; escute `OrderCreatedEvent` para obter o QR payload. |
| `checkout(Player, boolean giveMap)` | Inicia checkout e opcionalmente entrega o mapa QR ao jogador. |

Todas as operações de rede e JDBC durante o checkout rodam assincronamente. `checkout(...)` retorna `true` se a requisição foi aceita para processamento (não significa pagamento já aprovado).

### API Moderna Assíncrona (`CompletionStage`)

Para integrações orientadas a `UUID`, `catalog.yml`, doações customizadas, entregas customizadas e assinaturas:

- `createOrder(CheckoutRequest)` -> `CompletionStage<OrderCreationResult>` (suporta carrinho, `customItems` e `customDonationAmount` quando `catalog.custom_donation.enabled: true`)
- `getOrder(String orderId)` -> `CompletionStage<Order>`
- `getPayment(String paymentId)` -> `CompletionStage<Payment>`
- `getPixCopyPaste(String orderId)` -> `CompletionStage<String>`
- `cancelOrder(String orderId, String reason)` -> `CompletionStage<Boolean>`
- `addToCart(UUID, String productId, String offerId, int quantity)` / `removeFromCart` / `clearCart` / `getCart` / `applyCoupon` / `removeCoupon`
- `createSubscription(UUID, String productId, String planId)` / `renewSubscription` / `payOrRenewSubscription` / `getSubscriptionInvoices` / `cancelSubscription` / `getSubscription` / `getPlayerSubscriptions`
- `confirmCustomDelivery(int orderId, int itemIndex, String claimToken)` (e sobrecarga `String, String, String`)
- `failCustomDelivery(int orderId, int itemIndex, String claimToken, String reason [, boolean retryable])`
- `processWebhookNotification(...)` (`boolean`) e `processWebhookNotificationDetailed(...)` (`WebhookProcessOutcome`)

---

## Modelos e Eventos

### `CartItem`
Cada linha do carrinho expõe:
- `getKey()` (`menu:slot` ou `productId:offerId`), `getMenu()`, `getSlot()`, `getProductId()`, `getOfferId()`
- `getProduct()`, `getQuantity()`
- `getUnitPrice()` (`float`), `getUnitPriceDecimal()` (`BigDecimal`)
- `getLineTotal()` (`float`), `getLineTotalDecimal()` (`BigDecimal`)
- `getDeliveryType()`, `getDeliveryHandler()`, `getPreCommands()`, `getCommands()`

### Eventos Principais para Skript (`skript-reflect`)
Os eventos são despachados na thread principal do servidor sem que o BetterAutoPix dependa do Skript em tempo de compilação:

- **`OrderCreatedEvent`**:
  - `getOrderId()`, `getPlayer()`, `getPlayerName()`, `getPlayerUniqueId()`
  - `getProduct()` (ex.: nome do produto ou `Carrinho (3 itens)`)
  - `getAmount()` (`double`), `getPaymentId()`, `getStatus()`, `getCreatedAt()`
  - `getQrCode()` (payload PIX copia-e-cola), `getItems()` (`List<OrderItem>`)
- **`PaymentApprovedEvent`**:
  - `getOrderId()`, `getPlayer()`, `getPlayerName()`, `getPlayerUniqueId()`
  - `getProduct()`, `getAmount()` (`double`), `getPrice()` (`double`), `getPriceDecimal()` (`BigDecimal`)
  - `getPaymentId()`, `getTransactionId()`, `getStatus()`, `getItems()` (`List<OrderItem>`)
- **`CheckoutFailedEvent`**:
  - `getPlayerName()`, `getPlayerUniqueId()`, `getReason()` (`pending_order`, `mercadopago_error`, `empty_qr`, `database_error`, `checkout_error`)
- **`DeliveryStartedEvent` / `DeliveryCompletedEvent` / `DeliveryFailedEvent` / `DeliveryNeedsReviewEvent`**:
  - Usados para entregas customizadas `skript` ou `hybrid` com `getOrderId()`, `getItemIndex()`, `getClaimToken()`, `getDeliveryType()`, `getHandler()`, `getOrderItem()`.

### `OrderItem`
Cada item persistido em `autopix_order_items` expõe:
- `getProductId()`, `getOfferId()`, `getProduct()`, `getQuantity()`
- `getUnitPrice()` (`float`), `getUnitPriceDecimal()` (`BigDecimal`)
- `getLineTotal()` (`float`), `getLineTotalDecimal()` (`BigDecimal`)
- `getDeliveryType()`, `getDeliveryHandler()`, `getPreCommands()`, `getCommands()`

O snapshot do pedido (`autopix_order_items`) é gravado na mesma transação SQL que o pedido (`autopix_orders`) e os dados PIX (`autopix_pix_data`). A recuperação de entregas lê esse snapshot salvo no banco, protegendo compras pendentes/aprovadas contra alterações posteriores de preços ou comandos na loja.

Placeholders em comandos de entrega (`DeliveryManager` / `AutoPixAPI`):
- `{player}` — nome do comprador
- `{produto}` — nome do produto da linha
- `{quantidade}` — quantidade adquirida
- `{preco}` — total da linha formatado com vírgula decimal
- `{duracao}` — duração da oferta (quando definida no catálogo)

Cada comando é executado uma única vez por entrada configurada; para conceder múltiplas unidades, utilize `{quantidade}` diretamente no comando.

---

## Notas de Segurança

- Um lock por jogador (`CREATING_ORDER_PLAYERS`) impede checkouts simultâneos duplicados.
- Cada revisão inalterada do carrinho reutiliza a mesma `X-Idempotency-Key` no Mercado Pago; alterar item, quantidade ou cupom gera uma nova chave.
- Se a persistência local do pedido falhar após a cobrança no Mercado Pago, o plugin tenta cancelar a cobrança órfã automaticamente.
- A aprovação de pagamento é atômica (`WHERE pix IS NULL` e `WHERE LOWER(status) = 'pending'`) e valida moeda (`BRL`), referência externa e igualdade exata em `BigDecimal`.
- Se uma entrega com execução de comandos (`autopix` ou `hybrid`) for interrompida antes da confirmação final, o outbox transita para `needs_review` em vez de re-executar comandos cegamente.
