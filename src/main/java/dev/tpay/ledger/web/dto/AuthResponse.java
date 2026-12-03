package dev.tpay.ledger.web.dto;

import java.util.UUID;

public record AuthResponse(String token, String username, String displayName, UUID accountId, String accountNumber) {
}
