package com.crubellati.pixgateway.web.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RegisterRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    private Set<ConstraintViolation<RegisterRequest>> validatePixKey(String pixKey) {
        return validator.validate(new RegisterRequest("Loja", "loja@exemplo.com", "password123", pixKey));
    }

    @Test
    void acceptsNullBlankAndValidAsciiPixKeysUpTo77Chars() {
        assertThat(validatePixKey(null)).isEmpty();
        assertThat(validatePixKey("")).isEmpty();
        assertThat(validatePixKey("loja@exemplo.com")).isEmpty();
        assertThat(validatePixKey("+5511999999999")).isEmpty();
        assertThat(validatePixKey("12345678901")).isEmpty();
        assertThat(validatePixKey("123e4567-e12b-12d3-a456-426655440000")).isEmpty();
        assertThat(validatePixKey("a".repeat(77))).isEmpty();
    }

    @Test
    void rejectsNonAsciiTooLongOrSpacedPixKey() {
        assertThat(validatePixKey("chaveção@exemplo.com"))
                .anyMatch(v -> v.getPropertyPath().toString().equals("pixKey"));
        assertThat(validatePixKey("emoji😀@exemplo.com"))
                .anyMatch(v -> v.getPropertyPath().toString().equals("pixKey"));
        assertThat(validatePixKey("a".repeat(78)))
                .anyMatch(v -> v.getPropertyPath().toString().equals("pixKey"));
        assertThat(validatePixKey("chave com espaco"))
                .anyMatch(v -> v.getPropertyPath().toString().equals("pixKey"));
    }

    @Test
    void rejectsInvalidEmailShortPasswordAndBlankName() {
        Set<ConstraintViolation<RegisterRequest>> violations =
                validator.validate(new RegisterRequest("  ", "not-an-email", "123", null));

        assertThat(violations)
                .extracting(v -> v.getPropertyPath().toString())
                .contains("name", "email", "password");
    }
}
