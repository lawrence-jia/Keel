package com.keel;

import com.keel.GlobalErrors.ForbiddenException;
import com.keel.GlobalErrors.UnauthorizedException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import static java.nio.charset.StandardCharsets.UTF_8;

@Component
final class ServiceAccess {
    record Caller(String department, boolean register) {
        boolean admin() { return department == null; }
        String actor() { return admin() ? "admin" : department; }
        void requireRegistration(String target) {
            if (!admin() && (!register || !department.equals(target))) throw new ForbiddenException();
        }
    }

    private final JdbcTemplate db;
    private final String adminToken;

    ServiceAccess(JdbcTemplate db, @Value("${keel.admin-token}") String adminToken) {
        this.db = db;
        this.adminToken = adminToken;
        if (!adminToken.isBlank() && adminToken.length() < 32) throw new IllegalArgumentException("Invalid KEEL_ADMIN_TOKEN");
    }

    Caller authenticate(String header) {
        if (header == null || !header.startsWith("Bearer ")) throw new UnauthorizedException();
        String token = header.substring(7);
        if (!adminToken.isBlank() && MessageDigest.isEqual(adminToken.getBytes(UTF_8), token.getBytes(UTF_8)))
            return new Caller(null, true);
        return db.query("SELECT department_id,can_register FROM t_keel_service_access WHERE token_hash=?",
                (rs,i) -> new Caller(rs.getString(1),rs.getBoolean(2)),hash(token))
                .stream().findFirst().orElseThrow(UnauthorizedException::new);
    }

    Caller requireService(HttpServletRequest request) {
        return authenticate(request.getHeader("Authorization"));
    }

    void requireAdmin(HttpServletRequest request) {
        if (!requireService(request).admin()) throw new ForbiddenException();
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
