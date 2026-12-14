# BetterAutoPix

**BetterAutoPix** é uma continuação independente mantida pela **NeoLabs** ([`GabiFurBR/autopix`](https://github.com/GabiFurBR/autopix)), baseada no projeto original [AutoPix](https://github.com/warleysr/autopix) criado por **WarleySR**.

Ele preserva o fluxo clássico de pagamentos via PIX e Mercado Pago do AutoPix original enquanto adiciona arquitetura financeira estrita em `BigDecimal`, máquina de estados atômica, suporte a **PostgreSQL (Neon)**, **MySQL** e **SQLite (WAL)** com HikariCP, receptor opcional de webhooks HMAC-SHA256, carrinho multi-item, catálogo (`catalog.yml`), assinaturas por ciclo, outbox de entrega resiliente a quedas, menus modernizados, 9 gatilhos de som via `Registry.SOUNDS`, placeholders em cache assíncrono, eventos Bukkit para Skript e notificações nativas no Discord.

---

## Sumário

- [Matriz de Compatibilidade](#matriz-de-compatibilidade)
- [Instalação e Build](#instalação-e-build)
- [Configuração Segura](#configuração-segura)
  - [Mercado Pago (Automático, Webhook e Manual)](#mercado-pago-automático-webhook-e-manual)
  - [Bancos de Dados (SQLite, MySQL e PostgreSQL / Neon)](#bancos-de-dados-sqlite-mysql-e-postgresql--neon)
  - [Catálogo (`catalog.yml`), Doação Customizada e Cupons](#catálogo-catalogyml-doação-customizada-e-cupons)
  - [Menus, Carrinho, Histórico e Mapa QR Code](#menus-carrinho-histórico-e-mapa-qr-code)
  - [Sons (`sons.*`)](#sons-sons)
  - [Discord Webhook (`discord.webhook`)](#discord-webhook-discordwebhook)
- [Comandos e Permissões](#comandos-e-permissões)
- [Placeholders (PlaceholderAPI)](#placeholders-placeholderapi)
- [API Pública, Eventos Bukkit e Skript](#api-pública-eventos-bukkit-e-skript)
- [Segurança e Boas Práticas](#segurança-e-boas-práticas)
- [Documentação Técnica](#documentação-técnica)
- [Créditos e Licença](#créditos-e-licença)

---

## Matriz de Compatibilidade

| Componente | Requisito / Alvo Real | Observações |
| :--- | :--- | :--- |
| **Bytecode de Compilação** | Java 21 (`--release 21`) | Compilado contra `io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT` (`api-version: '1.21'`). |
| **JVM em Runtime** | **Java 21 – Java 25+** | Testado com Java 21 e Java 25 (com `--release 21`). |
| **Servidores Suportados** | **Paper / Purpur / Folia 1.21.4 – 26.3** | `folia-supported: true`; utiliza `FoliaScheduler` (`AsyncScheduler`, `GlobalRegionScheduler`, `EntityScheduler`), `Registry.SOUNDS`, `PlayerProfile`/`PlayerTextures`, Kyori Adventure e `PersistentDataContainer`. |
| **Servidores NÃO Suportados** | **Paper / Spigot 1.20.x e anteriores** | **Explicitamente incompatível**: `api-version: '1.21'` e uso de `Registry.SOUNDS` impedem o carregamento em versões 1.20.x ou anteriores. |
| **Dependências Opcionais** | `PlaceholderAPI`, `Skript`, `skript-reflect`, `skript-gui`, `DiscordSRV` | Declaradas em `softdepend` no `plugin.yml`; nenhuma é obrigatória em tempo de compilação ou execução. |

---

## Instalação e Build

### Requisitos para Compilar
- **JDK 21+** (recomendado Temurin 21 ou 25)
- **Apache Maven 3.9+**

### Compilando o JAR
Execute na raiz do repositório:

```bash
mvn --batch-mode clean package
```

Para executar compilação, suíte JUnit 5 e verificação completa:

```bash
mvn --batch-mode clean verify
```

O artefato final (com dependências sombreadas e relocadas em `io.github.gabifurbr.betterautopix.libs.*`) é gerado em:

```text
target/betterautopix-1.0.jar
```

Copie o JAR para a pasta `plugins/` do servidor Paper/Purpur/Folia (1.21.4+), inicie o servidor para gerar os arquivos padrão (`config.yml`, `catalog.yml`, `mensagens.yml`) e configure suas credenciais antes de colocar em produção.

---

## Configuração Segura

> **Nunca** publique arquivos `config.yml` reais com `token-mp`, `pix.chave`, `database.pass`, `automatico.webhook.secret` ou `discord.webhook.url` em repositórios, prints ou logs públicos.

### Mercado Pago (Automático, Webhook e Manual)

#### 1. Modo Automático com Polling (Padrão)
```yaml
token-mp: 'SEU_TOKEN_AQUI'

automatico:
  ativado: true
  intervalo: 10 # mínimo aplicado internamente: 5 segundos
  notificacoes: '' # URL HTTPS pública opcional enviada no campo notification_url
```
- O plugin rejeita tokens vazios ou o placeholder `'SEU TOKEN DO MERCADO PAGO'` antes de abrir conexões HTTP.
- Requisições ao Mercado Pago usam timeouts limitados e **retry exponencial limitado** (até 3 tentativas) apenas para erros transitórios (`429`, `500`, `502`, `503`, `504` e falhas de rede `IOException`).
- A reconciliação valida moeda `BRL`, `external_reference` compatível e igualdade exata em `BigDecimal` com escala de 2 casas decimais.

#### 2. Receptor Local de Webhook (Opcional, atrás de Reverse Proxy HTTPS)
```yaml
automatico:
  webhook:
    ativado: false
    bind: '127.0.0.1'
    porta: 8090
    path: '/autopix/webhook/mercadopago'
    secret: 'SEU_SEGREDO_WEBHOOK'
```
- Fica desabilitado por padrão (`ativado: false`) e escuta apenas em loopback (`127.0.0.1`) para ser exposto exclusivamente atrás de um reverse proxy TLS (Nginx, Caddy ou Cloudflare Tunnel).
- Valida assinatura HMAC-SHA256 oficial do Mercado Pago (`x-signature` com tolerância de skew de 300s e comparação em tempo constante via `MessageDigest.isEqual`).
- Limite de payload de **64 KB (`65536` bytes)** — requisições maiores recebem `HTTP 413`.
- O webhook atua apenas como gatilho autenticado: a confirmação real sempre consulta `GET /v1/payments/{id}` diretamente no Mercado Pago usando `data.id`.

#### 3. Modo Manual (`/pix validar <Codigo>`)
Quando `automatico.ativado: false`:
```yaml
pix:
  chave: 'SUA_CHAVE_PIX'
  nome: 'Nome Recebedor'
  debug: false
  mapa: true
```
- Gera payload BRCode estático (CRC16-CCITT UTF-8) com valor exato em `BigDecimal`.
- O jogador realiza o pagamento e executa `/pix validar <E2E>` (código de 32 caracteres alfanuméricos começando com `E`, ex.: `E00416968202301162037NF2oRtQ73bY`).
- O `MPValidator` consulta `/v1/payments/search` (paginado até 10.000 registros), verifica `status == approved`, `currency_id == BRL`, E2E e valor exato em `BigDecimal`.
- Se `/pix validar` for executado com `automatico.ativado: true`, o jogador recebe a mensagem `validar-modo-automatico`.

---

### Bancos de Dados (SQLite, MySQL e PostgreSQL / Neon)

Todos os bancos utilizam **HikariCP 6.3.3** e migrações versionadas idempotentes **V1–V6** (`autopix_schema_migrations`).

#### SQLite (Local, zero configuração externa)
```yaml
database:
  type: sqlite
```
- Cria `plugins/BetterAutoPix/autopix.db` com `maximumPoolSize=1`, `PRAGMA journal_mode=WAL;`, `PRAGMA foreign_keys=ON;` e `PRAGMA busy_timeout = 5000;`.

#### MySQL
```yaml
database:
  type: mysql
  host: 'localhost'
  port: 3306
  db: 'autopix'
  user: 'autopix_user'
  pass: 'TROQUE_ESTA_SENHA'
  use-ssl: false
```
- Configura `characterEncoding=utf8`, `allowPublicKeyRetrieval=true`, `connectTimeout=10000`, `socketTimeout=30000`.

#### PostgreSQL / Neon
```yaml
database:
  type: postgresql
  host: 'ep-example-pooler.region.aws.neon.tech'
  port: 5432
  db: 'autopix'
  user: 'autopix_owner'
  pass: 'TROQUE_ESTA_SENHA'
  sslmode: require
  channel-binding: require
  use-ssl: false
  pool:
    maximum-size: 3
    minimum-idle: 0
    connection-timeout: 10000
    idle-timeout: 60000
    max-lifetime: 300000
```
- Para **Neon**, utilize o host `-pooler` fornecido pelo painel.
- Suporta `sslmode` (`disable`, `allow`, `prefer`, `require`, `verify-ca`, `verify-full`) e `channel-binding` (`require`, `prefer`, `disable`).
- Aplica `loginTimeout=15`, `socketTimeout=30`, `tcpKeepAlive=true`, `reWriteBatchedInserts=true`, `keepaliveTime=60000` e **4 tentativas automáticas com backoff** (1,5s, 2,5s, 4s) para cold-starts do Neon.

---

### Catálogo (`catalog.yml`), Doação Customizada e Cupons

#### `catalog.yml`
O arquivo `catalog.yml` define categorias, produtos, ofertas (`ONE_TIME` / `SUBSCRIPTION`), entrega (`autopix`, `skript`, `hybrid`) e doação customizada. Por padrão, nenhum produto ou recompensa específica de servidor vem embutido (`categories: {}`, `products: {}`), mantendo compatibilidade com menus legados configurados em `config.yml` (`menu.<nome>.produtos.*`).

#### Doação Customizada
Vem **desabilitada por padrão** em `catalog.yml`:
```yaml
catalog:
  version: 1
  custom_donation:
    enabled: false
    minimum: 1.00
    maximum: 1000.00
    allow_decimal: true
    reward: null
```

#### Cupons (`config.yml`)
```yaml
cupons:
  desconto15:
    porcentagem: 15
    validade: 31/12/2099
    itens:
    - produto_exemplo
```
- Valida porcentagem (`1–99`), data de validade (`dd/MM/yyyy`) e lista `itens` compatível com o produto ou todos os itens do carrinho.
- Descontos são calculados em `BigDecimal` com `RoundingMode.HALF_UP` e piso mínimo de `R$ 0,01` quando o subtotal for `>= R$ 0,01`.

---

### Menus, Carrinho, Histórico e Mapa QR Code

- **Menu da Loja (`/comprarpix` ou `/pix menu`)**:
  - **Clique esquerdo** em um produto: adiciona 1 unidade ao carrinho (`/pix carrinho`).
  - **Clique direito** em um produto: abre diretamente o menu de confirmação (`menu.confirmar`), com resumo do item, aplicação de cupom via chat e botão de confirmação.
  - Inclui botão automático de **Carrinho** (`CHEST`) e botão configurável de **Histórico** (`menu.<nome>.historico`) por menu.
- **Menu do Carrinho (`/pix carrinho`)**:
  - Clique esquerdo (`+1`), clique direito (`-1`), `Shift + direito` (remover linha), aplicar cupom no chat (slot 47), limpar carrinho (slot 49), resumo (slot 50) e finalizar tudo em um único PIX (slot 53).
- **Menu de Histórico (`/pix historico`)**:
  - Exibe os pedidos recentes do jogador e atualiza automaticamente enquanto aberto.
  - Em pedidos pendentes (`CLOCK`): **clique esquerdo** restaura o mapa QR Code daquele pedido específico; **`Shift + clique`** cancela aquele pedido específico (incluindo cancelamento no Mercado Pago quando aplicável).
- **Segurança de Inventário & Mapa QR**:
  - Bloqueia arraste (`InventoryDragEvent`) em todos os menus do plugin (`AutoPixInventoryHolder`).
  - Marca mapas de pagamento com `PersistentDataContainer` (`payment_map`) além do título configurado.
  - `deliverPaymentMapSafely` nunca sobrescreve itens existentes na mão ou inventário do jogador; caso o inventário esteja totalmente cheio, envia `mao-vazia` (o mapa pode ser recuperado depois pelo `/pix historico`).
  - Impede drop, uso em interações e perda em morte (`PlayerDeathEvent`).

---

### Sons (`sons.*`)

O BetterAutoPix possui **9 gatilhos independentes de som** configuráveis em `config.yml`, resolvidos via Paper `Registry.SOUNDS` e reproduzidos exclusivamente na thread principal:

| Chave em `sons.*` | Gatilho |
| :--- | :--- |
| `abrir-menu` | Abertura da loja, carrinho, histórico ou livro `/pix info` |
| `selecionar-produto` | Seleção de produto, abertura de confirmação ou botão de cupom |
| `confirmar-compra` | Confirmação de pedido ou aplicação válida de cupom |
| `gerar-qrcode` | Entrega ou restauração do mapa QR Code |
| `pagamento-aprovado` | Confirmação de pagamento aprovado |
| `pagamento-rejeitado` | Pagamento/cupom/E2E rejeitado ou inválido |
| `pagamento-cancelado` | Cancelamento de pedido ou limpeza de carrinho |
| `erro-conexao` | Falha de comunicação com Mercado Pago/banco ou erro no checkout |
| `pedido-expirado` | Expiração de pedido pendente por timeout |

Sons desativados, ausentes ou com nome inválido são ignorados de forma segura sem interromper o fluxo de compra.

---

### Discord Webhook (`discord.webhook`)

```yaml
discord:
  webhook:
    ativado: false
    url: ''
    username: 'BetterAutoPix'
    cor: 3066993
    titulo: 'Pagamento PIX Aprovado!'
    descricao: 'O jogador **{player}** adquiriu **{produto}** por **R$ {valor}** (Pedido `#{pedido}`).'
```
- Envia notificações assíncronas nativas (sem exigir DiscordSRV ou DiSky).
- Exige URL `https://` e aplica redação automática de URLs de webhook e tokens antes de registrar qualquer erro de rede no log.

---

## Comandos e Permissões

### Comandos (`plugin.yml`)

| Comando | Aliases | Uso | Permissão |
| :--- | :--- | :--- | :--- |
| `/autopixmenu [menu]` | `/comprarpix` | Abre o menu da loja (`principal` por padrão) | `autopix.use` |
| `/autopix info` | `/ap info`, `/pix info` | Abre o livro com instruções de pagamento PIX | `autopix.use` |
| `/autopix menu` (ou `loja`) | `/ap menu`, `/pix menu` | Abre o menu principal da loja | `autopix.use` |
| `/autopix carrinho` (ou `cart`) | `/ap carrinho`, `/pix carrinho` | Abre o menu do carrinho | `autopix.use` |
| `/autopix historico` (ou `history`, `pedidos`) | `/ap historico`, `/pix historico` | Abre o menu visual de histórico em tempo real | `autopix.use` |
| `/autopix lista` | `/ap lista`, `/pix lista` | Lista seus últimos pedidos PIX no chat | `autopix.use` |
| `/autopix lista <jogador>` | `/ap lista <jogador>`, `/pix lista <jogador>` | Consulta pedidos PIX de outro jogador (com tab-complete) | `autopix.admin` |
| `/autopix validar <codigo>` | `/ap validar <codigo>`, `/pix validar <codigo>` | Valida manualmente um E2E PIX (32 chars iniciando em `E`, apenas no modo manual) | `autopix.use` |
| `/autopix cancelar` | `/ap cancelar`, `/pix cancelar` | Cancela o último pedido pendente do jogador | `autopix.use` |
| `/autopix top` | `/ap top`, `/pix top` | Exibe o ranking dos maiores compradores no chat | `autopix.use` |
| `/autopix reload` | `/ap reload`, `/pix reload` | Recarrega configurações, catálogo, sons, menus e conexão | `autopix.admin` |

### Permissões

| Permissão | Descrição | Padrão |
| :--- | :--- | :--- |
| `autopix.use` | Permite usar a loja, carrinho, histórico, info, validação manual, cancelamento próprio e ranking | `true` |
| `autopix.admin` | Permite consultar pedidos de terceiros (`/pix lista <jogador>`) e executar `/pix reload` | `op` |

---

## Placeholders (PlaceholderAPI)

Identificador registrado: `autopix`. Todos os placeholders são servidos por cache em memória atualizado assincronamente (`HOLOGRAM_TASK` e após eventos de pagamento/cancelamento/expiração), **sem nunca executar SQL na thread principal**.

| Placeholder (PT) | Alias (EN) | Descrição / Exemplo |
| :--- | :--- | :--- |
| `%autopix_total_arrecadado%` | `%autopix_total_revenue%` | Total arrecadado aprovado (`150,00`) |
| `%autopix_total_arrecadado_formatado%` | `%autopix_total_revenue_formatted%` | Total arrecadado formatado (`R$ 150,00`) |
| `%autopix_pagamentos_aprovados%` | `%autopix_approved_count%` | Quantidade total de pagamentos aprovados |
| `%autopix_pedidos_pendentes%` | `%autopix_pending_count%` | Quantidade atual de pedidos pendentes |
| `%autopix_jogador_gasto%` | `%autopix_player_spent%` | Total gasto aprovado pelo jogador (`45,00`) |
| `%autopix_jogador_gasto_formatado%` | `%autopix_player_spent_formatted%` | Total gasto formatado (`R$ 45,00`) |
| `%autopix_jogador_compras%` | `%autopix_player_orders%` | Quantidade de compras aprovadas do jogador |
| `%autopix_top_<pos>%` | — | Linha formatada usando `corpo-top` do `mensagens.yml` |
| `%autopix_top_<pos>_nome%` | `%autopix_top_name_<pos>%` | Nome do doador na posição `<pos>` (`---` se vazio) |
| `%autopix_top_<pos>_valor%` | `%autopix_top_value_<pos>%` | Valor total na posição `<pos>` (`0,00` se vazio) |
| `%autopix_top_<pos>_valor_formatado%` | `%autopix_top_value_formatted_<pos>%` | Valor formatado na posição `<pos>` (`R$ 0,00` se vazio) |
| `%autopix_top_<pos>_compras%` | `%autopix_top_orders_<pos>%` | Quantidade de compras na posição `<pos>` (`0` se vazio) |

---

## API Pública, Eventos Bukkit e Skript

Para manter **100% de retrocompatibilidade** com scripts `skript-reflect` e plugins de terceiros existentes, toda a API pública permanece sob o pacote:

```text
io.github.warleysr.autopix.api.AutoPixAPI
io.github.warleysr.autopix.events.*
```

### Eventos Bukkit (`io.github.warleysr.autopix.events`)
Todos os eventos são síncronos (`super(false)`) e despachados exclusivamente na thread principal do servidor:

- **Pedidos**: `OrderCreatedEvent`, `OrderCancelledEvent`, `OrderExpiredEvent`
- **Pagamentos**: `PaymentApprovedEvent`, `PaymentRejectedEvent`, `PaymentCancelledEvent`, `PaymentExpiredEvent`, `PaymentFailedEvent`, `PaymentRefundedEvent`
- **Carrinho e Checkout**: `CartUpdatedEvent`, `CheckoutFailedEvent`
- **Entregas (Outbox)**: `DeliveryStartedEvent`, `DeliveryCompletedEvent`, `DeliveryFailedEvent`, `DeliveryNeedsReviewEvent`
- **Assinaturas**: `SubscriptionCreatedEvent`, `SubscriptionRenewedEvent`, `SubscriptionPaymentFailedEvent`, `SubscriptionCancelledEvent`, `SubscriptionSuspendedEvent`

Consulte os guias detalhados:
- [`docs/SKRIPT-CART-API.md`](docs/SKRIPT-CART-API.md) — API do carrinho, `AutoPixAPI` assíncrona/legada e consumo em Skript/`skript-reflect`.
- [`docs/INTEGRATION-ROADMAP.md`](docs/INTEGRATION-ROADMAP.md) — Guia de integração com Skript, PlaceholderAPI, Discord e recompensas.

---

## Segurança e Boas Práticas

1. **Segredos fora do Git**: nunca versione `config.yml` preenchido com `token-mp`, `pix.chave`, `database.pass`, `automatico.webhook.secret` ou `discord.webhook.url`.
2. **Webhook protegido**: mantenha `automatico.webhook.bind: '127.0.0.1'` e use um reverse proxy com HTTPS válido (Nginx / Cloudflare Tunnel). Nunca deixe `automatico.webhook.secret` vazio em produção.
3. **Rotação de tokens**: se suspeitar de exposição de credenciais do Mercado Pago, Neon ou Discord, revogue e gere novas chaves imediatamente nos respectivos painéis.
4. **Backup antes de migrações**: antes de atualizar o plugin em bancos existentes (SQLite `autopix.db`, MySQL ou PostgreSQL), faça backup do banco antes da primeira inicialização para proteger os dados durante migrações automáticas (V1–V6).
5. **Redação automática de logs**: mensagens de erro de banco, Mercado Pago e Discord passam por sanitização para evitar exposição de `Bearer ...`, `APP_USR-...`, `npg_...`, URLs JDBC com senha e URLs de webhook do Discord.

---

## Documentação Técnica

- [`docs/TECHNICAL-ARCHITECTURE.md`](docs/TECHNICAL-ARCHITECTURE.md) — Mapa de pacotes, fluxo completo de 10 etapas, máquina de estados de pedidos/pagamentos, protocolo Mercado Pago/webhook, persistência/dialetos/migrações V1–V6, modelo de thread-safety e checklist manual de homologação.
- [`docs/SKRIPT-CART-API.md`](docs/SKRIPT-CART-API.md) — API pública (`AutoPixAPI`), carrinho nativo e integração Skript.
- [`docs/INTEGRATION-ROADMAP.md`](docs/INTEGRATION-ROADMAP.md) — Integrações suportadas (Skript, PlaceholderAPI, Discord, plugins de recompensa).
- [`CHANGELOG.md`](CHANGELOG.md) — Histórico de alterações da versão `1.0`.

---

## Créditos e Licença

- **Autor original**: **WarleySR** (`Copyright (c) 2023 Warley`) — projeto upstream [`warleysr/autopix`](https://github.com/warleysr/autopix).
- **Mantenedor atual**: **NeoLabs** — continuação independente **BetterAutoPix** ([`GabiFurBR/autopix`](https://github.com/GabiFurBR/autopix)).
- **QRCodeMap**: atribuição preservada a [`@rapust/QRCodeMap`](https://github.com/rapust/QRCodeMap) referenciada pelo projeto original.
- **ZXing**: encoder de QR Code embarcado (`src/com/google/zxing/**`), distribuído sob **Apache License 2.0**.
- **Bibliotecas de suporte**: HikariCP, PostgreSQL JDBC Driver, MySQL Connector/J, SQLite JDBC (Xerial), json-simple e PlaceholderAPI (opcional em runtime).

Distribuído sob a **MIT License**. Consulte o arquivo [LICENSE](LICENSE).
