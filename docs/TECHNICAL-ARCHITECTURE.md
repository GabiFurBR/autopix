# BetterAutoPix — Arquitetura Técnica

Documento de referência técnica da arquitetura interna, contratos de estado, persistência, integração Mercado Pago e modelo de concorrência do **BetterAutoPix** (NeoLabs).

---

## 1. Mapa de Pacotes e Empacotamento

### Pacotes Java da Aplicação (Retrocompatíveis)
Todo o código da aplicação mantém o namespace `io.github.warleysr.autopix.*` para preservar compatibilidade binária e de scripts (`skript-reflect`) com integrações existentes:

| Pacote | Classes Principais | Responsabilidade |
| :--- | :--- | :--- |
| `io.github.warleysr.autopix` | `AutoPix`, `FoliaScheduler`, `OrderManager`, `DatabaseMigrationRunner`, `MSG`, `SoundManager`, `TimeManager` | Bootstrap, agendamento Paper/Folia (`AsyncScheduler`, `GlobalRegionScheduler`, `EntityScheduler`), pool HikariCP, migrações V1–V6, máquina de estados, mensagens, 9 gatilhos de som, cooldowns e redação de segredos |
| `...autopix.api` | `AutoPixAPI`, `Cart`, `CartResult`, `CheckoutRequest`, `DeliveryStatus`, `OrderCreationResult`, `OrderStatus`, `Payment`, `PaymentStatus`, `Subscription`, `SubscriptionInvoice`, `SubscriptionResult`, `SubscriptionStatus` | Fachada pública (`CompletionStage` + métodos legados de carrinho/checkout) |
| `...autopix.cart` | `CartImpl`, `CartManager` | Cache em memória + persistência JDBC (`autopix_carts`, `autopix_cart_items`) com lock por UUID e `BigDecimal` |
| `...autopix.catalog` | `CatalogManager`, `Category`, `Product`, `Offer`, `OfferType`, `DeliveryConfig`, `DeliveryType`, `CustomDonationConfig` | Leitura e validação atômica de `catalog.yml` com fallback para `config.yml` |
| `...autopix.commands` | `AutoPixCommand`, `APMenuCommand` | Comandos `/autopix` (`/ap`, `/pix`) e `/autopixmenu` (`/comprarpix`) com tab-completion |
| `...autopix.delivery` | `DeliveryManager` | Outbox persistente (`autopix_deliveries`), claim atômico (`claim_token`), estágios de execução e recuperação pós-crash |
| `...autopix.discord` | `DiscordNotifier` | Envio assíncrono opcional via Discord Webhook com redação de URL em logs |
| `...autopix.domain` | `Order`, `OrderItem`, `CartItem`, `OrderProduct`, `PaymentInfo`, `PixData`, `DonorInfo` | Modelos de domínio imutáveis/normalizados em `BigDecimal` |
| `...autopix.events` | `AutoPixEventDispatcher` e 20 classes `*Event` | Eventos Bukkit síncronos (`super(false)`) despachados exclusivamente na thread principal |
| `...autopix.expansion` | `AutoPixExpansion` | Expansão PlaceholderAPI (`%autopix_*%`) servida exclusivamente por cache em memória |
| `...autopix.inventory` | `AutoPixInventoryHolder`, `InventoryManager`, `InventoryListener` | Menus GUI (`SHOP`, `CART`, `CONFIRM`, `HISTORY`), proteção anti-drag, entrega segura de mapa QR com PDC (`payment_map`) |
| `...autopix.mercadopago` | `MercadoPagoAPI`, `MPValidator`, `WebhookHttpServer`, `WebhookValidator` | Cliente HTTP Mercado Pago com retry/backoff, validação manual E2E, receptor loopback HTTP e validação HMAC-SHA256 |
| `...autopix.qrcode` | `PixGenerator`, `CRC16`, `ImageCreator` | Geração de BRCode PIX estático (CRC16-CCITT UTF-8) e renderização de mapa 128×128 |
| `...autopix.subscription` | `SubscriptionManager` | Assinaturas baseadas em faturas por ciclo (`autopix_subscriptions`, `autopix_subscription_invoices`), carência e reconciliação |
| `com.google.zxing.**` | 35 classes ZXing | Encoder QR Code embarcado sob **Apache License 2.0** |

