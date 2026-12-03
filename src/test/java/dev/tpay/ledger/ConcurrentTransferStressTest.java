package dev.tpay.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tpay.ledger.service.LedgerService;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Drives the ledger service directly from many threads, against a real PostgreSQL. */
class ConcurrentTransferStressTest extends AbstractIntegrationTest {

    @Autowired LedgerService ledger;

    @Test
    void fiftyConcurrentTransfersFromOneAccount_neverOverdraw_andLedgerStaysBalanced() throws Exception {
        TestUser sender = newUser("stress_from", "1000.00");
        TestUser receiver = newUser("stress_to", null);

        final int threads = 50;
        final BigDecimal each = new BigDecimal("30.00");   // 1000 / 30 => exactly 33 can succeed

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> unexpected = new ConcurrentLinkedQueue<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    ledger.transfer(sender.userId(), sender.accountId(), receiver.accountNumber(), each, "stress", null);
                    succeeded.incrementAndGet();
                } catch (dev.tpay.ledger.error.ApiException e) {
                    if ("INSUFFICIENT_FUNDS".equals(e.getCode())) {
                        rejected.incrementAndGet();
                    } else {
                        unexpected.add(e);
                    }
                } catch (Throwable t) {
                    unexpected.add(t);
                } finally {
                    done.countDown();
                }
            });
        }
        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
        start.countDown();   // release all 50 threads at the same instant
        assertThat(done.await(60, TimeUnit.SECONDS)).as("no deadlock / hang").isTrue();
        pool.shutdownNow();

        assertThat(unexpected).as("only INSUFFICIENT_FUNDS rejections are acceptable").isEmpty();
        assertThat(succeeded.get()).isEqualTo(33);
        assertThat(rejected.get()).isEqualTo(17);
        assertThat(balanceOf(sender.accountId())).isEqualByComparingTo("10.00");
        assertThat(balanceOf(receiver.accountId())).isEqualByComparingTo("990.00");

        // Exact double-entry sums for this account pair.
        BigDecimal debited = jdbc.queryForObject(
                "select coalesce(sum(amount),0) from ledger_entries where account_id = ? and direction = 'DEBIT'",
                BigDecimal.class, sender.accountId());
        BigDecimal credited = jdbc.queryForObject(
                "select coalesce(sum(amount),0) from ledger_entries where account_id = ? and direction = 'CREDIT'",
                BigDecimal.class, receiver.accountId());
        assertThat(debited).isEqualByComparingTo("990.00");
        assertThat(credited).isEqualByComparingTo("990.00");

        assertLedgerInvariants();
    }

    @Test
    void opposingTransfersBetweenTwoAccounts_doNotDeadlock() throws Exception {
        TestUser a = newUser("cross_a", "1000.00");
        TestUser b = newUser("cross_b", "1000.00");

        final int threads = 100;   // 50 x A->B and 50 x B->A, the classic lock-order inversion
        final BigDecimal amount = new BigDecimal("10.00");
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            final boolean forward = i % 2 == 0;
            pool.submit(() -> {
                try {
                    start.await();
                    TestUser from = forward ? a : b;
                    TestUser to = forward ? b : a;
                    ledger.transfer(from.userId(), from.accountId(), to.accountNumber(), amount, "cross", null);
                } catch (Throwable t) {
                    failures.add(t);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        List<String> errors = failures.stream().map(Throwable::toString).toList();
        assertThat(errors).as("deterministic lock ordering => no deadlock victims").isEmpty();
        assertThat(balanceOf(a.accountId())).isEqualByComparingTo("1000.00");
        assertThat(balanceOf(b.accountId())).isEqualByComparingTo("1000.00");
        assertLedgerInvariants();
    }
}
