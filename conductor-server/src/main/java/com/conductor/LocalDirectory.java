package com.conductor;

import com.conductor.AuthGuard.AuthUser;
import com.conductor.ServerlessRegistryService.UserOption;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

record LocalDirectory(JdbcTemplate db, String adminToken) implements IdentityProvider {
    LocalDirectory {
        if (!adminToken.isBlank() && adminToken.length() < 32)
            throw new IllegalArgumentException("CONDUCTOR_ADMIN_TOKEN must have at least 32 characters");
    }

    public AuthUser resolve(String bearer) {
        if (!adminToken.isBlank() && MessageDigest.isEqual(bytes(adminToken), bytes(bearer)))
            return new AuthUser("bootstrap-admin", "admin", "admin", "");
        return db.query("SELECT id, username, role FROM t_conductor_user WHERE token_hash=? AND enabled=1",
                (rs, i) -> new AuthUser(rs.getString(1), rs.getString(2), rs.getString(3), ""),
                hash(bearer)).stream().findFirst().orElse(null);
    }

    public List<UserOption> users() {
        return db.query("SELECT id, username, role FROM t_conductor_user WHERE enabled=1 ORDER BY username",
                (rs, i) -> new UserOption(rs.getString(1), rs.getString(2), rs.getString(3)));
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(value)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