### Shaded JAR e Relocations (`pom.xml`)
- **Coordenadas Maven**: `io.github.gabifurbr:betterautopix:1.0`
- **Alvo de compilação**: Java 21 (`<maven.compiler.release>21</maven.compiler.release>`) contra `paper-api:1.21.4-R0.1-SNAPSHOT` (`api-version: '1.21'`, `folia-supported: true`).
- **Relocations internas**:
  - `com.zaxxer.hikari` -> `io.github.gabifurbr.betterautopix.libs.hikari`
  - `org.json.simple` -> `io.github.gabifurbr.betterautopix.libs.jsonsimple`
- **Drivers SQL**: `org.sqlite` mantido sem relocation (exigência JNI), `org.postgresql` e `com.mysql` com `ServicesResourceTransformer` para `META-INF/services/java.sql.Driver`.
- **Higiene do JAR**: `org/slf4j/**` e `org/checkerframework/**` excluídos (SLF4J é fornecido pelo Paper); assinaturas `*.SF/*.DSA/*.RSA`, `module-info.class` e `LICENSE`/`README`/`INFO_*` das dependências filtrados por artefato para preservar o `LICENSE` MIT do BetterAutoPix na raiz do JAR.

---

## 2. Fluxo Completo de Pagamento (10 Etapas)

1. **Abertura da Loja**: `/comprarpix` ou `/pix menu` abre o inventário `SHOP` (`InventoryManager.openMenu`).
2. **Seleção (Carrinho ou Confirmação Direta)**:
   - **Clique esquerdo**: adiciona `1` unidade ao carrinho (`CartManager.add`).
   - **Clique direito**: abre `menu.confirmar` (`InventoryManager.openConfirmation`) com snapshot do produto e sessão por jogador (`PENDING_CONFIRMATIONS`).
3. **Cupom via Chat & Carrinho**:
   - No menu `CART` (`/pix carrinho`) ou `CONFIRM`, o jogador pode aplicar um cupom (`cupons.<nome>`) via `AsyncPlayerChatEvent`.
   - O cálculo de desconto usa `BigDecimal` (`RoundingMode.HALF_UP`) com piso mínimo de `R$ 0,01` quando `subtotal >= 0,01`.
4. **Checkout Unificado (`AutoPixAPI.createOrder`, `AutoPixAPI.checkout`, `InventoryListener` CONFIRM)**:
   - Adquire lock por jogador (`CREATING_ORDER_PLAYERS`) e valida cooldown (`TimeManager`).
   - Em modo automático, impede múltiplos pedidos pendentes ativos no período vigente (`mapa.tempo-pagar`).
   - Suporta também **doação customizada** via `CheckoutRequest.customDonation(...)` (quando `catalog.custom_donation.enabled: true`) e **assinaturas** via `SubscriptionManager.createSubscription(...)`.
5. **Criação da Cobrança PIX**:
   - **Modo automático**: `MercadoPagoAPI.createPixPayment` envia `POST /v1/payments` com `X-Idempotency-Key` e payload `BigDecimal` validado.
   - **Modo manual**: `PixGenerator.generatePayload` gera BRCode estático e ID local `manual_<uuid>`.
6. **Persistência Transacional Unificada**:
   - `OrderManager.createOrderDetailed` grava atomicamente `autopix_orders` (`player_uuid`, `subtotal`, `discount`, `coupon_code`, `expires_at`, `idempotency_key`), `autopix_pix_data` e `autopix_order_items` (snapshot completo dos itens), seguido por `OrderManager.savePayment` (`autopix_payments`).
   - Se a persistência local falhar, o plugin tenta cancelar imediatamente a cobrança no Mercado Pago.
7. **Entrega do Mapa QR Code & Reconexão**:
   - `InventoryManager.deliverPaymentMapSafely` nunca sobrescreve itens existentes; marca o mapa com `PersistentDataContainer` (`payment_map`).
   - No `PlayerJoinEvent`, o mapa pendente é atualizado se presente, e `DeliveryManager.processPendingDeliveries(p)` processa entregas pendentes do outbox sem re-disparar `PaymentApprovedEvent` nem notificações duplicadas do Discord.
