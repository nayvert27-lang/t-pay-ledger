# T-Pay Ledger

Отказоустойчивый backend для **платежей, двойной записи (double-entry ledger), кешбэка и антифрода** с веб-интерфейсом, не требующим сборки.

**Стек:** Java 21 · Spring Boot 3.3 · PostgreSQL 16 + Flyway · Redis · Apache Kafka (Redpanda в Compose) · Spring Security + JWT · Springdoc OpenAPI · Micrometer/Prometheus · Testcontainers

## Быстрый старт

```bash
make up          # приложение + PostgreSQL + Redis + Redpanda (Kafka API) + Prometheus
```

| Что | Где |
|---|---|
| Веб-интерфейс | <http://localhost:8080> (кнопки **Continue as Alex / Maria / Merchant**) |
| Swagger UI | <http://localhost:8080/swagger-ui.html> |
| Метрики Prometheus | <http://localhost:8080/actuator/prometheus> · UI Prometheus <http://localhost:9090> |

```bash
make test        # интеграционные тесты (нужны локальные JDK 21 + Maven + Docker)
make test-docker # то же, но Maven запускается в контейнере с Java 21 (нужен только Docker)
make down        # остановить и удалить тома
```

При старте создаются демо-пользователи (`app.demo.enabled`): **Alex** (50 000 RUB), **Maria** (10 000 RUB) и **Merchant** (владеет мерчант-счётом `TECH`, поэтому в его ленте видны входящие платежи). Пароль у всех троих: `demo1234`.

> PostgreSQL и Redis не публикуются на порты хоста: приложение обращается к ним по сети Compose. Если нужен доступ с хоста, добавьте `ports` в `docker-compose.yml`.

## Архитектура

```mermaid
flowchart LR
    UI[Браузер<br/>Tailwind + Alpine] -->|JWT + Idempotency-Key| API
    subgraph App[Spring Boot]
        API[REST-контроллеры] --> IDEM[Idempotency-фильтр]
        IDEM --> LEDGER[LedgerService<br/>упорядоченные блокировки строк]
        POLL[Outbox-поллер<br/>@Scheduled]
        CONS[Kafka-консьюмер<br/>кешбэк + антифрод]
    end
    IDEM <-->|SETNX / replay| REDIS[(Redis)]
    LEDGER -->|одна транзакция БД:<br/>транзакция + 2 проводки + запись outbox| PG[(PostgreSQL)]
    POLL -->|FOR UPDATE SKIP LOCKED| PG
    POLL -->|transactions.completed| KAFKA{{Kafka}}
    KAFKA --> CONS
    CONS -->|кешбэк / FRAUD_ALERT<br/>дедупликация через processed_events| PG
    CONS <-->|окно скорости + флаг блокировки| REDIS
    API -.->|предварительная проверка блокировки, 423| REDIS
    PROM[Prometheus] -->|scrape| App
```

### Жизненный цикл платежа

```mermaid
sequenceDiagram
    participant C as Клиент
    participant F as Idempotency-фильтр
    participant L as LedgerService
    participant DB as PostgreSQL
    participant P as Outbox-поллер
    participant K as Kafka
    participant W as Консьюмер
    C->>F: POST /payments (Idempotency-Key: K)
    F->>F: SETNX idem:user:K (IN_PROGRESS)
    F->>L: обработчик
    L->>DB: BEGIN
    L->>DB: SELECT ... FOR UPDATE (счета по возрастанию id)
    L->>DB: INSERT транзакция, DEBIT + CREDIT проводки, запись outbox
    L->>DB: COMMIT (отложенный триггер проверяет debits = credits)
    L-->>F: 201 {transaction, balanceAfter}
    F->>F: сохранить ответ COMPLETED (24 ч)
    F-->>C: 201
    P->>DB: заблокировать PENDING-записи outbox (SKIP LOCKED)
    P->>K: publish transactions.completed (acks=all)
    P->>DB: пометить PUBLISHED
    K->>W: событие
    W->>DB: INSERT processed_events (дедупликация) + кешбэк (пул -> плательщик)
```

