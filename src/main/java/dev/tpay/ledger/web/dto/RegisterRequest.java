package dev.tpay.ledger.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
        @NotBlank @Pattern(regexp = "^[A-Za-z0-9_.-]{3,32}$", message = "3-32 chars: letters, digits, _ . -") String username,
        @NotBlank @Size(min = 8, max = 72) String password,
        @Size(max = 100) String displayName) {
}
