package dev.tpay.ledger.web;

import dev.tpay.ledger.service.AuthService;
import dev.tpay.ledger.web.dto.AuthResponse;
import dev.tpay.ledger.web.dto.DemoLoginRequest;
import dev.tpay.ledger.web.dto.LoginRequest;
import dev.tpay.ledger.web.dto.RegisterRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Auth")
@SecurityRequirements
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a user; a RUB account with an empty balance is created")
    public AuthResponse register(@Valid @RequestBody RegisterRequest request) {
        return auth.register(request.username(), request.password(), request.displayName());
    }

    @PostMapping("/login")
    @Operation(summary = "Exchange username/password for a JWT")
    public AuthResponse login(@Valid @RequestBody LoginRequest request) {
        return auth.login(request.username(), request.password());
    }

    @PostMapping("/demo-login")
    @Operation(summary = "One-click login for the seeded demo users (Alex, Maria, Merchant)")
    public AuthResponse demoLogin(@Valid @RequestBody DemoLoginRequest request) {
        return auth.demoLogin(request.username());
    }
}
