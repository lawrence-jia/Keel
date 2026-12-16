package com.conductor;

import com.conductor.GlobalErrors.ForbiddenException;
import com.conductor.GlobalErrors.UnauthorizedException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

@Component
public record AuthGuard(IdentityProvider identities) {
    // Only a separately delegated credential may be sent to a business tool.
    public record AuthUser(String userId, String username, String role, String token) {}

    public AuthUser requireUser(HttpServletRequest request) {
        String raw = request.getHeader("Authorization");
        if (raw == null) throw new UnauthorizedException();
        String token = raw.replaceFirst("(?i)^Bearer +", "").trim();
        if (token.isEmpty()) throw new UnauthorizedException();
        AuthUser user = identities.resolve(token);
        if (user == null || user.userId() == null || user.userId().isBlank()) throw new UnauthorizedException();
        return user;
    }

    public AuthUser requireAdmin(HttpServletRequest request) {
        AuthUser user = requireUser(request);
        if (!"admin".equals(user.role())) throw new ForbiddenException();
        return user;
    }
}
