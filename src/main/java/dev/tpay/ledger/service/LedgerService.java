package dev.tpay.ledger.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tpay.ledger.config.AppProperties;
import dev.tpay.ledger.domain.Account;
import dev.tpay.ledger.domain.Direction;
import dev.tpay.ledger.domain.LedgerEntry;
import dev.tpay.ledger.domain.LedgerTransaction;
import dev.tpay.ledger.domain.MerchantCategory;
import dev.tpay.ledger.domain.OutboxEvent;
import dev.tpay.ledger.domain.TxStatus;
import dev.tpay.ledger.domain.TxType;
import dev.tpay.ledger.error.ApiException;
import dev.tpay.ledger.messaging.TransactionEvent;
import dev.tpay.ledger.repo.AccountRepository;
import dev.tpay.ledger.repo.LedgerEntryRepository;
import dev.tpay.ledger.repo.LedgerTransactionRepository;
import dev.tpay.ledger.repo.OutboxEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The ledger core. Every money movement is one database transaction that
 * <ol>
 *   <li>locks both accounts with {@code SELECT ... FOR UPDATE} in ascending id order (no lock cycles, so no deadlocks),</li>
 *   <li>checks funds against the locked, current balance,</li>
 *   <li>writes the transaction header, a DEBIT and a CREDIT entry, and the outbox event atomically.</li>
 * </ol>
 * READ COMMITTED + explicit row locks: after a lock wait, PostgreSQL re-reads the latest committed row, so the
 * balance check always sees the true balance. (REPEATABLE READ/SERIALIZABLE would instead abort waiters with
 * serialization failures under this contention and need a retry loop.) The {@code version} column is an additional
 * optimistic guard, and the CHECK constraint on accounts.balance is the last line of defence.
 */
@Service
public class LedgerService {

    public static final UUID EXTERNAL_ACCOUNT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    public static final UUID CASHBACK_POOL_ACCOUNT_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final BigDecimal MAX_AMOUNT = new BigDecimal("10000000.00");

    private final AccountRepository accounts;
    private final LedgerTransactionRepository transactions;
    private final LedgerEntryRepository entries;
    private final OutboxEventRepository outbox;
    private final ObjectMapper mapper;
    private final AppProperties props;
    private final MeterRegistry meters;