8. **Confirmação (Polling, Webhook ou Manual E2E)**:
   - **Polling**: `VALIDATE_TASK` (`automatico.intervalo >= 5s`) consulta `autopix_pix_data WHERE status = 'pending'` e chama `reconcilePixDataDetailed`.
   - **Webhook**: `WebhookHttpServer` valida assinatura HMAC-SHA256 e chama `AutoPixAPI.processWebhookNotificationDetailed` -> `reconcilePaymentDetailed`.
   - **Manual**: `/pix validar <E2E>` (`MPValidator`) busca pagamentos aprovados no Mercado Pago e aprova via `OrderManager.approveManualOrder`.
9. **Aprovação Atômica & Outbox de Entrega (`DeliveryManager`)**:
   - `approvePayment` / `approveManualOrder` atualizam `autopix_orders`, `autopix_pix_data`, `autopix_payments` e enfileiram `autopix_deliveries` na mesma transação.
   - Estratégias suportadas por item:
     - `autopix`: claim atômico (`STAGE_CLAIMED`) -> `STAGE_EXECUTING_COMMANDS` -> comandos na main thread -> `STAGE_COMPLETED` -> `DeliveryCompletedEvent`.
     - `skript`: claim -> `STAGE_AWAITING_CONFIRMATION` -> `DeliveryStartedEvent(claimToken)` -> aguarda `confirmCustomDelivery` / `failCustomDelivery` (ou timeout de 200 ticks).
     - `hybrid`: executa comandos na main thread -> `STAGE_AWAITING_CONFIRMATION` -> `DeliveryStartedEvent(claimToken)` -> falha após comandos vai para `needs_review` para evitar replay duplicado de comandos.
   - Quando todos os itens do pedido estão concluídos, `updateOrderStatusIfAllItemsDelivered` atualiza o pedido (`PAID`/`DELIVERING`) para `DELIVERED`.
10. **Expiração, Cancelamento e Assinaturas**:
    - `MAPS_TASK` (`OrderManager.processOrderExpirations`) atualiza actionbars/UI de jogadores online ativos e expira pedidos vencidos de jogadores **online e offline** usando cutoffs `Timestamp` neutros por dialeto. Antes de expirar no modo automático, consulta o Mercado Pago (reconcilia se `approved`, cancela remotamente se `pending`/`in_process`/`authorized`) e marca `EXPIRED` + `cancelled`.
    - `/pix cancelar` e clique `Shift` no `/pix historico` chamam `OrderManager.cancelOrder`, que cancela no Mercado Pago (quando aplicável) e atualiza atomicamente `autopix_orders`, `autopix_pix_data` e `autopix_payments`.
    - `SUBSCRIPTION_TASK` (a cada 60s) reconcilia faturas `PENDING` cujos pedidos estejam `PAID`/`DELIVERING`/`DELIVERED`, move assinaturas vencidas para `PAST_DUE` (com carência de 3 dias) e suspende (`SUSPENDED`) após o vencimento da carência.

---

## 3. Máquina de Estados de Pedido e Pagamento

### Estados de `OrderStatus` (`autopix_orders.status`)

| Estado | Categoria | Transições Permitidas |
| :--- | :--- | :--- |
| `CREATED` | Pré-pagamento ativo | `PENDING`, `PAYMENT_PENDING`, `PAID`, `CANCELLED`, `EXPIRED`, `FAILED` |
| `PENDING` | Pré-pagamento ativo | `PAYMENT_PENDING`, `PAID`, `CANCELLED`, `EXPIRED`, `FAILED` |
| `PAYMENT_PENDING` | Pré-pagamento ativo | `PAID`, `CANCELLED`, `EXPIRED`, `FAILED` |
| `PAID` | Pago | `DELIVERING`, `DELIVERED`, `NEEDS_REVIEW`, `DELIVERY_FAILED`, `REFUNDED` |
| `DELIVERING` | Em entrega | `DELIVERED`, `NEEDS_REVIEW`, `DELIVERY_FAILED`, `REFUNDED` |
| `DELIVERY_FAILED` | Falha recuperável de entrega | `DELIVERING`, `DELIVERED`, `NEEDS_REVIEW`, `REFUNDED` |
| `NEEDS_REVIEW` | Intervenção manual | `DELIVERED`, `REFUNDED` |
| `DELIVERED` | Terminal pago | `REFUNDED` |
| `REFUNDED` | Terminal | Nenhuma (terminal) |
| `CANCELLED` | Terminal não pago | Nenhuma (terminal) |
| `EXPIRED` | Terminal não pago | Nenhuma (terminal) |
| `FAILED` | Terminal não pago | Nenhuma (terminal) |

