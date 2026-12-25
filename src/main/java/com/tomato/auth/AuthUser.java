package com.tomato.auth;

import com.tomato.common.ApiException;
import java.util.UUID;

/** The caller, taken from a verified JWT. */
public record AuthUser(UUID id, Role role) {
    public void require(Role... allowed) {
        for (Role r : allowed) {
            if (r == role) return;
        }
        throw ApiException.forbidden();
    }

    public void requireSelf(UUID other) {
        if (!id.equals(other)) throw ApiException.forbidden();
    }
}
