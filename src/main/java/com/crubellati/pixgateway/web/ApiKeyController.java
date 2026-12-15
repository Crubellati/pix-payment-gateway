package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.ApiKeyService;
import com.crubellati.pixgateway.web.dto.ApiKeyResponse;
import com.crubellati.pixgateway.web.dto.CreateApiKeyRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/api-keys")
@Tag(name = "API Keys", description = "Chaves de API para autenticação máquina-a-máquina via header X-API-Key")
@SecurityRequirement(name = "bearerAuth")
public class ApiKeyController {

    private final ApiKeyService apiKeyService;

    public ApiKeyController(ApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    @PostMapping
    @Operation(summary = "Cria uma API key para o merchant (o valor completo é exibido apenas nesta resposta; apenas o hash SHA-256 é armazenado)")
    public ResponseEntity<ApiKeyResponse> create(@AuthenticationPrincipal AuthPrincipal principal,
                                                 @Valid @RequestBody CreateApiKeyRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(apiKeyService.createApiKey(principal, request));
    }

    @GetMapping
    @Operation(summary = "Lista as API keys do merchant (sem o valor completo nem o hash)")
    public List<ApiKeyResponse> list(@AuthenticationPrincipal AuthPrincipal principal) {
        return apiKeyService.listApiKeys(principal);
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Revoga uma API key (idempotente; a partir daí ela retorna 401)")
    public ApiKeyResponse revoke(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable UUID id) {
        return apiKeyService.revokeApiKey(principal, id);
    }
}