### Guardas SQL Atômicas
- **Aprovação automática (`approvePayment`)**:
  - `UPDATE autopix_orders ... WHERE id = ? AND pix IS NULL AND (status IS NULL OR UPPER(status) IN ('CREATED', 'PENDING', 'PAYMENT_PENDING'))`
  - `UPDATE autopix_pix_data SET status = 'approved' WHERE payment_id = ? AND LOWER(status) = 'pending'` (exige `1` linha afetada).
- **Aprovação manual (`approveManualOrder`)**: mesma guarda de `autopix_orders` (`pix IS NULL` e estado ativo pré-pagamento).
- **Cancelamento (`cancelOrder`)**: verifica estado pré-pagamento ativo, cancela remotamente no Mercado Pago para cobranças reais em modo automático (pulando `manual_*`, `sub_pay_*`, modo manual e testes headless sem override), e atualiza atomicamente `autopix_orders`, `autopix_pix_data` e `autopix_payments`.
- **Atualização de status (`updateOrderStatus` / `updateOrderStatusIfUnpaid`)**: bloqueia regressões de estados terminais/pagos e impede sobrescrever `CANCELLED`/`EXPIRED`/`FAILED`.

---

## 4. Cliente HTTP Mercado Pago & Receptor Webhook

### Política HTTP (`MercadoPagoAPI` e `MPValidator`)
- **Pré-validação do token**: rejeita token nulo, vazio ou `'SEU TOKEN DO MERCADO PAGO'` antes de abrir socket.
- **Timeouts**: connect `8000ms`, read `10000ms` (em `getPayment`, limitado a `min(8000, max(2000, intervalo*1000 - 500))`).
- **Retry exponencial limitado**: máximo **3 tentativas** (inicial + 2 retries, backoff `400ms`, `1000ms`) exclusivamente para códigos transitórios (`429`, `500`, `502`, `503`, `504`) e `IOException` em `POST /v1/payments` (protegido por `X-Idempotency-Key`), `GET /v1/payments/{id}`, `GET /v1/payments/search` e `PUT /v1/payments/{id}`. Nunca faz retry em `400`, `401`, `403`, `404` ou `422`.
- **URL encoding**: `paymentId` é codificado via `URLEncoder` ao montar URLs.

### Receptor Webhook (`WebhookHttpServer` + `WebhookValidator`)
- **Bind padrão**: `127.0.0.1:8090`, path `/autopix/webhook/mercadopago` (`automatico.webhook.ativado: false`).
- **Limite de payload**: **64 KB (`65536` bytes)** (`HTTP 413` se excedido).
- **Verificação HMAC-SHA256**: manifesto `id:[data.id_lower];request-id:[x-request-id];ts:[ts];`, janela `300s`, comparação em tempo constante via `MessageDigest.isEqual`. Usa exclusivamente `data.id` como ID do recurso de pagamento.
- **Mapeamento de respostas HTTP**:
  - `PROCESSED`, `PERMANENTLY_REJECTED` (ex.: `amount_mismatch`, `currency_mismatch`, `reference_mismatch`, pagamento rejeitado/cancelado), `IGNORED` -> **`HTTP 200`** (eventos permanentes são marcados `PROCESSED` em `autopix_webhook_events` com `last_error` para interromper retentativas infinitas do provedor).
  - `UNAUTHORIZED` -> **`HTTP 401`**
  - `TRANSIENT_FAILURE` (falha temporária de rede/banco) -> **`HTTP 500`** (permite retry idempotente posterior).
- **Desligamento gracioso**: `server.stop(1)`, `pool.shutdown()`, `awaitTermination(3, SECONDS)` com fallback `shutdownNow()`.

---

## 5. Persistência, Dialetos, Migrações V1–V6 e Crash Recovery

