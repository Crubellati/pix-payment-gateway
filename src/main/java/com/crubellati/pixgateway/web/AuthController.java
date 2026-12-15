package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.AuthService;
import com.crubellati.pixgateway.web.dto.LoginRequest;
import com.crubellati.pixgateway.web.dto.LoginResponse;
import com.crubellati.pixgateway.web.dto.MerchantResponse;
import com.crubellati.pixgateway.web.dto.RegisterRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Auth", description = "Registro, login (JWT) e dados do merchant autenticado")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    @SecurityRequirements
    @Operation(summary = "Registra um novo merchant (cria carteira com saldo zero)")
    public ResponseEntity<MerchantResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(authService.register(request));
    }

    @PostMapping("/login")
    @SecurityRequirements
    @Operation(summary = "Autentica e retorna um JWT (Bearer)")
    public LoginResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    @GetMapping("/me")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Retorna o merchant autenticado")
    public MerchantResponse me(@AuthenticationPrincipal AuthPrincipal principal) {
        return authService.me(principal);
    }
}
