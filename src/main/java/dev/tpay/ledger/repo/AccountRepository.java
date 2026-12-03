package dev.tpay.ledger.repo;

import dev.tpay.ledger.domain.Account;
import dev.tpay.ledger.domain.MerchantCategory;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    /** {@code SELECT ... FOR UPDATE}. Callers MUST acquire several locks in ascending id order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") UUID id);

    Optional<Account> findByOwnerUserId(UUID ownerUserId);

    // Scalar projections on purpose: they never put an Account into the persistence context,
    // so a later FOR UPDATE load can never be answered with a stale cached balance.
    @Query("select a.id from Account a where a.accountNumber = :number")
    Optional<UUID> findIdByAccountNumber(@Param("number") String number);

    @Query("select a.id from Account a where a.type = dev.tpay.ledger.domain.AccountType.MERCHANT "
            + "and a.category = :category")
    Optional<UUID> findMerchantId(@Param("category") MerchantCategory category);

    @Query("select a from Account a where a.ownerUserId in (select u.id from AppUser u where u.demo = true) "
            + "and a.ownerUserId <> :me order by a.name")
    List<Account> findDemoRecipients(@Param("me") UUID me);
}
