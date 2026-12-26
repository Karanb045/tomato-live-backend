package com.tomato.auth.security;

import java.security.Principal;
import java.util.UUID;

public record AuthPrincipal(UUID id, String role) implements Principal {
    @Override
    public String getName() {
        return id.toString();
    }
}