### Модель данных

| Таблица | Назначение |
|---|---|
| `accounts` | Счета `USER`, `MERCHANT` (по одному на категорию) и `SYSTEM` (шлюз пополнений, пул кешбэка). `balance NUMERIC(19,2)`, `@Version`, `CHECK (type='SYSTEM' OR balance >= 0)` |
| `transactions` | Бизнес-заголовок: `TRANSFER`, `PAYMENT`, `TOP_UP`, `CASHBACK`, `FRAUD_ALERT`; уникальный `(initiator_id, idempotency_key)` |
| `ledger_entries` | Неизменяемые проводки `DEBIT` / `CREDIT` с `balance_after`. UPDATE/DELETE запрещены триггером |
| `outbox_events` | Transactional outbox, частичный индекс по `PENDING` |
| `processed_events` | Дедупликация на стороне консьюмера |

Деньги не появляются из воздуха: пополнение — это `DEBIT шлюз / CREDIT пользователь`, кешбэк — `DEBIT пул кешбэка / CREDIT пользователь`. Сумма всех балансов всегда ровно 0, и тесты это проверяют.

## Как исключаются дедлоки и отрицательные балансы

Каждый перевод затрагивает две строки счетов. Два встречных перевода (A→B и B→A), которые блокируют сначала «откуда», затем «куда», образуют классический цикл ожидания:

```
T1: lock A ──► ждёт B          T2: lock B ──► ждёт A      => дедлок
```

Поэтому `LedgerService.post` **всегда блокирует счета в порядке возрастания UUID** через `SELECT ... FOR UPDATE`, независимо от направления перевода. Глобальный порядок захвата блокировок исключает циклы.

Уровни защиты от овердрафта:

1. **Пессимистическая блокировка строки** сериализует записи по счёту; проверка баланса выполняется на заблокированной актуальной строке. Изоляция — `READ_COMMITTED`: после ожидания блокировки PostgreSQL перечитывает последнюю закоммиченную версию строки, поэтому ожидающий видит реальный баланс. (`REPEATABLE_READ`/`SERIALIZABLE` при такой конкуренции обрывали бы ожидающих ошибками сериализации и требовали бы цикла повторов.)
2. **Оптимистическая блокировка** (`@Version`) в `Account` ловит любой будущий путь кода, забывший о пессимистической блокировке.
3. **Ограничение БД** `CHECK (type = 'SYSTEM' OR balance >= 0)` делает отрицательный баланс невозможным, даже если приложение ошибается.
4. **Отложенный constraint-триггер** при `COMMIT` проверяет, что дебеты и кредиты каждой транзакции равны.

Для поиска счетов используются скалярные проекции (`findIdByAccountNumber`, `findMerchantId`), чтобы `Account` не попадал в кеш персистентного контекста до блокирующего чтения.

Компромисс: счета мерчантов и системные счета — «горячие» строки; все платежи в `SUPERMARKETS` сериализуются на одной строке. В продакшене баланс мерчанта шардируют или ведут в субкниге с последующей агрегацией.

## Идемпотентность

Передавайте заголовок `Idempotency-Key` в `POST /transfers`, `/payments` и `/accounts/top-up`.

| Ситуация | Результат |
|---|---|
| Первый запрос | Выполняется, ответ хранится в Redis 24 ч |
| Тот же ключ, тот же payload | Сохранённый ответ возвращается с `Idempotent-Replayed: true`; повторной проводки нет |
| Тот же ключ, другой payload | `422 IDEMPOTENCY_KEY_REUSED` (несовпадение SHA-256 payload) |
| Тот же ключ, пока первый запрос ещё выполняется | `409 REQUEST_IN_PROGRESS` + `Retry-After` |
| Первая попытка завершилась ошибкой (4xx/5xx) | Ключ освобождается: деньги не двигались, запрос можно повторить |
| Redis недоступен | `503`: безопаснее отказать, чем рисковать двойным списанием |

