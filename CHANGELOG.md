# Changelog

## 1.0

### Independência e Identidade BetterAutoPix (NeoLabs)
- Definida a identidade independente **BetterAutoPix** mantida pela **NeoLabs** (`io.github.gabifurbr:betterautopix`, `GabiFurBR/autopix`), preservando a autoria original de **WarleySR**, licença **MIT** (`LICENSE` preservado na raiz do JAR), atribuição a `@rapust/QRCodeMap` e cabeçalhos **Apache License 2.0** do ZXing embarcado.
- Atualizado o branding nos fallbacks internos (`MSG`, `DiscordNotifier`, `AutoPixExpansion`, `OrderManager`, `PixGenerator`, `InventoryListener`, `AutoPixAPI`), `config.yml` e `mensagens.yml`, mantendo o pacote público `io.github.warleysr.autopix.*`, o identificador `autopix` do PlaceholderAPI, comandos e prefixo de tabelas `autopix_*` para total retrocompatibilidade.

### Integridade Financeira e Máquina de Estados
- Padronizada toda a aritmética monetária interna em `BigDecimal` com escala `2` e `RoundingMode.HALF_UP` (valores unitários, subtotais, descontos com piso mínimo de `R$ 0,01`, totais, doações customizadas, rankings e conciliação em centavos), mantendo getters legados (`float`/`double`) delegando aos novos campos/acessores `*Decimal()`.
- Adicionadas guardas SQL atômicas nas transições de estado de pedidos (`approvePayment`, `approveManualOrder`, `updateOrderStatus`, `updateOrderStatusIfUnpaid`, `cancelOrder`) impedindo regressões ou sobrescrita de estados terminais (`PAID`, `DELIVERED`, `CANCELLED`, `EXPIRED`, `FAILED`, `REFUNDED`).
- Corrigido `/pix cancelar` e `OrderManager.cancelOrder` para cancelar atomicamente `autopix_orders`, `autopix_pix_data` e `autopix_payments` — além de cancelar a cobrança remota no Mercado Pago quando aplicável (reconciliando caso já tenha sido aprovada).
- Unificada a persistência completa (`OrderItem` snapshot, `playerUuid`, `expiresAt`, `subtotal`, `discount`, `coupon_code`, `idempotencyKey` e registro em `autopix_payments`) entre `AutoPixAPI.createOrder`, `AutoPixAPI.checkout` e confirmação direta no menu GUI.
- Corrigida `processOrderExpirations` com cutoffs `Timestamp` neutros por dialeto para expirar pedidos vencidos de jogadores **online e offline**, checando o Mercado Pago antes de expirar e mantendo a atualização de actionbars/menus de pedidos ativos online.
- Corrigida `DeliveryManager.processPendingDeliveries` na reconexão do jogador para processar diretamente os itens pendentes do outbox sem re-disparar `PaymentApprovedEvent` ou notificações duplicadas do Discord, e alinhado `updateOrderStatusIfAllItemsDelivered` para aceitar pedidos em `PAID` ou `DELIVERING`.
- Filtradas ordens `REFUNDED` e `CANCELLED` nas consultas de receita e `getTopDonors`, e adicionada ordenação decrescente em `getPaymentByOrderId`.
- Adicionada limpeza/cancelamento automático de pedido e cobrança órfã em `SubscriptionManager.createSubscription` se a inserção de assinatura/fatura falhar, além de incluir `'DELIVERING'` em `reconcilePaidPendingSubscriptionInvoices`.

### Banco de Dados, HikariCP e Migrações
- Adicionado suporte completo a **PostgreSQL / Neon** (`sslmode`, `channelBinding`, `loginTimeout=15`, `socketTimeout=30`, `tcpKeepAlive=true`, `reWriteBatchedInserts=true`, `keepaliveTime=60000`, retry de cold-start com 4 tentativas e backoff), **MySQL** e **SQLite** (com `PRAGMA journal_mode=WAL;`, `PRAGMA foreign_keys=ON;` e `PRAGMA busy_timeout = 5000;`).
- Migrações versionadas idempotentes **V1–V6** (`DatabaseMigrationRunner`) com recuperação de backup intermediário na V4 (`autopix_deliveries_legacy_backup`) e detecção de metadados sensível a schema (`conn.getSchema()`).

