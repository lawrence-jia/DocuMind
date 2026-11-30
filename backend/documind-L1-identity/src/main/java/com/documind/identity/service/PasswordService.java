package com.documind.identity.service;

import cn.hutool.crypto.digest.DigestUtil;
import com.documind.foundation.exceptions.ClientException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 新密码使用 BCrypt；旧明文只在验证成功后升级，不截断密码。 */
@Component
public class PasswordService {
    private static final String BCRYPT = "{bcrypt}";
    private static final String LONG_LEGACY = "{bcrypt-sha256}";
    public static final String POLICY = "新密码须为 8～64 个字符，且 UTF-8 长度不超过 72 字节";
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);

    public void validateNew(String raw) {
        int points = raw == null ? 0 : raw.codePointCount(0, raw.length());
        if (raw == null || raw.isBlank() || points < 8 || points > 64 || utf8(raw).length > 72)
            throw new ClientException(POLICY);
    }

    public String encodeNew(String raw) {
        validateNew(raw);
        return BCRYPT + encoder.encode(raw);
    }

    public boolean isEncoded(String stored) {
        return stored != null && (stored.startsWith(BCRYPT) || stored.startsWith(LONG_LEGACY));
    }

    public boolean matches(String raw, String stored) {
        if (raw == null || stored == null) return false;
        try {
            if (stored.startsWith(BCRYPT)) {
                if (utf8(raw).length > 72) return false;
                return encoder.matches(raw, stored.substring(BCRYPT.length()));
            }
            if (stored.startsWith(LONG_LEGACY))
                return encoder.matches(DigestUtil.sha256Hex(raw), stored.substring(LONG_LEGACY.length()));
            return MessageDigest.isEqual(utf8(raw), utf8(stored));
        } catch (IllegalArgumentException invalidHash) {
            return false;
        }
    }

    /** 兼容历史上超过 BCrypt 字节上限的明文；先 SHA-256 再 BCrypt，并标记格式。 */
    public String encodeLegacy(String raw) {
        if (utf8(raw).length > 72) return LONG_LEGACY + encoder.encode(DigestUtil.sha256Hex(raw));
        return BCRYPT + encoder.encode(raw);
    }

    private byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