    public LedgerService(AccountRepository accounts, LedgerTransactionRepository transactions,
                         LedgerEntryRepository entries, OutboxEventRepository outbox, ObjectMapper mapper,
                         AppProperties props, MeterRegistry meters) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.entries = entries;
        this.outbox = outbox;
        this.mapper = mapper;
        this.props = props;
        this.meters = meters;
    }

    /** Outcome of a posting, from the point of view of the account that asked for it. */
    public record PostingResult(LedgerTransaction transaction, BigDecimal balanceAfter, boolean replayed) {}

    private record Posting(TxType type, UUID initiatorId, String idempotencyKey, UUID debitAccountId,
                           UUID creditAccountId, BigDecimal amount, String category, UUID referenceTxId,
                           String description, boolean emitEvent) {}

    private record Posted(LedgerTransaction transaction, Map<UUID, BigDecimal> balances) {}

    // ------------------------------------------------------------------ public operations

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 20)
    public PostingResult topUp(UUID userId, UUID accountId, BigDecimal amount, String idempotencyKey) {
        BigDecimal amt = normalize(amount);
        Optional<PostingResult> replay = replay(userId, idempotencyKey, accountId);
        if (replay.isPresent()) {
            return replay.get();
        }
        Posted posted = post(new Posting(TxType.TOP_UP, userId, idempotencyKey, EXTERNAL_ACCOUNT_ID, accountId,
                amt, null, null, "Top-up", true));
        return result(posted, accountId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 20)
    public PostingResult transfer(UUID userId, UUID fromAccountId, String toAccountNumber, BigDecimal amount,
                                  String description, String idempotencyKey) {
        BigDecimal amt = normalize(amount);
        Optional<PostingResult> replay = replay(userId, idempotencyKey, fromAccountId);
        if (replay.isPresent()) {
            return replay.get();
        }
        UUID toId = accounts.findIdByAccountNumber(toAccountNumber.trim())
                .orElseThrow(() -> ApiException.notFound("Recipient account not found"));
        if (toId.equals(fromAccountId)) {
            throw ApiException.badRequest("SELF_TRANSFER", "Cannot transfer to your own account");
        }
        if (toId.equals(EXTERNAL_ACCOUNT_ID) || toId.equals(CASHBACK_POOL_ACCOUNT_ID)) {
            throw ApiException.badRequest("INVALID_RECIPIENT", "Cannot transfer to a system account");
        }
        Posted posted = post(new Posting(TxType.TRANSFER, userId, idempotencyKey, fromAccountId, toId, amt, null,
                null, blankToNull(description), true));
        return result(posted, fromAccountId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 20)
    public PostingResult pay(UUID userId, UUID fromAccountId, MerchantCategory category, BigDecimal amount,
                             String description, String idempotencyKey) {
        BigDecimal amt = normalize(amount);
        Optional<PostingResult> replay = replay(userId, idempotencyKey, fromAccountId);
        if (replay.isPresent()) {
            return replay.get();
        }
        UUID merchantId = accounts.findMerchantId(category)
                .orElseThrow(() -> ApiException.notFound("No merchant for category " + category));
        if (merchantId.equals(fromAccountId)) {
            throw ApiException.badRequest("SELF_PAYMENT", "A merchant cannot pay itself");
        }
        Posted posted = post(new Posting(TxType.PAYMENT, userId, idempotencyKey, fromAccountId, merchantId, amt,
                category.name(), null, blankToNull(description), true));
        return result(posted, fromAccountId);
    }

    /** Credits cashback to the payer, funded by the cashback pool. Idempotent per payment. */
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 20)
    public LedgerTransaction cashback(UUID paymentTxId, UUID payerUserId, UUID payerAccountId, BigDecimal amount,
                                      String category, String description) {
        String key = "cashback:" + paymentTxId;
        Optional<LedgerTransaction> existing = transactions.findByInitiatorIdAndIdempotencyKey(payerUserId, key);
        if (existing.isPresent()) {
            return existing.get();
        }
        return post(new Posting(TxType.CASHBACK, payerUserId, key, CASHBACK_POOL_ACCOUNT_ID, payerAccountId,
                normalize(amount), category, paymentTxId, description, false)).transaction();
    }

    /** Records an anti-fraud alert. Moves no money, so it has no ledger entries. Idempotent per flagged transaction. */
    @Transactional
    public LedgerTransaction recordFraudAlert(UUID accountId, UUID userId, UUID flaggedTxId, BigDecimal amount,
                                              String description) {
        String key = "fraud:" + flaggedTxId;
        Optional<LedgerTransaction> existing = transactions.findByInitiatorIdAndIdempotencyKey(userId, key);
        if (existing.isPresent()) {
            return existing.get();
        }
        LedgerTransaction alert = new LedgerTransaction();
        alert.setType(TxType.FRAUD_ALERT);
        alert.setStatus(TxStatus.BLOCKED);
        alert.setAmount(amount);
        alert.setFromAccountId(accountId);
        alert.setReferenceTxId(flaggedTxId);
        alert.setInitiatorId(userId);
        alert.setIdempotencyKey(key);
        alert.setDescription(description);
        LedgerTransaction saved = transactions.save(alert);
        count("FRAUD_ALERT");
        return saved;
    }

    // ------------------------------------------------------------------ core posting

    private Posted post(Posting p) {
        // Deterministic global lock order => two opposite transfers (A->B and B->A) can never wait on each other.
        Map<UUID, Account> locked = new HashMap<>();
        for (UUID id : Stream.of(p.debitAccountId(), p.creditAccountId()).sorted().toList()) {
            locked.put(id, accounts.findByIdForUpdate(id)
                    .orElseThrow(() -> ApiException.notFound("Account not found")));
        }
        Account debit = locked.get(p.debitAccountId());
        Account credit = locked.get(p.creditAccountId());

        debit.debit(p.amount());   // throws INSUFFICIENT_FUNDS against the locked balance
        credit.credit(p.amount());

        LedgerTransaction tx = new LedgerTransaction();
        tx.setType(p.type());
        tx.setStatus(TxStatus.COMPLETED);
        tx.setAmount(p.amount());
        tx.setFromAccountId(debit.getId());
        tx.setToAccountId(credit.getId());
        tx.setCategory(p.category());
        tx.setReferenceTxId(p.referenceTxId());
        tx.setInitiatorId(p.initiatorId());
        tx.setIdempotencyKey(p.idempotencyKey());
        tx.setDescription(p.description());
        // Flush so the header row exists before the entries that reference it.
        tx = transactions.saveAndFlush(tx);

        entries.save(new LedgerEntry(tx.getId(), debit.getId(), Direction.DEBIT, p.amount(), debit.getBalance(),
                tx.getCreatedAt()));
        entries.save(new LedgerEntry(tx.getId(), credit.getId(), Direction.CREDIT, p.amount(), credit.getBalance(),
                tx.getCreatedAt()));

        if (p.emitEvent()) {
            // Same DB transaction as the money movement: either both are committed or neither is.
            outbox.save(toOutbox(tx, p.initiatorId()));
        }
        count(p.type().name());
        return new Posted(tx, Map.of(debit.getId(), debit.getBalance(), credit.getId(), credit.getBalance()));
    }

    private OutboxEvent toOutbox(LedgerTransaction tx, UUID initiatorUserId) {
        TransactionEvent event = new TransactionEvent(tx.getId(), tx.getId(), tx.getType().name(), tx.getAmount(),
                tx.getFromAccountId(), tx.getToAccountId(), initiatorUserId, tx.getCategory(), tx.getCreatedAt());
        try {
            return new OutboxEvent(tx.getId(), "TransactionCompleted", props.outbox().topic(),
                    tx.getFromAccountId().toString(), mapper.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise outbox event", e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private Optional<PostingResult> replay(UUID userId, String key, UUID viewerAccountId) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        return transactions.findByInitiatorIdAndIdempotencyKey(userId, key).map(tx -> {
            BigDecimal balanceAfter = entries.findByTransactionIdAndAccountId(tx.getId(), viewerAccountId)
                    .map(LedgerEntry::getBalanceAfter).orElse(null);
            return new PostingResult(tx, balanceAfter, true);
        });
    }

    private PostingResult result(Posted posted, UUID viewerAccountId) {
        return new PostingResult(posted.transaction(), posted.balances().get(viewerAccountId), false);
    }

    private static BigDecimal normalize(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Amount must be positive");
        }
        BigDecimal scaled;
        try {
            scaled = amount.setScale(2, java.math.RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Amount supports at most 2 decimal places");
        }
        if (scaled.compareTo(MAX_AMOUNT) > 0) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Amount exceeds the per-operation limit");
        }
        return scaled;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** Count only what actually committed. */
    private void count(String type) {
        Runnable inc = () -> meters.counter("ledger.transactions", "type", type).increment();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    inc.run();
                }
            });
        } else {
            inc.run();
        }
    }
}
