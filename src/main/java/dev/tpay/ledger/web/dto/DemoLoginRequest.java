package dev.tpay.ledger.web.dto;

import jakarta.validation.constraints.NotBlank;

public record DemoLoginRequest(@NotBlank String username) {
}