Ключи привязаны к пользователю (`idem:<userId>:<key>`). Уникальный индекс `(initiator_id, idempotency_key)` делает exactly-once гарантией самой БД, даже если Redis сброшен.

В интерфейсе: выполните любой платёж и нажмите **Simulate Duplicate Retry** — будет отправлен тот же запрос с тем же ключом, и вы увидите, что вернулась та же транзакция, а баланс не изменился.

## Transactional outbox, Kafka, кешбэк и антифрод

* Платёж и строка `outbox_events` пишутся **в одной транзакции БД**: не бывает ситуации «деньги ушли, событие потеряно» или «событие отправлено, платёж откатился».
* `OutboxPublisher` опрашивает `PENDING`-записи через `FOR UPDATE SKIP LOCKED` (безопасно для нескольких экземпляров), отправляет с `acks=all` и идемпотентным продюсером, затем помечает `PUBLISHED`. Доставка **at-least-once**.
* Консьюмер записывает id события в `processed_events` **в той же транзакции**, что и свои эффекты, поэтому повторная доставка ничего не меняет. «Ядовитые» сообщения повторяются 3 раза и уходят в `transactions.completed.DLT`.
* **Кешбэк:** события `PAYMENT` начисляют `5%` (`SUPERMARKETS`, `TAXI`) или `1%` (по умолчанию) с округлением вниз до копейки отдельной транзакцией `CASHBACK` (`DEBIT` пул кешбэка, `CREDIT` плательщик).
* **Антифрод (правило скорости):** события `TRANSFER` попадают в скользящее окно в Redis по отправителю. Более 5 переводов за 60 с ⇒ перевод помечается `FLAGGED`, создаётся один `FRAUD_ALERT`, отправитель блокируется на 60 с (`423 ACCOUNT_BLOCKED` на последующие переводы и платежи).

> Детекция асинхронная, поэтому перевод, пересёкший порог, уже выполнен; правило помечает его и останавливает всё последующее. Если нужно остановить и сам этот перевод, сделайте проверку синхронной (например, счётчик в Redis в пути запроса). Лимиты настраиваются в `app.fraud.*`.

## Шпаргалка по API

Все эндпоинты `/api/v1/**`, кроме `/auth/**`, требуют `Authorization: Bearer <jwt>`.

```bash
# 1) вход одним запросом под демо-пользователем (или POST /api/v1/auth/register / /login)
ALEX=$(curl -s localhost:8080/api/v1/auth/demo-login -H 'Content-Type: application/json' -d '{"username":"Alex"}')
TOKEN=$(echo "$ALEX" | python3 -c 'import sys,json; print(json.load(sys.stdin)["token"])')
ALEX_ACCOUNT=$(echo "$ALEX" | python3 -c 'import sys,json; print(json.load(sys.stdin)["accountId"])')
MARIA_NUMBER=$(curl -s localhost:8080/api/v1/accounts/recipients -H "Authorization: Bearer $TOKEN" \
  | python3 -c 'import sys,json; print([r for r in json.load(sys.stdin) if r["name"]=="Maria"][0]["accountNumber"])')

# 2) пополнение
curl -s localhost:8080/api/v1/accounts/top-up \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $(uuidgen)" -d '{"amount": 5000}'

# 3) P2P-перевод: выполните дважды с ОДНИМ ключом и увидите Idempotent-Replayed: true
KEY=$(uuidgen)
for i in 1 2; do
  curl -si localhost:8080/api/v1/transfers \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
    -d "{\"toAccountNumber\":\"$MARIA_NUMBER\",\"amount\":250.00,\"description\":\"lunch\"}" | grep -iE '^HTTP|idempotent|"id"'
done

# 4) платёж мерчанту (кешбэк 5% придёт асинхронно через Kafka)
curl -s localhost:8080/api/v1/payments \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
  -d '{"category":"SUPERMARKETS","amount":1000.00}'

# 5) постраничная лента проводок
curl -s "localhost:8080/api/v1/accounts/$ALEX_ACCOUNT/transactions?page=0&size=10" -H "Authorization: Bearer $TOKEN"
```

