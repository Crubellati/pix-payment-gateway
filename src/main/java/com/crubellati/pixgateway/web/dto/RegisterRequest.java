package com.crubellati.pixgateway.web.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
        @NotBlank @Size(max = 120) String name,
        @NotBlank @Email @Size(max = 160) String email,
        @NotBlank @Size(min = 8, max = 72) String password,
        // Pix BR Code keys are ASCII (email, phone, CPF/CNPJ, EVP) and limited to 77 bytes in the EMV field 26/01
        @Size(max = 77)
        @Pattern(regexp = "^[\\x21-\\x7E]*$", message = "pixKey must contain only printable ASCII characters without spaces")
        String pixKey
) {
}
