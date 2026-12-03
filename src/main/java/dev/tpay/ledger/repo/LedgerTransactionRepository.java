package dev.tpay.ledger.repo;

import dev.tpay.ledger.domain.LedgerTransaction;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LedgerTransactionRepository extends JpaRepository<LedgerTransaction, UUID> {

    Optional<LedgerTransaction> findByInitiatorIdAndIdempotencyKey(UUID initiatorId, String idempotencyKey);
}
