package dev.tpay.ledger.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorBody(String error, String message, Instant timestamp, Map<String, String> fields) {

    public static ErrorBody of(String error, String message) {
        return new ErrorBody(error, message, Instant.now(), null);
    }
}
