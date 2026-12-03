package dev.tpay.ledger.service;

import dev.tpay.ledger.web.dto.FeedItem;
import dev.tpay.ledger.web.dto.PageResponse;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Paginated account feed: the account's ledger entries plus its fraud alerts (which move no money and therefore
 * have no entries). Each branch is ordered and limited on its own index before the merge, so a page costs
 * O(offset + size) index reads, not a sort of the whole history.
 */
@Service
public class TransactionHistoryService {

    private static final String FEED_SQL = """
            SELECT * FROM (
              (SELECT t.id AS transaction_id, t.type, t.status, le.direction, le.amount, le.balance_after,
                      t.description, t.category, cp.name AS counterparty, le.created_at
                 FROM ledger_entries le
                 JOIN transactions t ON t.id = le.transaction_id
                 LEFT JOIN accounts cp ON cp.id = CASE WHEN le.direction = 'DEBIT' THEN t.to_account_id
                                                       ELSE t.from_account_id END
                WHERE le.account_id = :account
                ORDER BY le.created_at DESC, le.transaction_id DESC
                LIMIT :window)
              UNION ALL
              (SELECT t.id, t.type, t.status, NULL::varchar, t.amount, NULL::numeric,
                      t.description, t.category, NULL::varchar, t.created_at
                 FROM transactions t
                WHERE t.type = 'FRAUD_ALERT' AND t.from_account_id = :account
                ORDER BY t.created_at DESC, t.id DESC
                LIMIT :window)
            ) feed
            ORDER BY created_at DESC, transaction_id DESC
            LIMIT :size OFFSET :offset
            """;

    private static final String COUNT_SQL = """
            SELECT (SELECT count(*) FROM ledger_entries WHERE account_id = :account)
                 + (SELECT count(*) FROM transactions WHERE type = 'FRAUD_ALERT' AND from_account_id = :account)
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public TransactionHistoryService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public PageResponse<FeedItem> history(UUID accountId, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        int offset = safePage * safeSize;

        var params = new MapSqlParameterSource()
                .addValue("account", accountId)
                .addValue("size", safeSize)
                .addValue("offset", offset)
                .addValue("window", offset + safeSize);

        List<FeedItem> items = jdbc.query(FEED_SQL, params, (rs, i) -> new FeedItem(
                rs.getObject("transaction_id", UUID.class),
                rs.getString("type"),
                rs.getString("status"),
                rs.getString("direction"),
                rs.getBigDecimal("amount"),
                rs.getObject("balance_after", BigDecimal.class),
                rs.getString("counterparty"),
                rs.getString("description"),
                rs.getString("category"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()));
        Long total = jdbc.queryForObject(COUNT_SQL, params, Long.class);
        return new PageResponse<>(items, safePage, safeSize, total == null ? 0 : total);
    }
}
