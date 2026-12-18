package com.norbertfila.hashtune.security;

import org.springframework.security.core.context.SecurityContextHolder;

public final class AdministratorAccess {
    private AdministratorAccess() {}

    public static boolean isCurrentUserAdmin() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated()
                && authentication.getAuthorities().stream()
                        .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
    }
}
