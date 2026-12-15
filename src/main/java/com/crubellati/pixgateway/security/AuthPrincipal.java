package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.domain.Role;

import java.util.UUID;

public record AuthPrincipal(UUID merchantId, String email, String name, Role role) {

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