### Mercado Pago, Webhook e Segurança
- Pré-validação de `token-mp` (rejeita token vazio ou placeholder `'SEU TOKEN DO MERCADO PAGO'`) antes de qualquer chamada HTTP no `MercadoPagoAPI` e `MPValidator`.
- Adicionado **retry exponencial limitado** (até 3 tentativas para `429`, `500`, `502`, `503`, `504` e `IOException`), URL-encoding de `paymentId`, e `CancellationProvider` para testes automatizados.
- Corrigido `MPValidator` para reutilizar retry/token check, suportar pedidos manuais sem `pix_data` ou com prefixo `manual_`, e buscar pedidos por UUID/nome case-insensitive sem limite de 10 linhas.
- Endurecido `WebhookHttpServer`: limite máximo de corpo de **64 KB (`HTTP 413`)**, encerramento gracioso do executor, retorno `HTTP 200` para rejeições permanentes (`amount_mismatch`, `currency_mismatch`, `reference_mismatch`, pagamentos recusados/cancelados) via `processWebhookNotificationDetailed` / `reconcilePaymentDetailed`, `HTTP 401` para assinatura inválida e `HTTP 500` apenas para falhas transitórias, além de limpeza limitada de `WEBHOOK_PAYMENT_LOCKS`.
- Documentada a seção `automatico.webhook.*` em `config.yml` e aplicada redação de segredos (`Bearer`, `APP_USR-`, `npg_`, URLs JDBC com senha e URLs do Discord Webhook) nos logs de erro.

### Thread Safety, Menus, QR Code, Sons e Comandos
- Adicionado suporte nativo ao **Folia** (`folia-supported: true` no `plugin.yml`) com fachada unificada `FoliaScheduler` (`AsyncScheduler`, `GlobalRegionScheduler` e `EntityScheduler`), eliminando chamadas ao legado `Bukkit.getScheduler()` e garantindo segurança por região em operações de inventário, mapa QR, sons, mensagens, comandos de console e eventos.
- Corrigido `AutoPix.onDisable()` para encerrar webhook, cancelar todas as tarefas agendadas do plugin (`FoliaScheduler.cancelAll(this)`), limpar carrinhos e fechar o pool HikariCP em ordem segura; `HOLOGRAM_TASK` agora valida `isDatabaseReady()`.
- `CartManager.saveToDatabase` agora sincroniza por lock por UUID em vez de lock estático global; `DeliveryManager.defaultMainThreadExecutor` descarta tarefas quando o plugin já foi desabilitado.
- Restaurado o acesso ao menu de confirmação (`menu.confirmar`) com **clique direito** na loja (mantendo **clique esquerdo** para o carrinho), com sessão por jogador para aplicação de cupom no chat e unificação da entrega segura de mapa QR sem bloqueio prematuro pela mão ocupada.
- Bloqueado `InventoryDragEvent` em todos os inventários do plugin, corrigido mapeamento de botão de histórico por menu, corrigido clique no histórico para usar o `orderId` exato do slot clicado, e adicionada tag `PersistentDataContainer` (`payment_map`) aos mapas QR junto com `getItemInMainHand()`.
- Implementados 9 gatilhos independentes de som (`sons.*`) via `Registry.SOUNDS`, verificação de permissão `autopix.use` em todos os subcomandos de jogador, aviso `validar-modo-automatico`, validação estrita de E2E (`^[Ee][A-Za-z0-9]{31}$`) e proteção contra servidor nulo em `getPlayer()` nos eventos.

### Compatibilidade Java 21 / Paper 1.21.4+, Empacotamento e Testes
- Alvo de compilação ajustado para **Java 21** (`<maven.compiler.release>21</maven.compiler.release>`) e **Paper API `1.21.4-R0.1-SNAPSHOT`** (`api-version: '1.21'`, `folia-supported: true`), compatível em runtime com Java 21–25+ e Paper/Purpur/Folia 1.21.4–26.3 (excluindo 1.20.x e anteriores).
- Corrigido empacotamento `maven-shade-plugin`: exclusão de `org/slf4j/**` e `org/checkerframework/**`, relocation de `com.zaxxer.hikari` e `org.json.simple` para `io.github.gabifurbr.betterautopix.libs.*`, e filtro por artefato para evitar sobrescrever o `LICENSE` MIT do projeto.
- Corrigido e expandido o conjunto de testes automatizados JUnit 5 (`AutoPixAuditTest` e testes complementares).
