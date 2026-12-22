# Pix Payment Gateway

[![CI](https://github.com/Crubellati/pix-payment-gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Crubellati/pix-payment-gateway/actions/workflows/ci.yml)
[![Docker Image](https://github.com/Crubellati/pix-payment-gateway/actions/workflows/docker-publish.yml/badge.svg)](https://github.com/Crubellati/pix-payment-gateway/actions/workflows/docker-publish.yml)
![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.5-6DB33F)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-316192)
![Redis](https://img.shields.io/badge/Redis-7-DC382D)
![RabbitMQ](https://img.shields.io/badge/RabbitMQ-3.13-FF6600)
![Docker](https://img.shields.io/badge/Docker%20Compose-ready-2496ED)
![License](https://img.shields.io/badge/license-MIT-green)

Motor de transações Pix com **processamento assíncrono de webhooks**, **idempotência em duas camadas**, **transactional outbox**, **retentativas com backoff exponencial**, **Dead Letter Queue**, **Circuit Breaker**, **assinatura HMAC**, **JWT**, **API keys com escopos e expiração**, **rate limiting distribuído** e **dashboard em tempo real via SSE**.

> Projeto de portfólio focado em arquitetura, resiliência, concorrência e segurança — longe de um CRUD básico.

> **EN summary:** A production-grade Pix payment gateway portfolio project built with Java 21, Spring Boot 3, PostgreSQL, Redis and RabbitMQ. It showcases idempotency (Redis + database), optimistic locking, transactional outbox (`FOR UPDATE SKIP LOCKED`), HMAC-signed webhooks, exponential-backoff retries, Dead Letter Queue with replay, per-subscriber Circuit Breaker, JWT + hashed API-key authentication with least-privilege scopes, optional expiry and last-used auditing, distributed rate limiting, AES-256-GCM encryption of webhook secrets at rest, partial refunds, `charge.expired` events, accounting reconciliation, data retention, request-id correlation, real-time SSE dashboard, OpenAPI, Testcontainers and CI/CD that publishes the Docker image to GHCR.

---

## Sumário

- [Visão geral](#visão-geral)
- [Arquitetura](#arquitetura)
- [Funcionalidades e onde estão no código](#funcionalidades-e-onde-estão-no-código)
- [Stack](#stack)
- [Como rodar](#como-rodar)
- [Walkthrough com curl](#walkthrough-com-curl)
- [Contrato de webhooks](#contrato-de-webhooks)
- [API](#api)
- [Testes](#testes)
- [Configuração](#configuração)
- [Estrutura do projeto](#estrutura-do-projeto)
- [Decisões de arquitetura e trade-offs](#decisões-de-arquitetura-e-trade-offs)
- [Próximos passos](#próximos-passos)

---

## Visão geral

O gateway simula a integração com um **PSP (Provedor de Serviços de Pagamento)**:

1. O merchant se autentica (JWT) e cria uma **cobrança Pix** enviando o header `Idempotency-Key`. O gateway gera um **BR Code Pix válido** (EMV TLV + CRC16-CCITT) e responde `201`.
2. O PSP confirma o pagamento chamando `POST /api/v1/psp/webhooks` com **assinatura HMAC-SHA256 + timestamp**. O gateway valida a assinatura, responde `202 Accepted` imediatamente e enfileira o evento (RabbitMQ ou bus local).
3. Um consumidor assíncrono liquida a cobrança **em uma única transação**: registra o evento do PSP (idempotência por `event_id`), muda a cobrança para `PAID`, credita a carteira com **optimistic locking (`@Version`)**, grava o lançamento no **ledger** e insere um evento na **outbox transacional**.
4. O **Outbox Publisher** publica o evento; o fan-out cria entregas de webhook por assinatura do merchant e publica na fila de entrega.
5. O worker de entrega envia o webhook assinado com HMAC, protegido por **Circuit Breaker por URL**. Falhas são reagendadas com **backoff exponencial**; após `maxAttempts`, a entrega vira `DEAD_LETTER` e uma cópia vai para a fila `webhook.dlq`. O merchant pode fazer **replay** da entrega.
6. Eventos de pagamento/reembolso também são transmitidos em tempo real para o dashboard via **Server-Sent Events**.

---

## Arquitetura

```mermaid
flowchart LR
    subgraph Client["Cliente / Merchant"]
        API["App / curl / Swagger"]
        WH["Endpoint de webhook<br/>do merchant"]
    end

    subgraph Gateway["Pix Payment Gateway (Spring Boot 3 · Java 21 · Virtual Threads)"]
        SEC["Security Filter Chain<br/>JWT · API Key (X-API-Key) · Request-Id · Rate Limit"]
        REST["REST API + Dashboard"]
        IDEM["IdempotencyService<br/>lock + cache + tabela idempotency_keys"]
        PSP["PSP Webhook Receiver<br/>HMAC + timestamp"]
        PROC["PspWebhookProcessor<br/>settle transacional"]
        OUTBOX["OutboxPublisher<br/>FOR UPDATE SKIP LOCKED"]
        FANOUT["WebhookFanoutService<br/>+ SSE broadcast"]
        DELIV["WebhookDeliveryService<br/>CircuitBreaker + backoff"]
        RETRY["Retry/Delivery Scheduler<br/>PENDING/FAILED vencidos"]
        DLQH["DLQ Handler"]
        RETENTION["RetentionScheduler<br/>idempotency + outbox cleanup"]
        CIPHER["SecretCipher<br/>AES-256-GCM"]
    end

    subgraph Infra["Infraestrutura"]
        PG[("PostgreSQL 16<br/>charges, wallets, ledger,<br/>outbox, deliveries, idempotency")]
        REDIS[("Redis 7<br/>idempotency lock/cache<br/>rate limit Lua")]
        MQ{{"RabbitMQ<br/>psp.webhooks · webhook.fanout<br/>webhook.deliveries · webhook.dlq"}}
    end

    API --> SEC --> REST
    REST --> IDEM --> PG
    IDEM --> REDIS
    REST --> PG
    PSP --> MQ
    MQ --> PROC --> PG
    PROC -->|"outbox (mesma TX)"| PG
    PG --> OUTBOX --> MQ
    MQ --> FANOUT --> PG
    FANOUT --> MQ
    MQ --> DELIV --> WH
    DELIV --> PG
    DELIV -->|"após maxAttempts"| MQ
    RETRY --> PG
    RETRY --> MQ
    MQ --> DLQH
    RETENTION --> PG
    DELIV -.->|"decifra secret"| CIPHER
    FANOUT -. SSE .-> API
```

### Fluxo de confirmação de pagamento

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant
    participant G as Gateway
    participant DB as PostgreSQL
    participant R as Redis
    participant Q as RabbitMQ
    participant P as PSP
    participant W as Webhook do merchant

    M->>G: POST /api/v1/charges (Idempotency-Key)
    G->>R: SET NX lock + cache de resposta
    G->>DB: INSERT charge (PENDING) + idempotency_keys
    G-->>M: 201 ChargeResponse (Pix copia e cola)
    M->>G: repete a mesma requisição
    G->>R: resposta em cache
    G-->>M: 201 (Idempotent-Replayed: true)

    P->>G: POST /api/v1/psp/webhooks (HMAC + timestamp)
    G->>G: valida assinatura e tolerância de tempo
    G->>Q: publica em psp.webhooks
    G-->>P: 202 Accepted

    Q->>G: consume psp.webhooks
    G->>DB: TX única: psp_webhook_events + charge=PAID<br/>+ wallet credit (@Version) + ledger + outbox
    G->>Q: OutboxPublisher -> webhook.fanout
    Q->>G: fan-out cria webhook_deliveries
    G->>Q: publica IDs em webhook.deliveries
    Q->>G: worker de entrega
    G->>W: POST assinado (X-Pix-Signature)
    W-->>G: 2xx -> DELIVERED
    alt falha
        G->>DB: FAILED + nextAttemptAt (backoff exponencial)
        Note over G: após maxAttempts -> DEAD_LETTER + DLQ
    end
    G-->>M: SSE charge.updated
```

### Máquina de estados da cobrança

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /charges
    PENDING --> PAID: webhook PSP confirmado (idempotente)
    PENDING --> EXPIRED: scheduler de expiração
    PAID --> REFUNDED: POST /charges/{txid}/refund
```

---

## Funcionalidades e onde estão no código

| Requisito | Como foi implementado | Onde | Prova (teste) |
|---|---|---|---|
| **Idempotência** | Lock distribuído (`SET NX` + TTL) + cache de resposta em Redis (ou in-memory no perfil demo) **e** tabela `idempotency_keys` com unique `(merchant_id, key)` como fonte da verdade. Mesma chave + mesmo payload → replay com `Idempotent-Replayed: true`; mesma chave + payload diferente → `422 IDEMPOTENCY_KEY_REUSED`; requisição concorrente aguarda a resposta em andamento. | `IdempotencyService`, `RedisIdempotencyStore`, `InMemoryIdempotencyStore`, `V1__init_schema.sql` | `PixGatewayFlowIntegrationTest.createChargeIsIdempotentAndRejectsKeyReuse` |
| **Concorrência / saldo nunca negativo** | `@Version` (optimistic locking JPA) em `Wallet`, `Charge` e `WebhookDelivery` + `OptimisticRetry` (re-executa a transação em conflito, relendo o estado) + `CHECK (balance_cents >= 0)` no banco. | `Wallet`, `Charge`, `WebhookDelivery`, `OptimisticRetry`, `WalletService.payout`, `ChargeService.refund` | `PixGatewayFlowIntegrationTest.concurrentPayoutsNeverProduceNegativeBalance` (4 threads, saldo 100,00, 4 saques de 100,00 → exatamente 1 `201` e 3 `422`; saldo final `0`) |
| **Processamento assíncrono do PSP** | Receptor responde `202` e publica na fila; consumidor liquida em transação atômica com `psp_webhook_events` (PK = `event_id`) garantindo idempotência no nível do banco mesmo para eventos duplicados/concorrentes. | `PspWebhookService`, `PspWebhookProcessor` | `pspWebhookSettlementNotifiesSignedWebhookAndSupportsRefund`, `invalidPspWebhookRequestsAreRejected` |
| **Transactional Outbox** | Evento `charge.paid`/`charge.refunded` é gravado na mesma transação que altera cobrança/carteira; `OutboxPublisher` relata para a fila; fan-out é idempotente via unique `(event_id, subscription_id)`; entrega é pelo menos uma vez (*at-least-once*). | `OutboxEvent`, `OutboxEvents`, `OutboxPublisher`, `WebhookFanoutService` | `WebhookFanoutServiceTest` (Mockito), `pspWebhookSettlementNotifiesSignedWebhookAndSupportsRefund` |
| **Outbox seguro para múltiplas instâncias** | `OutboxPublisher` reivindica lotes com `SELECT ... FOR UPDATE SKIP LOCKED` (PostgreSQL e H2), publica e marca como processado na mesma transação; instâncias concorrentes não reivindicam as mesmas linhas e um ciclo que falha sofre rollback e é repetido no próximo poll. | `OutboxPublisher`, `OutboxEventRepository.findPendingForUpdate` | Fluxo completo nos testes de integração + `PixGatewayContainersIT` (PostgreSQL real) |
| **Resiliência de webhooks** | **Resilience4j CircuitBreaker por URL de assinante** (janela deslizante, HALF_OPEN automático) + retentativas com backoff exponencial configurável + scheduler que reprocessa `FAILED` vencidos e `PENDING` órfãos (visibility timeout) + **DLQ** (`webhook.dlq`) + endpoint de **replay**. Erros de decifragem do secret ou assinatura inativa viram falha de entrega com backoff/DLQ (nunca loop infinito). No RabbitMQ, as filas de consumo têm **dead-letter exchange** apontando para `webhook.dlq` e exceções dos handlers são propagadas para acionar o retry do listener. | `WebhookCircuitBreakers`, `WebhookDeliveryService`, `WebhookRetryScheduler`, `RabbitConfig`, `PixQueueHandlers`, `WebhookService.replayDelivery` | `WebhookDeliveryServiceTest` (Mockito: backoff, DLQ, circuito abre e falha rápido, secret corrompido, assinatura inativa), `PixQueueHandlersTest`, `CircuitBreakerIntegrationTest` (subscriber 503: 2 chamadas HTTP e 3 falhas rápidas), `failingWebhookRetriesAndDeadLettersThenReplayDelivers` |
| **Segurança — JWT** | Autenticação stateless com JWT HS256 (JJWT, algoritmo fixado explicitamente), senhas com BCrypt, filtro `OncePerRequestFilter`, isolamento por merchant (um merchant não enxerga cobrança do outro), `401`/`403` em JSON. | `AuthenticatedMerchant`, `JwtAuthenticationFilter`, `SecurityConfig`, `AuthService` | `AuthenticatedMerchantTest`, `AuthServiceTest`, `PixGatewayFlowIntegrationTest` (401 sem token, 404 cross-merchant), `RateLimitIntegrationTest` |
| **Segurança — API Keys (M2M)** | Autenticação máquina-a-máquina via header `X-API-Key: pixk_...` para integrações server-to-server. A chave bruta (`pixk_` + 48 hex) é exibida **uma única vez** na criação; o banco guarda apenas o **hash SHA-256** e um prefixo de exibição (12 chars). Cada chave pode receber **escopos de menor privilégio** (`charges:read/write`, `wallet:read/write`, `webhooks:read/write`, `events:read`, `api-keys:manage`; vazio = `*`) e **expiração opcional** (`expiresInDays` 1–3650; expirada → `401`), e registra **`lastUsedAt`** (no máximo 1 escrita/min). O `ApiKeyScopeFilter` barra chamadas fora do escopo com `403 INSUFFICIENT_SCOPE` + `details.requiredScope/grantedScopes`; JWT não é restringido e chaves legadas (`scopes IS NULL`) valem como `*`. Endpoints `POST/GET/DELETE /api/v1/api-keys` criam, listam (sem chave/hash) e revogam (idempotente, efeito imediato); a chave autentica como o merchant (mesmo isolamento e rate limit). Se um JWT inválido for enviado junto, o filtro tenta a API key como fallback. | `ApiKey`, `ApiKeyService`, `ApiKeyScopeFilter`, `ApiScopes`, `ApiKeyController`, `JwtAuthenticationFilter`, `AuthPrincipal`, migrações `V3__api_keys.sql` + `V4__api_key_scopes_expiry.sql` | `ApiKeyServiceTest` (hash/prefixo, escopos normalizados/desconhecidos, expiração, `lastUsedAt` com throttle, revogação idempotente, 404 cross-merchant), `ApiKeyScopeFilterTest` (mapa de escopos, 403 com `details`, wildcard, JWT, rota não mapeada), `JwtAuthenticationFilterTest`, `scopedApiKeysEnforceLeastPrivilegeAndCanExpire`, `PixGatewayContainersIT` (ciclo completo no PostgreSQL real) |
| **Correlação de requisições** | `RequestIdFilter` propaga `X-Request-Id` do cliente (quando seguro: 8–64 chars `[A-Za-z0-9._-]`) ou gera um UUID, devolve no header de resposta e publica no MDC (`requestId`) para correlação em logs. | `RequestIdFilter`, `SecurityConfig` | `RequestIdFilterTest` (geração, eco, sanitização, limpeza do MDC inclusive em exceção), `requestIdHeaderIsGeneratedOrEchoedSafely` |
| **Segurança — HMAC nos webhooks** | Webhooks de entrada (PSP) e de saída (merchant) assinados com **HMAC-SHA256** sobre `timestamp + "." + corpo`, comparação em tempo constante (`MessageDigest.isEqual`) e tolerância de 5 min contra replay. Secret do webhook do merchant é exibido apenas na criação/rotação. | `HmacUtils`, `PspWebhookService`, `WebhookDeliveryService` | `HmacUtilsTest`, `invalidPspWebhookRequestsAreRejected` (assinatura errada, timestamp expirado), verificação de assinatura no teste de fluxo completo |
| **Segredos cifrados em repouso + rotação** | O secret HMAC do merchant é cifrado com **AES-256-GCM** (IV aleatório por operação, chave derivada de `WEBHOOK_SECRET_ENCRYPTION_KEY`) e persistido como `enc:v1:<base64>`; nunca é retornado em listagens. `POST /webhooks/subscriptions/{id}/rotate-secret` gera novo secret (retornado uma única vez) e invalida o anterior nas próximas entregas. Valores legados sem prefixo continuam funcionando. | `SecretCipher`, `WebhookService`, `WebhookDeliveryService`, `WebhookSubscription` | `SecretCipherTest` (round-trip, IV aleatório, tamper, chave curta), `webhookSecretIsEncryptedAtRestAndCanBeRotated` (verifica ciphertext no banco e assinatura com o novo secret) |
| **Conciliação contábil** | `GET /wallet/reconciliation` compara o saldo da carteira com a soma assinada de todos os lançamentos do ledger (`credit - debit`) e retorna `consistent`. Cobre também o caso de reembolso recusado por `INSUFFICIENT_FUNDS` quando o merchant já sacou o dinheiro. | `WalletService.reconciliation`, `LedgerEntryRepository`, `ReconciliationResponse` | `walletReconciliationMatchesLedgerAfterPaymentsRefundAndPayout`, `refundFailsWithInsufficientFundsWhenBalanceWasAlreadyWithdrawn` |
| **Retenção de dados** | Job agendado (`RetentionScheduler`) remove chaves de idempotência expiradas, eventos da outbox já processados e eventos de webhook do PSP processados além das janelas configuráveis (padrão 7 dias), mantendo as tabelas limitadas em produção. | `RetentionScheduler`, `IdempotencyRecordRepository.deleteExpired`, `OutboxEventRepository.deleteProcessedBefore`, `PspWebhookEventRepository.deleteProcessedBefore` | `RetentionSchedulerTest`, `retentionCleanupRemovesExpiredKeysAndOldProcessedOutboxAndPspEvents` |
| **Ciclo de vida da cobrança** | Expiração automática agendada (`PENDING → EXPIRED`) que grava na mesma transação um evento de outbox **`charge.expired`** → webhook assinado (para assinaturas inscritas em `charge.expired` ou `*`) e SSE; cobrança expirada não pode ser paga (PSP simulado → `409`) nem reembolsada (`409`); confirmação tardia do PSP é reconhecida mas não ressuscita a cobrança nem credita a carteira. Isolamento por merchant: um merchant não enxerga nem reembolsa cobrança de outro (`404`). | `ChargeService.expirePendingCharges`, `OutboxEvents.chargeExpired`, `Charge`, `assertCanAccess`, `WebhookService` | `ChargeTest`, `OutboxEventsTest` (`charge.expired`), `expiredChargesAreMarkedAndCannotBePaidOrRefunded`, `expiredChargeEmitsSignedChargeExpiredWebhook`, `merchantsCannotSeeOrRefundChargesFromOtherMerchants`, `concurrentRequestsWithSameIdempotencyKeyCreateOnlyOneCharge` |
| **Rate limiting** | Filtro por merchant autenticado (e por IP em `/api/v1/auth/**`) com janela fixa: **Lua script atômico no Redis** (distribuído) ou implementação in-memory no perfil local. Responde `429` com `Retry-After`, `X-RateLimit-Limit` e `X-RateLimit-Remaining`. O IP de `/auth/**` usa `getRemoteAddr()` por padrão; `X-Forwarded-For` só é aceito com `app.rate-limit.trust-forwarded-for=true` (evita bypass por header forjado). | `RateLimitFilter`, `RedisRateLimiter`, `InMemoryRateLimiter` | `RateLimitIntegrationTest` (3 permitidas, 4ª → 429; outro merchant tem bucket próprio), `RateLimitFilterTest` (XFF forjado não fura o limite; proxy confiável usa XFF) |
| **Pix BR Code real** | Geração do payload EMV TLV (`br.gov.bcb.pix`, moeda 986, país BR, txid, CRC16-CCITT-FALSE). | `PixPayloadBuilder` | `PixPayloadBuilderTest` (vetor CRC `123456789` → `29B1`, campos e CRC do payload) |
| **QR Code Pix em PNG** | `GET /charges/{txid}/qrcode?size=128..1024` renderiza o copia e cola em QR Code PNG (ZXing, correção de erro M) com checagem de dono; o dashboard exibe o QR ao criar a cobrança. | `QrCodeService`, `ChargeController.qrCode` | `QrCodeServiceTest` (decodifica o PNG gerado com ZXing e compara com o payload BR Code real; tamanhos mínimo/máximo; validações) + `qrCodeEndpointReturnsPngWithRequestedSizeForOwnerOnly` |
| **Reembolsos parciais e totais** | `POST /charges/{txid}/refund` aceita body opcional `{"amountCents": N}`; reembolsos são cumulativos (`PAID → PARTIALLY_REFUNDED → REFUNDED`), cada um gera débito no ledger (optimistic locking) e evento `charge.refunded` com `refundedAmountCents`, `totalRefundedCents` e `remainingAmountCents`. Excesso do valor restante → `422 REFUND_EXCEEDS_REMAINING`; a chave de idempotência inclui o valor reembolsado. | `Charge.refund`, `ChargeService.refund`, `RefundRequest`, `OutboxEvents.chargeRefunded`, migração `V2__partial_refunds.sql` | `ChargeTest` (reembolsos parciais cumulativos, limites, não-mutação em erro), `OutboxEventsTest`, `partialRefundsAreCumulativeIdempotentAndEmitSignedWebhooks` |
| **Operação de webhooks** | `GET /webhooks/deliveries/stats` traz contadores por status (`DELIVERED`, `FAILED`, `PENDING`, `DEAD_LETTER`) e `successRate` (merchant; admin vê global). `POST /webhooks/deliveries/replay-dead-letters` reenfileira em lote todas as entregas em `DEAD_LETTER` (merchant; admin: todas). | `WebhookOpsService`, `WebhookController`, `WebhookStatsResponse`, `ReplayDeadLettersResponse` | `WebhookOpsServiceTest` (Mockito: contadores, taxa de sucesso, replay em lote por merchant/admin, reset e publicação), `webhookStatsAndBulkDeadLetterReplayWork` |
| **Alta concorrência** | **Java 21 Virtual Threads** (`spring.threads.virtual.enabled=true`) para HTTP, executor do bus local e scheduler. | `application.properties`, `LocalMessageBus`, `JdkWebhookHttpClient` | — |
| **Tempo real** | SSE em `/api/v1/events` (aceita JWT via `Authorization` ou `?access_token=` para `EventSource`), emitido no fan-out de cada evento. | `ChargeEventBroadcaster`, `EventController`, `WebhookFanoutService` | `sseStreamReceivesChargeUpdatedEventAfterPayment` (cliente HTTP real consumindo `event:connected` e `event:charge.updated` com o txid pago) |
| **Observabilidade** | Spring Boot Actuator (health, info, metrics, prometheus), contadores Micrometer `pix.webhook.deliveries{outcome=...}`, logs estruturados por etapa. | `pom.xml`, `WebhookDeliveryService`, `application.properties` | `/actuator/prometheus` |
| **Documentação viva** | OpenAPI 3 + Swagger UI com bearer auth. | `CoreConfig`, anotações nos controllers | `/swagger-ui.html` |
| **Frontend bônus** | Dashboard administrativo single-file (sem build) com login demo, criação de cobrança com **QR Code Pix renderizado**, copia e cola, botão "testar idempotência" (reenvia a mesma requisição), simulação de pagamento PSP, saque, extrato, indicador de conciliação contábil, cobranças com **reembolso total/parcial**, estatísticas de webhook, entregas com replay individual e **replay em lote de DEAD_LETTER**, assinaturas de webhook com criação/rotação de secret e feed SSE em tempo real. | `src/main/resources/static/index.html` | Validado em execução local (smoke HTTP + SSE) |
| **Qualidade, cobertura e CI/CD** | 130 testes unitários/integração (`mvn test`) + IT com Testcontainers; cobertura JaCoCo (~88% das linhas, relatório publicado como artifact do CI); GitHub Actions roda build + testes + IT (PostgreSQL/Redis/RabbitMQ) e publica a imagem Docker multi-stage no **GHCR** (`ghcr.io/crubellati/pix-payment-gateway`), com **smoke test do contêiner** (health + dashboard) antes de concluir; script de carga **k6** incluído. | `.github/workflows/ci.yml`, `.github/workflows/docker-publish.yml`, `Dockerfile`, `pom.xml` (JaCoCo), `load-tests/pix-flow.js` | Pipelines verdes no GitHub Actions |

---

## Stack

- **Java 21** (Virtual Threads, records, pattern matching) + **Spring Boot 3.3.5**
- **Spring Web, Validation, Security, Data JPA, Actuator, AOP**
- **PostgreSQL 16** (produção/docker) · **H2 em modo PostgreSQL** (perfil local/demo) · **Flyway** para migrações
- **Redis 7** (idempotência + rate limit distribuído) — fallback in-memory no perfil local
- **RabbitMQ 3.13** (filas `psp.webhooks`, `webhook.fanout`, `webhook.deliveries`, `webhook.dlq`) — bus local com virtual threads no perfil local
- **Resilience4j 2.2** (Circuit Breaker), **JJWT 0.12**, **Springdoc OpenAPI 2.6**, **Micrometer Prometheus**
- **Testes:** JUnit 5, Mockito, AssertJ, Awaitility, **Testcontainers** (PostgreSQL, Redis, RabbitMQ)
- **Infra:** Docker multi-stage (imagem final não-root `eclipse-temurin:21-jre-alpine`), Docker Compose, GitHub Actions

---

## Como rodar

### Opção 1 — Docker Compose (stack completa: PostgreSQL + Redis + RabbitMQ + app)

```bash
docker compose up --build
```

| Serviço | URL |
|---|---|
| Dashboard | http://localhost:8080/ |
| Swagger UI | http://localhost:8080/swagger-ui.html |
| Health | http://localhost:8080/actuator/health |
| Métricas Prometheus | http://localhost:8080/actuator/prometheus |
| RabbitMQ Management | http://localhost:15672 (usuário `pix` / senha `pix`) |

Credenciais de demonstração criadas automaticamente pelo seed (`DemoDataSeeder`):

| Perfil | E-mail | Senha |
|---|---|---|
| Merchant (com carteira de R$ 5.000,00 e webhook apontando para o sink local) | `demo@pixgateway.dev` | `demo1234` |
| Admin | `admin@pixgateway.dev` | `admin1234` |

> O dashboard já abre com as credenciais demo preenchidas. O parâmetro `app.demo.enabled=false` desabilita o seed e os endpoints `/api/v1/demo/**`.

### Opção 2 — Local, sem Docker (perfil default: H2 + bus in-memory + idempotência in-memory)

Requisitos: JDK 21+ e Maven 3.9+ (ou use o wrapper `./mvnw` / `.\mvnw.cmd`).

```bash
mvn spring-boot:run
# ou: ./mvnw spring-boot:run
```

Sobe em `http://localhost:8080` com as mesmas credenciais demo. O profile default troca Redis/RabbitMQ/PostgreSQL pelas implementações em memória — a lógica de negócio, outbox, circuit breaker, retries, DLQ, idempotência e segurança é exatamente a mesma.

### Opção 3 — Imagem Docker publicada no GHCR

Cada push na `main` (e tags `v*`) constrói e publica a imagem multi-stage via GitHub Actions (`docker-publish.yml`) em `ghcr.io/crubellati/pix-payment-gateway` (tags `main`, `sha-<commit>` e, para tags de release, `1.0.0` etc.):

```bash
# Se o pacote estiver privado no GHCR, autentique-se antes (PAT com read:packages):
# docker login ghcr.io -u Crubellati
docker pull ghcr.io/crubellati/pix-payment-gateway:main
docker run --rm -p 8080:8080 -e SPRING_PROFILES_ACTIVE=docker \
  -e DB_HOST=host.docker.internal -e REDIS_HOST=host.docker.internal -e RABBITMQ_HOST=host.docker.internal \
  ghcr.io/crubellati/pix-payment-gateway:main
```

(ou use o `docker-compose.yml` do repositório, que já sobe PostgreSQL, Redis, RabbitMQ e a aplicação integrados).

### Variáveis de ambiente principais

| Variável | Default | Descrição |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | (vazio) | `docker` ativa PostgreSQL + Redis + RabbitMQ |
| `JWT_SECRET` | segredo de dev | **Obrigatório trocar em produção** (mínimo 32 bytes) |
| `PSP_WEBHOOK_SECRET` | segredo de dev | Secret HMAC compartilhado com o PSP |
| `WEBHOOK_SECRET_ENCRYPTION_KEY` | segredo de dev | Chave (mínimo 16 caracteres) usada para derivar a chave AES-256-GCM que cifra os secrets de webhook no banco |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USER` / `DB_PASSWORD` | `postgres` / `5432` / `pixgateway` / `pix` / `pix` | Conexão PostgreSQL (profile `docker`) |
| `REDIS_HOST` / `REDIS_PORT` | `redis` / `6379` | Redis (profile `docker`) |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` / `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | `rabbitmq` / `5672` / `pix` / `pix` | RabbitMQ (profile `docker`) |
| `DEMO_WEBHOOK_URL` | `http://localhost:8080/api/v1/demo/webhook-sink` | URL da assinatura de webhook criada para o merchant demo |

Demais parâmetros (timeouts, backoff, circuit breaker, rate limit, expiração) estão em `src/main/resources/application.properties` com prefixo `app.*`.

---

## Walkthrough com curl

```bash
# 1. Login (JWT)
TOKEN=$(curl -s -X POST http://localhost:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"demo@pixgateway.dev","password":"demo1234"}' | jq -r .accessToken)

# 2. Criar cobrança Pix (idempotente)
KEY="charge-$(uuidgen)"
curl -s -X POST http://localhost:8080/api/v1/charges \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"amountCents":12345,"description":"Smartphone"}' | jq
# -> 201 {"txid":"...","status":"PENDING","pixCopiaECola":"00020126..."}

# 3. Repetir a MESMA requisição (rede instável): mesmo corpo, header Idempotent-Replayed: true
curl -i -s -X POST http://localhost:8080/api/v1/charges \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"amountCents":12345,"description":"Smartphone"}'
# -> 201 ... Idempotent-Replayed: true (mesmo txid, nenhuma cobrança duplicada)

# 4. Simular o PSP confirmando o pagamento (gera webhook HMAC assinado para /api/v1/psp/webhooks)
curl -s -X POST "http://localhost:8080/api/v1/demo/psp/$TXID/pay" -H "Authorization: Bearer $TOKEN" | jq
# -> 202 {"status":"ACCEPTED","eventId":"...","txid":"..."}

# 5. Acompanhar o processamento assíncrono
curl -s "http://localhost:8080/api/v1/charges/$TXID" -H "Authorization: Bearer $TOKEN" | jq '.status'   # "PAID"
curl -s http://localhost:8080/api/v1/wallet -H "Authorization: Bearer $TOKEN" | jq '.balanceCents'        # 512345
curl -s http://localhost:8080/api/v1/webhooks/deliveries -H "Authorization: Bearer $TOKEN" | jq
curl -s http://localhost:8080/api/v1/demo/webhook-sink/events | jq '.[0] | {event, signature}'

# 6. QR Code PNG do Pix (o dashboard já exibe o QR ao criar a cobrança)
curl -s -o /tmp/pix-qr.png "http://localhost:8080/api/v1/charges/$TXID/qrcode?size=320" \
  -H "Authorization: Bearer $TOKEN" && file /tmp/pix-qr.png   # PNG image data, 320 x 320

# 6b. Reembolso parcial e depois o restante (reembolsos são cumulativos: PARTIALLY_REFUNDED -> REFUNDED)
curl -s -X POST "http://localhost:8080/api/v1/charges/$TXID/refund" \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: refund-part-$(uuidgen)" \
  -H 'Content-Type: application/json' -d '{"amountCents":3045}' | jq '{status, refundedAmountCents}'
# -> {"status":"PARTIALLY_REFUNDED","refundedAmountCents":3045}
curl -s -X POST "http://localhost:8080/api/v1/charges/$TXID/refund" \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: refund-rest-$(uuidgen)" | jq '.status'   # "REFUNDED" (sem body = restante)

# 7. Saque Pix simulado (debita a carteira; nunca deixa saldo negativo)
curl -s -X POST http://localhost:8080/api/v1/wallet/payouts \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: payout-$(uuidgen)" \
  -H 'Content-Type: application/json' -d '{"amountCents":5000}' | jq

# 8. Conciliação contábil: saldo da carteira x soma assinada do ledger
curl -s http://localhost:8080/api/v1/wallet/reconciliation -H "Authorization: Bearer $TOKEN" | jq
# -> {"walletBalanceCents":...,"ledgerBalanceCents":...,"consistent":true,"ledgerEntries":...}

# 9. Gerenciar assinaturas de webhook: criar (retorna o secret uma única vez) e rotacionar
SUB=$(curl -s -X POST http://localhost:8080/api/v1/webhooks/subscriptions \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"url":"https://meu-sistema.com/webhooks/pix","events":["charge.paid","charge.refunded","charge.expired"]}')
echo "$SUB" | jq '{id, url, secret}'        # secret em texto puro só aqui (no banco fica cifrado com AES-256-GCM)
SUB_ID=$(echo "$SUB" | jq -r .id)
curl -s -X POST "http://localhost:8080/api/v1/webhooks/subscriptions/$SUB_ID/rotate-secret" \
  -H "Authorization: Bearer $TOKEN" | jq '.secret'   # novo secret; o anterior deixa de assinar novas entregas

# 10. API key máquina-a-máquina (para integrações server-to-server, sem JWT)
#     Escopos opcionais + expiração opcional: menor privilégio por integração
API_KEY_JSON=$(curl -s -X POST http://localhost:8080/api/v1/api-keys \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"ERP integration","scopes":["charges:read","wallet:read"],"expiresInDays":90}')
echo "$API_KEY_JSON" | jq '{id, keyPrefix, scopes, expiresAt, active}'   # a chave completa aparece só na criação (campo apiKey)
API_KEY=$(echo "$API_KEY_JSON" | jq -r .apiKey)
curl -s http://localhost:8080/api/v1/wallet -H "X-API-Key: $API_KEY" | jq '.balanceCents'   # autentica como o merchant (escopo wallet:read)
curl -s -X POST http://localhost:8080/api/v1/charges -H "X-API-Key: $API_KEY" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: scoped-1' -d '{"amountCents":100}' | jq '{code, details}'   # 403 INSUFFICIENT_SCOPE (falta charges:write)
# revogar (passa a responder 401 imediatamente):
API_KEY_ID=$(echo "$API_KEY_JSON" | jq -r .id)
curl -s -X DELETE "http://localhost:8080/api/v1/api-keys/$API_KEY_ID" -H "Authorization: Bearer $TOKEN" | jq '.active'   # false
```

Simulando o PSP manualmente (útil para testar rejeição de assinatura):

```bash
RAW='{"eventId":"evt-123","type":"pix.payment.confirmed","txid":"<TXID>","endToEndId":"E123","amountCents":12345,"paidAt":"2026-12-15T12:00:00Z"}'
TS=$(date +%s)
SIG=$(printf '%s' "$TS.$RAW" | openssl dgst -sha256 -hmac "$PSP_WEBHOOK_SECRET" -hex | awk '{print $NF}')
curl -i -s -X POST http://localhost:8080/api/v1/psp/webhooks \
  -H 'Content-Type: application/json' -H "X-PSP-Timestamp: $TS" -H "X-PSP-Signature: sha256=$SIG" \
  -d "$RAW"
```

---

## Contrato de webhooks

### Evento recebido pelo PSP → Gateway (`POST /api/v1/psp/webhooks`)

Headers obrigatórios:

| Header | Descrição |
|---|---|
| `X-PSP-Timestamp` | Epoch em segundos (tolerância padrão: 5 minutos) |
| `X-PSP-Signature` | `sha256=<hex(HMAC_SHA256(PSP_WEBHOOK_SECRET, timestamp + "." + corpoBruto))>` |

```json
{
  "eventId": "3f1c...",
  "type": "pix.payment.confirmed",
  "txid": "F00ACDCB814042A9B2F3B9D42",
  "endToEndId": "E60746948...",
  "amountCents": 12345,
  "paidAt": "2026-12-15T12:00:00Z"
}
```

Respostas: `202 Accepted` (enfileirado), `401 INVALID_SIGNATURE` / `STALE_WEBHOOK`, `400 INVALID_PSP_WEBHOOK`.

### Evento enviado pelo Gateway → Merchant (assinatura para validar no receptor)

Headers:

| Header | Descrição |
|---|---|
| `X-Pix-Event` | `charge.paid`, `charge.refunded` ou `charge.expired` |
| `X-Pix-Event-Id` | UUID do evento |
| `X-Pix-Delivery` | UUID da entrega (idempotência no receptor) |
| `X-Pix-Timestamp` | Epoch em segundos |
| `X-Pix-Signature` | `sha256=<hex(HMAC_SHA256(secretDaAssinatura, timestamp + "." + corpoBruto))>` |

```json
{
  "id": "2c84...",
  "type": "charge.paid",
  "createdAt": "2026-12-15T02:59:59.244920500Z",
  "data": {
    "txid": "F00ACDCB814042A9B2F3B9D42",
    "merchantId": "0aa29043-...",
    "amountCents": 7777,
    "status": "PAID",
    "paidAt": "2026-12-15T02:59:59.2Z",
    "endToEndId": "E...",
    "pspEventId": "..."
  }
}
```

Verificação em Java:

```java
boolean valid = HmacUtils.verifySha256Header(
        subscriptionSecret,
        timestampHeader + "." + rawBody,
        signatureHeader);
```

Boas práticas no receptor: valide a assinatura, rejeite timestamps antigos e trate `X-Pix-Delivery` / `X-Pix-Event-Id` como chaves de idempotência (a entrega é *at-least-once*).

### Evento `charge.expired`

Quando o scheduler de expiração marca uma cobrança `PENDING` vencida como `EXPIRED`, um evento de outbox `charge.expired` é gravado na mesma transação e entregue às assinaturas inscritas em `charge.expired` (ou `*`) — também transmitido via SSE:

```json
{
  "id": "6f2d...",
  "type": "charge.expired",
  "createdAt": "2026-12-15T13:00:00Z",
  "data": {
    "txid": "F00ACDCB814042A9B2F3B9D42",
    "merchantId": "0aa29043-...",
    "amountCents": 7777,
    "status": "EXPIRED",
    "expiredAt": "2026-12-15T13:00:00Z"
  }
}
```

### Autenticação máquina-a-máquina (`X-API-Key`)

Além do JWT `Authorization: Bearer <token>`, a API aceita `X-API-Key: pixk_...` em qualquer endpoint autenticado (exceto o stream SSE via query param, que usa JWT). A chave pertence ao merchant que a criou, tem o mesmo isolamento e compartilha o rate limit do merchant; o valor completo só é retornado na criação, e o banco armazena apenas `SHA-256(chave)` + prefixo de exibição. Cada resposta traz ainda `X-Request-Id` (o enviado pelo cliente, se seguro, ou um UUID gerado) para correlação de logs.

**Escopos de menor privilégio e expiração.** No `POST /api/v1/api-keys` o body aceita `scopes` (lista) e `expiresInDays` (1–3650); ambos são opcionais e, quando omitidos, a chave nasce com acesso total (`*`) e sem expiração — chaves criadas antes da migração `V4` também são tratadas como `*`.

| Escopo | Cobre |
|---|---|
| `charges:read` | `GET /charges`, `GET /charges/{txid}`, `GET /charges/{txid}/qrcode` |
| `charges:write` | `POST /charges`, `POST /charges/{txid}/refund`, `POST /demo/psp/{txid}/pay` |
| `wallet:read` | `GET /wallet`, `GET /wallet/ledger`, `GET /wallet/reconciliation` |
| `wallet:write` | `POST /wallet/payouts` |
| `webhooks:read` | `GET /webhooks/subscriptions`, `GET /webhooks/deliveries`, `GET /webhooks/deliveries/stats` |
| `webhooks:write` | `POST/DELETE /webhooks/subscriptions`, `rotate-secret`, `replay`, `replay-dead-letters` |
| `events:read` | `GET /events` (SSE) |
| `api-keys:manage` | `POST/GET/DELETE /api-keys` |
| `*` | tudo (inclusive rotas futuras não mapeadas) |

`GET /api/v1/auth/me` é liberado para qualquer chave válida. Chamadas fora do escopo retornam `403`:

```json
{
  "timestamp": "2026-12-22T17:00:00Z",
  "status": 403,
  "code": "INSUFFICIENT_SCOPE",
  "message": "API key is missing the required scope 'charges:write'",
  "path": "/api/v1/charges",
  "details": { "requiredScope": "charges:write", "grantedScopes": ["charges:read", "wallet:read"] }
}
```

Chave expirada (ou revogada) é rejeitada com `401`; `lastUsedAt` aparece na listagem e é atualizado no máximo uma vez por minuto. A resposta da criação/rotação/revogação e a listagem trazem `scopes`, `expiresAt`, `lastUsedAt` e `revokedAt`. `POST /api-keys` com escopo desconhecido → `400 UNKNOWN_API_SCOPE`. O `/actuator/metrics` exige role `ADMIN` (JWT de admin); `/actuator/health`, `/actuator/info` e `/actuator/prometheus` seguem públicos e qualquer outra rota fora de `/api/**` é negada por padrão.

---

## API

Documentação interativa: `/swagger-ui.html` · OpenAPI JSON: `/v3/api-docs`.

| Método | Rota | Auth | Descrição |
|---|---|---|---|
| `POST` | `/api/v1/auth/register` | público | Cria merchant + carteira (saldo zero) |
| `POST` | `/api/v1/auth/login` | público | Retorna JWT (`Bearer`) |
| `GET` | `/api/v1/auth/me` | JWT | Dados do merchant autenticado |
| `POST` | `/api/v1/api-keys` | JWT (ou `X-API-Key` com `api-keys:manage`) | Cria uma API key M2M: body `{name, scopes?, expiresInDays?}`; chave completa `pixk_...` exibida **uma vez**; só o hash SHA-256 é persistido |
| `GET` | `/api/v1/api-keys` | JWT (ou `X-API-Key` com `api-keys:manage`) | Lista API keys do merchant (prefixo, `scopes`, `expiresAt`, `lastUsedAt`, status — sem chave/hash) |
| `DELETE` | `/api/v1/api-keys/{id}` | JWT (ou `X-API-Key` com `api-keys:manage`) | Revoga uma API key (idempotente; efeito imediato) |
| `POST` | `/api/v1/charges` | JWT + `Idempotency-Key` | Cria cobrança Pix (`PENDING`) com BR Code |
| `GET` | `/api/v1/charges/{txid}` | JWT | Consulta cobrança (inclui `refundedAmountCents`) |
| `GET` | `/api/v1/charges/{txid}/qrcode?size=320` | JWT | Retorna a imagem **PNG** do QR Code do Pix copia e cola (`size` 128–1024) |
| `GET` | `/api/v1/charges?status=&page=&size=` | JWT | Lista cobranças (admin vê todas); aceita `PARTIALLY_REFUNDED` no filtro |
| `POST` | `/api/v1/charges/{txid}/refund` | JWT + `Idempotency-Key` | Reembolsa cobrança `PAID`/`PARTIALLY_REFUNDED`: total (sem body) ou parcial (`{"amountCents": N}`) |
| `GET` | `/api/v1/wallet` | JWT | Saldo da carteira |
| `GET` | `/api/v1/wallet/ledger?page=&size=` | JWT | Extrato (lançamentos contábeis) |
| `GET` | `/api/v1/wallet/reconciliation` | JWT | Conciliação contábil: saldo da carteira × soma assinada do ledger (`consistent`) |
| `POST` | `/api/v1/wallet/payouts` | JWT + `Idempotency-Key` | Saque Pix simulado (optimistic locking) |
| `POST` | `/api/v1/webhooks/subscriptions` | JWT | Cria assinatura de webhook (retorna secret em texto puro **uma vez**; no banco fica cifrado) |
| `GET` | `/api/v1/webhooks/subscriptions` | JWT | Lista assinaturas (sem secret) |
| `DELETE` | `/api/v1/webhooks/subscriptions/{id}` | JWT | Desativa assinatura |
| `POST` | `/api/v1/webhooks/subscriptions/{id}/rotate-secret` | JWT | Gera novo secret HMAC (retornado uma única vez) |
| `GET` | `/api/v1/webhooks/deliveries?status=&page=&size=` | JWT | Lista entregas (`PENDING`/`FAILED`/`DELIVERED`/`DEAD_LETTER`) |
| `GET` | `/api/v1/webhooks/deliveries/stats` | JWT | Contadores por status e `successRate` (merchant; admin global) |
| `POST` | `/api/v1/webhooks/deliveries/{id}/replay` | JWT | Reenfileira uma entrega (inclusive `DEAD_LETTER`) |
| `POST` | `/api/v1/webhooks/deliveries/replay-dead-letters` | JWT | Reenfileira em lote todas as entregas em `DEAD_LETTER` |
| `POST` | `/api/v1/psp/webhooks` | HMAC | Recebe webhook do PSP e enfileira (`202`) |
| `GET` | `/api/v1/events` | JWT (ou `?access_token=`) | Stream SSE (`connected`, `charge.updated`) |
| `POST` | `/api/v1/demo/psp/{txid}/pay` | JWT (demo) | Simula PSP confirmando o pagamento |
| `POST` | `/api/v1/demo/webhook-sink` | público (demo) | Sink local que recebe os webhooks assinados |
| `GET` | `/api/v1/demo/webhook-sink/events` | público (demo) | Últimos webhooks recebidos pelo sink |

Formato de erro padronizado:

```json
{
  "timestamp": "2026-12-15T02:59:59Z",
  "status": 422,
  "code": "INSUFFICIENT_FUNDS",
  "message": "Insufficient wallet balance",
  "path": "/api/v1/wallet/payouts",
  "details": { "availableBalanceCents": 0, "requestedAmountCents": 10000 }
}
```

---

## Testes

```bash
mvn test       # 130 testes: unitários (JUnit 5 + Mockito) e integração (Spring Boot + H2 + HTTP real + SSE)
mvn verify     # inclui o IT com Testcontainers (PostgreSQL + Redis + RabbitMQ) quando há Docker + relatório JaCoCo
```

Sem Docker, o `PixGatewayContainersIT` é **automaticamente ignorado** (`@Testcontainers(disabledWithoutDocker = true)`). No GitHub Actions (ubuntu-latest, Docker disponível) o `mvn verify` executa tudo, incluindo o fluxo completo com a infraestrutura real; o relatório de cobertura JaCoCo (≈88% das linhas no build local) é publicado como artifact do workflow.

| Classe de teste | Tipo | O que cobre |
|---|---|---|
| `PixPayloadBuilderTest` | unitário | CRC16-CCITT (vetor conhecido), campos EMV, fallbacks e sanitização |
| `HmacUtilsTest` | unitário | Vetor HMAC-SHA256, SHA-256, verificação de header `sha256=` em tempo constante |
| `SecretCipherTest` | unitário | AES-256-GCM: round-trip, IV aleatório (cifras diferentes para o mesmo texto), detecção de adulteração, passagem de plaintext legado, chave curta rejeitada |
| `QrCodeServiceTest` | unitário | Gera PNG do BR Code Pix real e **decodifica com ZXing** comparando o conteúdo; tamanhos mínimo/máximo; rejeita conteúdo vazio e tamanhos fora da faixa |
| `OutboxEventsTest` | unitário | Envelopes `charge.paid` (txid, valor, status, endToEndId, pspEventId), `charge.refunded` com quebra do reembolso parcial (`refundedAmountCents`, `totalRefundedCents`, `remainingAmountCents`) e `charge.expired` (status `EXPIRED`, `expiredAt`) |
| `ApiKeyServiceTest` | unitário (Mockito) | Criação gera `pixk_` + 48 hex, retorna a chave uma vez e persiste só hash SHA-256 + prefixo de 12 chars; escopos normalizados (ordem/deduplicação/trim), wildcard e rejeição de escopo desconhecido (`400`); expiração calculada e fora da faixa rejeitada; listagem nunca expõe chave/hash; revogação idempotente (1 save) e `404` para chave de outro merchant; autenticação consulta pelo hash, devolve principal com escopos + `apiKeyId`, rejeita chave expirada e registra `lastUsedAt` com throttle de 1 min; chaves legadas sem escopo valem `*`; rejeita chave vazia/gigante/desconhecida |
| `ApiKeyScopeFilterTest` | unitário (MockHttpServletRequest) | Chave com `charges:read` → `GET /charges` passa e `POST /charges` retorna `403 INSUFFICIENT_SCOPE` com `details.requiredScope/grantedScopes`; wildcard e JWT não são restringidos; rota não mapeada exige `*`; mapa completo de escopos por método/rota; corpo JSON de erro com timestamp |
| `RateLimitFilterTest` | unitário | `X-Forwarded-For` forjado não fura o rate limit de `/auth/**` por padrão (mesmo IP remoto → 429 com `Retry-After`); com `trust-forwarded-for=true` o proxy confiável usa o primeiro IP do header como identidade |
| `JwtAuthenticationFilterTest` | unitário (Mockito + MockHttpServletRequest) | Bearer JWT autentica com authority `ROLE_MERCHANT`; `X-API-Key` autentica sem JWT; JWT inválido faz fallback para API key; credenciais inválidas deixam sem autenticação; `/api/v1/events` aceita `?access_token=` e outros paths não; autenticação pré-existente é preservada |
| `RequestIdFilterTest` | unitário | Gera UUID quando ausente ou inseguro (curto, espaços, >64, newline), ecoa `X-Request-Id` seguro, publica no MDC durante a cadeia e limpa sempre (inclusive em exceção) |
| `WalletTest` / `ChargeTest` | unitário | Regras de domínio: crédito, débito, saldo insuficiente, máquina de estados (`PENDING → PAID → PARTIALLY_REFUNDED → REFUNDED`, `EXPIRED`) e reembolsos parciais cumulativos com limites sem mutar estado em erro |
| `AuthenticatedMerchantTest` | unitário | JWT: header `alg=HS256`, claims do merchant no parse, rejeição de token adulterado/malformado/expirado/assinado com outra chave, segredo curto rejeitado |
| `RegisterRequestValidationTest` | unitário (Bean Validation) | `pixKey` aceita ASCII até 77 chars (email, telefone, CPF, EVP, nulo/vazio) e rejeita não-ASCII, espaços ou >77; e-mail/senha/nome inválidos |
| `AuthServiceTest` | unitário (Mockito) | Registro normaliza e-mail, faz hash da senha, cria carteira zerada e usa `saveAndFlush`; e-mail duplicado (inclusive corrida com `DataIntegrityViolationException`) → `409`; login com e-mail case-insensitive, credenciais inválidas → `401`; `me` |
| `PspWebhookServiceTest` | unitário | Ingresso de webhooks do PSP: assinatura válida enfileira payload bruto; rejeita headers ausentes, assinatura errada, timestamp não numérico, passado/futuro fora da tolerância, **timestamp craftado que estourava `Math.abs`**, JSON inválido, campos obrigatórios e corpo vazio |
| `PixQueueHandlersTest` | unitário (Mockito) | Delegação aos serviços, propagação de exceções para o retry/DLQ do broker, rejeição de IDs inválidos e handler de DLQ que nunca lança |
| `RetentionSchedulerTest` | unitário (Mockito) | Limpeza usa as janelas configuradas para idempotency keys, outbox e eventos PSP; desabilitado não executa; falha de repositório é absorvida sem derrubar o scheduler |
| `WebhookFanoutServiceTest` | unitário (Mockito) | Fan-out por assinatura ativa, filtro por tipo de evento, deduplicação, broadcast SSE |
| `WebhookDeliveryServiceTest` | unitário (Mockito) | Assinatura HMAC de saída, backoff exponencial (5s → 10s), DLQ na última tentativa, Circuit Breaker abrindo e falhando rápido sem chamar o assinante, **secret corrompido vira falha com backoff/DLQ** e **assinatura inativa gera DEAD_LETTER + aviso na DLQ** |
| `WebhookOpsServiceTest` | unitário (Mockito) | Estatísticas de entregas (merchant x admin global, taxa de sucesso, zero entregas) e replay em lote de `DEAD_LETTER` (reset de status/tentativas, publicação de cada ID, consulta global para admin, nada a reenviar → 0) |
| `PixGatewayFlowIntegrationTest` | integração (23 cenários) | Idempotência (replay, 422, 400, 401) e **corrida de 2 requisições concorrentes com a mesma chave**; fluxo PSP → PAID → carteira → webhook assinado; eventos duplicados/concorrentes ignorados; valor divergente; reembolso total idempotente; **reembolsos parciais cumulativos com webhooks assinados, excesso (`422`) e idempotência por valor**; **corrida de 2 reembolsos parciais de 6000 em cobrança de 10000 (só um vence)**; **endpoint de QR Code PNG (dono, tamanho, 404/401)**; **estatísticas + replay em lote de DEAD_LETTER**; **API keys M2M (criação, uso via `X-API-Key` em cobrança, `401` inválida, `404` cross-merchant, revogação imediata, listagem sem segredo)**; **API keys com escopo (leitura permitida, escrita/`api-keys`/`webhooks` negados com `403 INSUFFICIENT_SCOPE` + `details`, escopo desconhecido `400`, `lastUsedAt` preenchido, expiração forçada → `401`)**; **`/actuator/metrics` restrito a ADMIN (anônimo `401`, merchant `403`, admin `200`) e health público**; **request id ecoado/gerado/sanitizado**; **webhook assinado `charge.expired`**; **corrida de 4 saques concorrentes sem saldo negativo**; reembolso recusado após saque (`INSUFFICIENT_FUNDS`); retries → `DEAD_LETTER` → replay; assinatura/timestamp inválidos (incluindo timestamp overflow); **registro com pixKey inválida (`400`) e e-mail duplicado (`409`)**; **expição de cobrança**; **isolamento entre merchants**; **conciliação carteira × ledger**; **secret de webhook cifrado em repouso + rotação**; **retenção/cleanup (idempotency, outbox e eventos PSP)**; **stream SSE real** recebendo `charge.updated` |
| `CircuitBreakerIntegrationTest` | integração | Assinante respondendo 503: circuito abre com 2 chamadas e as 3 tentativas seguintes falham rápido, sem HTTP |
| `RateLimitIntegrationTest` | integração | Limite por merchant, headers `X-RateLimit-*`, `429` + `Retry-After`, buckets isolados |
| `PixGatewayContainersIT` | integração (Testcontainers) | Fluxo completo com **PostgreSQL + Redis + RabbitMQ reais** (migrações Flyway incluindo `V2__partial_refunds.sql`, `V3__api_keys.sql` e `V4__api_key_scopes_expiry.sql`, ciclo de vida de API key com escopo via `X-API-Key` — leitura permitida, escrita `403`, revogação `401`, outbox `SKIP LOCKED`, idempotência no Redis, filas/DLQ do RabbitMQ com dead-letter exchange, secret cifrado, reembolso parcial + total, QR Code, stats e conciliação) |

### Testes de carga (k6)

O script [`load-tests/pix-flow.js`](load-tests/pix-flow.js) exercita o fluxo completo (criação idempotente com replay a cada 4 iterações, confirmação PSP assíncrona e leitura da cobrança) com 50 VUs em rampa, usando um pool de 60 merchants criados no `setup`. Como o `setup` faz 120 requisições de auth em segundos (limite padrão por IP: 20/min) e a carga sustentada passa de 120 req/min por merchant, **suba o gateway com os limites relaxados** para o teste de carga:

```bash
# com o Docker Compose (variáveis repassadas ao container pelo compose):
APP_RATELIMIT_AUTHCAPACITY=1000 APP_RATELIMIT_CAPACITY=100000 docker compose up -d --build
k6 run load-tests/pix-flow.js
# ou contra um gateway local: BASE_URL=http://localhost:8080 k6 run load-tests/pix-flow.js
```

As variáveis `APP_RATELIMIT_AUTHCAPACITY` e `APP_RATELIMIT_CAPACITY` são o binding relaxado de `app.rate-limit.auth-capacity` e `app.rate-limit.capacity` (se o `setup` criar menos merchants que o pool, o script emite um aviso). Thresholds: `http_req_failed < 1%`, `p95 < 1s`, `p99 < 2s`, `checks > 99%`.

---

## Configuração

Principais propriedades (`application.properties`):

```properties
spring.threads.virtual.enabled=true      # Virtual Threads (Java 21)
app.messaging.mode=local                 # local | rabbit          (docker = rabbit)
app.redis.enabled=false                  # true no profile docker

app.security.webhook-secret-key=...      # passphrase (>=16 chars) -> chave AES-256-GCM dos secrets de webhook
app.jwt.secret=...                       # HS256, mínimo 32 bytes
app.jwt.expiration=1h
app.psp.webhook-secret=...               # HMAC dos webhooks do PSP
app.psp.timestamp-tolerance=5m

app.idempotency.ttl=24h                  # retenção da resposta idempotente
app.idempotency.lock-ttl=30s             # TTL do lock distribuído
app.idempotency.wait-timeout=3s          # espera por requisição concorrente

app.rate-limit.enabled=true
app.rate-limit.capacity=120              # requisições por janela por merchant
app.rate-limit.window=60s
app.rate-limit.auth-capacity=20          # por IP em /api/v1/auth/**
app.rate-limit.trust-forwarded-for=false # true só atrás de proxy confiável (X-Forwarded-For é forjável)

app.webhooks.max-attempts=5
app.webhooks.retry-base-delay=5s         # backoff exponencial: 5s, 10s, 20s, 40s...
app.webhooks.retry-max-delay=10m
app.webhooks.visibility-timeout=60s      # claim de entrega (recuperação de worker morto)
app.webhooks.circuit-breaker.failure-rate-threshold=50
app.webhooks.circuit-breaker.wait-duration-in-open-state=30s

app.retention.enabled=true               # limpeza agendada de idempotency keys expiradas + outbox processada
app.retention.interval-ms=3600000
app.retention.processed-outbox-retention=7d

app.demo.enabled=true                    # seed + endpoints /api/v1/demo/**
```

Perfis Spring:

- **default**: H2 (modo PostgreSQL) + idempotência/rate-limit in-memory + `LocalMessageBus` (virtual threads). Zero dependências externas.
- **docker**: PostgreSQL + Redis + RabbitMQ (`application-docker.properties`).
- **test**: H2 isolado por contexto, intervalos curtos de scheduler/backoff, rate limit alto (exceto no teste dedicado).

---

## Estrutura do projeto

```text
src/main/java/com/crubellati/pixgateway/
├── PixGatewayApplication.java
├── common/            ApiException, HmacUtils, OptimisticRetry, PageResponse
├── config/            AppProperties, CoreConfig (Clock + OpenAPI), SecurityConfig, DemoDataSeeder
├── domain/            Merchant, ApiKey, Wallet, LedgerEntry, Charge, OutboxEvent,
│                      WebhookSubscription, WebhookDelivery, IdempotencyRecord, PspWebhookEvent
├── messaging/         MessageBus, LocalMessageBus, RabbitMessageBus, RabbitConfig,
│                      RabbitQueueListeners, LocalMessagingConfig, PixQueueHandlers, QueueNames
├── repository/        Spring Data JPA repositories (inclui outbox FOR UPDATE SKIP LOCKED e cleanup)
├── security/          AuthenticatedMerchant (JWT), JwtAuthenticationFilter (JWT + X-API-Key), ApiKeyScopeFilter,
│                      ApiScopes (escopos de menor privilégio), RateLimitFilter,
│                      RateLimiter (+ Redis / in-memory), SecretCipher (AES-256-GCM), AuthPrincipal
├── service/           AuthService, ApiKeyService, ChargeService, WalletService, IdempotencyService,
│                      PixPayloadBuilder, QrCodeService, PspWebhookService, PspWebhookProcessor,
│                      OutboxPublisher, OutboxEvents, WebhookFanoutService, WebhookService, WebhookOpsService,
│                      WebhookDeliveryService, WebhookRetryScheduler, WebhookCircuitBreakers,
│                      JdkWebhookHttpClient, ChargeEventBroadcaster, DemoWebhookSink, RetentionScheduler
├── store/             IdempotencyStore (+ Redis / in-memory)
└── web/               Controllers REST + DTOs + ApiExceptionHandler + RequestIdFilter
src/main/resources/
├── application.properties / application-docker.properties
├── db/migration/V1__init_schema.sql · V2__partial_refunds.sql · V3__api_keys.sql · V4__api_key_scopes_expiry.sql   (Flyway)
└── static/index.html                     (dashboard)
src/test/java/...                         testes unitários, integração e Testcontainers
load-tests/pix-flow.js                    teste de carga k6
Dockerfile · docker-compose.yml · .github/workflows/{ci,docker-publish}.yml · LICENSE
```

---

## Decisões de arquitetura e trade-offs

- **Outbox transacional em vez de publicar direto na fila**: garante que o evento de pagamento nunca se perca se o broker estiver indisponível. O custo é entrega *at-least-once*; por isso o fan-out e a entrega são idempotentes (unique `(event_id, subscription_id)` e claim com `@Version`).
- **Idempotência em duas camadas (Redis + banco)**: Redis dá velocidade e o lock distribuído `SET NX`; a tabela `idempotency_keys` garante durabilidade mesmo com restart/expiração do cache. O corpo da requisição é resumido em SHA-256 — reutilizar a chave com outro payload é rejeitado (`422`).
- **Optimistic locking (`@Version`) em vez de `SELECT ... FOR UPDATE`**: menos contenção em leituras e o conflito é tratado com retry + reavaliação da regra de negócio (ex.: saldo). O `CHECK (balance_cents >= 0)` é a última linha de defesa no banco.
- **Circuit Breaker por URL de assinante**: um receptor fora do ar não consome workers nem degrada os demais merchants. Depois do tempo em `OPEN`, chamadas de teste em `HALF_OPEN` recuperam o fluxo automaticamente.
- **`nextAttemptAt` + visibility timeout**: o worker marca a entrega como "em processamento" por um tempo de visibilidade usando o próprio campo, sem estados extras; se o worker morrer, o scheduler republica a entrega órfã.
- **Perfil default sem infraestrutura externa**: qualquer pessoa (ou avaliador) roda o projeto com `mvn spring-boot:run` e vê todo o fluxo funcionando; o perfil `docker` usa a stack real com o mesmo código de negócio.
- **Segurança de webhooks**: assinatura sobre `timestamp + "." + corpo` (evita replay de payload e permite tolerância de relógio), comparação em tempo constante e secret do merchant exibido apenas na criação/rotação.
- **Segredos cifrados em repouso**: o secret HMAC nunca é gravado em texto puro; usa-se AES-256-GCM com IV aleatório por valor e chave derivada da passphrase configurada (`SecretCipher`). A rotação de secret é uma operação de primeira classe (`rotate-secret`) e o novo valor vale imediatamente para as próximas tentativas de entrega.
- **Outbox escalável horizontalmente**: `SELECT ... FOR UPDATE SKIP LOCKED` permite que várias instâncias do gateway façam poll na mesma tabela sem duplicar trabalho; a publicação e a marcação de `processed_at` acontecem na mesma transação (um ciclo que falha sofre rollback e é repetido).
- **Conciliação e retenção**: a carteira é apenas o saldo corrente; o ledger é a fonte contábil — o endpoint de conciliação prova a igualdade `saldo = Σ créditos − Σ débitos`. O `RetentionScheduler` limpa idempotency keys expiradas e eventos de outbox já processados.
- **Escopos de API key e modelo de autorização**: cada chave carrega o próprio conjunto de escopos e `apiKeyId` no `AuthPrincipal`; o `ApiKeyScopeFilter` (depois do rate limit) resolve o escopo exigido por método+rota e responde `403 INSUFFICIENT_SCOPE` com `requiredScope`/`grantedScopes`. Rotas não mapeadas exigem `*` (fail-safe), JWT nunca é limitado por escopo e chaves antigas (`scopes IS NULL`) passam a valer como `*` para compatibilidade. `lastUsedAt` é atualizado no máximo 1×/min para auditar uso sem escrever no banco a cada requisição.
- **Perímetro de segurança**: `GET /actuator/metrics` exige role `ADMIN` (health/info/prometheus seguem públicos), qualquer rota fora da allowlist é negada (`denyAll`) e o rate limit por IP usa `getRemoteAddr()` por padrão — confiar em `X-Forwarded-For` é opt-in (`app.rate-limit.trust-forwarded-for=true`), evitando bypass por header forjado.
- **Trade-offs conhecidos / limitações**: API keys têm escopos e expiração opcional, mas não têm rotação automática nem fluxo de aprovação; o contador de rate limit é de janela fixa (permite rajada na virada da janela); o rate limit por IP em `/api/v1/auth/**` só usa `X-Forwarded-For` com `app.rate-limit.trust-forwarded-for=true` (habilite apenas atrás de proxy confiável); **URLs de webhook não bloqueiam destinos privados/loopback** (necessário para o sink de demonstração em `localhost`) — em produção, restrinja destinos/egress por allowlist ou rede; a passphrase de cifragem vem de variável de ambiente (em produção o ideal é KMS/Vault com rotação de chaves); a chave de idempotência é gravada logo após a transação de negócio (janela mínima de crash entre o commit e o registro da resposta); reembolsos parciais são cumulativos mas não há estorno de valores já sacados (o reembolso retorna `INSUFFICIENT_FUNDS` e a cobrança permanece como está); o saque Pix é simulado (não há chamada a um PSP real); não há tracing distribuído (OpenTelemetry) nem frontend SPA separado (o dashboard é um único HTML servido pelo próprio Spring Boot).

---

## Próximos passos

- [ ] Integração real com um PSP (Efí, Asaas, PagBank) e conciliação por `endToEndId`
- [ ] OpenTelemetry (traces ponta a ponta API → broker → worker)
- [ ] Frontend Angular/React consumindo a API (o dashboard atual é um HTML único sem build)
- [ ] Rate limit por janela deslizante / token bucket no Redis (hoje é janela fixa e permite rajada na virada)
- [ ] Allowlist de egress para URLs de webhook (hoje o sink de demonstração em loopback é permitido)
- [ ] Rotação da chave de cifragem dos secrets com KMS/Vault e re-cifragem em lote

> Já entregues: escopos/expiração/`lastUsedAt` de API keys, `charge.expired` via outbox + webhook assinado + SSE, `X-Request-Id` + MDC, reembolsos parciais cumulativos, QR Code PNG, estatísticas + replay em lote de `DEAD_LETTER`, secrets de webhook cifrados com AES-256-GCM + rotação, `FOR UPDATE SKIP LOCKED` no outbox, retenção/cleanup, conciliação carteira × ledger, teste de carga k6, CI/CD com Testcontainers, JaCoCo e imagem no GHCR.

---

## Licença

MIT — veja [LICENSE](LICENSE).