### Dialetos e HikariCP 6.3.3 (`OrderManager`)
- **PostgreSQL / Neon**:
  - `sslmode` (`require` padrão), `channelBinding` (`require` padrão), `ApplicationName=BetterAutoPix`, `loginTimeout=15`, `socketTimeout=30`, `tcpKeepAlive=true`, `reWriteBatchedInserts=true`, `keepaliveTime=60000`.
  - Cold-start retry: até **4 tentativas** (backoff `1.5s`, `2.5s`, `4s`), abortado imediatamente em shutdown ou interrupção.
- **MySQL**:
  - `characterEncoding=utf8`, `useSSL`, `allowPublicKeyRetrieval=true`, `connectTimeout=10000`, `socketTimeout=30000`.
- **SQLite**:
  - `maximumPoolSize=1`, `PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA busy_timeout = 5000;`.

### Migrações Versionadas (`DatabaseMigrationRunner`)
- Registradas em `autopix_schema_migrations`:
  - **V1**: tabelas base `autopix_orders` e `autopix_pix_data` (+ ampliação de largura de colunas).
  - **V2**: colunas estendidas em `autopix_orders` (`player_uuid`, `status`, `subtotal`, `discount`, `coupon_code`, `currency`, `expires_at`, `paid_at`, `cancelled_at`, `updated_at`, `idempotency_key`).
  - **V3**: `autopix_order_items`, `autopix_carts`, `autopix_cart_items`.
  - **V4**: `autopix_deliveries` multi-item com recuperação de backup intermediário (`autopix_deliveries_legacy_backup`) para DDL implícito do MySQL.
  - **V5**: `autopix_payments`, `autopix_subscriptions`, `autopix_subscription_invoices`, `autopix_webhook_events`.
  - **V6**: índices de performance e unicidade (`idx_autopix_*`).
- Consultas de metadados usam `conn.getSchema()` para evitar colisões em PostgreSQL multi-schema; falhas SQL executam `rollback()` e abortam a inicialização do plugin.

### Recuperação Pós-Crash (`DeliveryManager.recoverInterruptedDeliveriesNow`)
Executada uma única vez na inicialização (`INITIAL_RECOVERY_DONE`):
- Entregas interrompidas em `STAGE_CLAIMED` (antes de executar comandos) ou entregas `skript` puras em `STAGE_AWAITING_CONFIRMATION` (com `attempts < 5`) retornam para `pending`.
- Entregas interrompidas em `STAGE_EXECUTING_COMMANDS` ou `hybrid` em `STAGE_AWAITING_CONFIRMATION` passam para `needs_review` (disparando `DeliveryNeedsReviewEvent`), evitando re-execução duplicada de recompensas.

---

## 6. Modelo de Thread-Safety e Ciclo de Vida de Shutdown

### Separação Estrita de Threads (Paper & Folia)
- **Global Region / Main Thread**: responsável por `Bukkit.dispatchCommand(Bukkit.getConsoleSender(), ...)`, disparo de eventos globais (`AutoPixEventDispatcher`), ciclo de vida (`plugin.setEnabled(false)`) e mensagens de console via `FoliaScheduler.runGlobal(...)`.
- **Entity Region Thread (`EntityScheduler`)**: responsável por operações por jogador — abertura/atualização de inventários (`InventoryManager`), entrega/remoção do mapa QR (`deliverPaymentMapSafely`, `removeUnpaidMaps`, `ImageCreator.generateMap`), sons (`SoundManager`), títulos, actionbars e mensagens (`MSG`) via `FoliaScheduler.runForEntity(...)`.
- **Bloqueio de I/O em Tick Threads**: `OrderManager.getConnection()` valida `!isOnMainThread()` (via `FoliaScheduler.isServerTickThread()`, cobrindo a main thread do Paper, a global tick thread do Folia e region tick threads do Folia) e lança `IllegalStateException` se JDBC bloqueante for chamado em qualquer tick thread.
- **Async Workers / HTTP**: agendados via `FoliaScheduler.runAsync*` (`AsyncScheduler`), executando JDBC, chamadas ao Mercado Pago, geração de imagem QR (`BufferedImage`) e envio do Discord Webhook.
- **Locks granulares**:
  - `CartManager.saveToDatabase`: lock por `UUID` do jogador (`SAVE_LOCKS`).
  - `AutoPixAPI.WEBHOOK_PAYMENT_LOCKS`: lock por `paymentId` com despejo automático quando acima de `4096` entradas sem uso.
  - `OrderManager.CREATING_ORDER_PLAYERS`: lock por jogador durante criação de pedido.

