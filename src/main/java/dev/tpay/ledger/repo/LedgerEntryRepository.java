package dev.tpay.ledger.repo;

import dev.tpay.ledger.domain.LedgerEntry;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    Optional<LedgerEntry> findByTransactionIdAndAccountId(UUID transactionId, UUID accountId);
}