| Метод | Путь | Примечания |
|---|---|---|
| POST | `/api/v1/auth/register` · `/login` · `/demo-login` | публичные |
| GET | `/api/v1/accounts/me` | баланс и номер счёта |
| POST | `/api/v1/accounts/top-up` | `Idempotency-Key` |
| POST | `/api/v1/transfers` | `Idempotency-Key`, `423` при блокировке |
| POST | `/api/v1/payments` | категории `SUPERMARKETS`, `CAFES`, `TAXI`, `TECH` |
| GET | `/api/v1/accounts/{id}/transactions?page&size` | только владелец, сначала новые |

Формат ошибки: `{"error":"INSUFFICIENT_FUNDS","message":"…","timestamp":"…"}`. Статусы: `400` валидация, `401` нет/неверный токен, `403` чужой счёт, `404`, `409` конфликт / запрос выполняется, `422` недостаточно средств или повторное использование ключа, `423` блокировка антифродом.

## Тесты (Testcontainers: настоящие PostgreSQL, Redis и Kafka)

| Тест | Что доказывает |
|---|---|
| `ConcurrentTransferStressTest` | 50 потоков (`ExecutorService` + `CountDownLatch`) тратят со счёта в 1000 RUB по 30 RUB: успешны ровно 33, 17 отклонены, итоговый баланс 10.00, отрицательных нет, debits = credits. Плюс 100 встречных переводов A↔B завершаются без жертв дедлока |
| `IdempotencyReplayTest` | Повтор возвращает сохранённый ответ и проводит деньги один раз; другой payload → 422; неудачные запросы освобождают ключ; 10 параллельных запросов с одним ключом проводятся ровно один раз; ключ на уровне БД работает без Redis; проверки аутентификации и владения |
| `CashbackAndFraudKafkaTest` | Сквозной путь через outbox и Kafka: кешбэк 5%/1% отдельными `CREDIT`-проводками, повторно доставленные события ничего не меняют, правило скорости создаёт `FRAUD_ALERT` + `FLAGGED` и возвращает `423` |

После каждой нагрузки тесты проверяют глобальные инварианты: нет отрицательных балансов клиентов, сумма всех балансов равна 0, каждая транзакция сбалансирована, каждый баланс равен сумме своих проводок.

## Структура проекта

```
src/main/java/dev/tpay/ledger
  config/       типизированные настройки, топики Kafka + DLT, OpenAPI
  domain/       JPA-сущности (Account @Version, LedgerEntry, OutboxEvent …)
  repo/         репозитории Spring Data (FOR UPDATE, SKIP LOCKED)
  service/      LedgerService, FraudService, AuthService, запрос истории, демо-данные
  idempotency/  фильтр Idempotency-Key на Redis
  outbox/       плановая отправка outbox -> Kafka
  messaging/    Kafka-консьюмер и обработчик событий (кешбэк, правило скорости)
  security/     JWT, цепочка фильтров
  web/          контроллеры, DTO, маппинг ошибок
src/main/resources/db/migration   V1 схема · V2 индексы · V3 справочные счета · V4 триггеры целостности
src/main/resources/static         index.html + app.js (Tailwind CDN + Alpine.js, без сборки)
```

Пагинация использует составной индекс `ledger_entries (account_id, created_at DESC, transaction_id DESC)`: страница читается упорядоченным сканированием индекса без сортировки.

## Заметки для продакшена

Это проект масштаба портфолио. Перед работой с реальными деньгами: смените `JWT_SECRET`, закройте `/actuator/prometheus`, добавьте rate limiting и refresh-токены, отключите демо-данные (`DEMO_ENABLED=false`), запускайте Kafka с репликацией ≥ 3 и замените встроенный `@Scheduled`-поллер на CDC (например, Debezium), если пропускной способности опроса станет мало.