### Ciclo de `onDisable()` (`AutoPix.java`)
1. Define `OrderManager.setShuttingDown(true)` e `OrderManager.setDatabaseReady(false)`.
2. Encerra `WebhookHttpServer.stop()` (drain gracioso).
3. Cancela tasks nomeadas (`VALIDATE_TASK`, `MAPS_TASK`, `HOLOGRAM_TASK`, `SUBSCRIPTION_TASK`).
4. Limpa cache de carrinhos em memória (`CartManager.clearAll()`).
5. Cancela todas as tarefas restantes agendadas pelo plugin (`FoliaScheduler.cancelAll(this)` — `AsyncScheduler` + `GlobalRegionScheduler`).
6. Fecha o pool HikariCP (`OrderManager.shutdown()`).

---

## 7. Checklist Manual de QA / Homologação (Ambiente Real)

As verificações abaixo dependem de servidor Paper ativo, cliente Minecraft ou infraestrutura externa (provedor/banco real) e complementam a suíte automatizada JUnit 5:

1. **Boot em Produção**:
   - Subir o JAR em **Paper 1.21.4** e **Paper 26.3** (Java 21 e Java 25) confirmando inicialização limpa sem warnings de SLF4J, `checker-qual` ou `api-version`.
   - Confirmar que `/pix reload` recarrega `config.yml`, `catalog.yml`, `mensagens.yml`, sons e menus sem erro e sem duplicar tasks.
2. **Fluxos de Loja, Carrinho, Cupom e Histórico**:
   - `/comprarpix`: testar clique esquerdo (adiciona ao carrinho), clique direito (abre `menu.confirmar`), aplicação de cupom no chat (e `cancelar`), e tentativa de arrastar itens (`InventoryDragEvent` bloqueado).
   - `/pix carrinho`: testar `+1`, `-1`, `Shift + direito`, cupom no chat, limpar carrinho e checkout consolidado.
   - `/pix historico`: confirmar atualização em tempo real enquanto aberto, clique esquerdo em pedido pendente (`CLOCK`) restaurando o mapa QR Code, e `Shift + clique` cancelando apenas o pedido daquele slot.
3. **Mapa QR Code e Inventário Cheio**:
   - Conferir renderização legível do QR Code 128×128 no mapa in-game e proteção contra drop/morte/interação.
   - Testar compra com a mão ocupada e inventário com slot livre (deve entregar sem erro) vs inventário 100% cheio (não deve sobrescrever nenhum item e deve enviar `mao-vazia`).
4. **9 Gatilhos de Som**:
   - Validar reprodução in-game de `abrir-menu`, `selecionar-produto`, `confirmar-compra`, `gerar-qrcode`, `pagamento-aprovado`, `pagamento-rejeitado`, `pagamento-cancelado`, `erro-conexao` e `pedido-expirado`.
5. **Bancos de Dados Reais e Crash Recovery**:
   - Testar conexão e restart com **SQLite** (verificar arquivos `-wal`/`-shm`), **MySQL** e **PostgreSQL / Neon** (incluindo reconexão após suspensão/cold-start do endpoint Neon).
6. **Mercado Pago Sandbox / Produção & Webhook**:
   - Testar criação de cobrança PIX real, aprovação por polling (`automatico.ativado: true`), aprovação via webhook atrás de Nginx/Cloudflare Tunnel com `x-signature` válida, cancelamento via `/pix cancelar` e validação manual (`/pix validar <E2E>` com `automatico.ativado: false`).
7. **Integrações Opcionais**:
   - Confirmar placeholders `%autopix_*%` em **PlaceholderAPI** (`/papi parse`), consumo de `PaymentApprovedEvent` / `OrderCreatedEvent` em **Skript + `skript-reflect`**, e entrega de embed no **Discord Webhook**.
