package dev.tpay.ledger.security;

import java.util.UUID;

public record AuthPrincipal(UUID userId, String username) {
}
