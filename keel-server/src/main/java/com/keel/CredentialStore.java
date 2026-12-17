package com.keel;

import com.keel.GlobalErrors.BizException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Only server-side adapters resolve a fixed, trusted namespace and alias. */
@Component
class CredentialStore {
    private final JdbcTemplate db;
    private final ServerlessRegistryService audit;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    CredentialStore(JdbcTemplate db, ServerlessRegistryService audit, @Value("${KEEL_MASTER_KEY:}") String encoded) {
        this.db = db;
        this.audit = audit;
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length != 0 && bytes.length != 32) throw new IllegalArgumentException("Expected 32-byte KEEL_MASTER_KEY");
        key = bytes.length == 0 ? null : new SecretKeySpec(bytes, "AES");
    }

    @Transactional
    public void put(String actor, String namespace, String alias, String secret) {
        if (secret == null || secret.isBlank() || secret.length() > 8192) throw new BizException("凭证无效");
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] ciphertext = crypt(Cipher.ENCRYPT_MODE, namespace, alias, nonce, secret.getBytes(UTF_8));
        db.update("""
                INSERT INTO t_keel_credential(namespace,alias,nonce,ciphertext) VALUES(?,?,?,?)
                ON CONFLICT(namespace,alias) DO UPDATE SET nonce=excluded.nonce,
                ciphertext=excluded.ciphertext, update_time=now()
                """,namespace,alias,nonce,ciphertext);
        audit.recordAudit(actor,"PUT","CREDENTIAL",alias,namespace);
    }

    String resolve(String namespace, String alias) {
        var values = db.query("SELECT nonce,ciphertext FROM t_keel_credential WHERE namespace=? AND alias=?",
                (rs,i) -> crypt(Cipher.DECRYPT_MODE,namespace,alias,rs.getBytes(1),rs.getBytes(2)),namespace,alias);
        if (values.isEmpty()) throw new BizException("凭证未配置");
        audit.recordAudit("server","USE","CREDENTIAL",alias,namespace);
        return new String(values.get(0),UTF_8);
    }

    private byte[] crypt(int mode, String namespace, String alias, byte[] nonce, byte[] value) {
        if (key == null) throw new BizException("未配置 KEEL_MASTER_KEY");
        if (!namespace.matches("[a-zA-Z0-9_.-]{1,64}") || !alias.matches("[a-zA-Z0-9_.-]{1,64}"))
            throw new BizException("凭证标识无效");
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,key,new GCMParameterSpec(128,nonce));
            cipher.updateAAD((namespace + "/" + alias).getBytes(UTF_8));
            return cipher.doFinal(value);
        } catch (GeneralSecurityException ex) {
            throw new BizException("凭证校验失败");
        }
    }
}
