package com.documind.identity;

import com.documind.identity.service.PasswordService;
import com.documind.foundation.exceptions.ClientException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PasswordServiceTest {
    private final PasswordService passwords = new PasswordService();
    @Test void newPasswordsAreSaltedAndKeepWhitespace() {
        String raw=" password ";
        String encoded=passwords.encodeNew(raw);
        assertTrue(passwords.isEncoded(encoded)); assertNotEquals(raw,encoded);
        assertTrue(passwords.matches(raw,encoded)); assertFalse(passwords.matches(raw.trim(),encoded));
        assertNotEquals(encoded,passwords.encodeNew(raw));
    }
    @Test void validatesCharactersAndUtf8BytesInsteadOfTruncating() {
        assertThrows(ClientException.class,()->passwords.encodeNew("short"));
        assertThrows(ClientException.class,()->passwords.validateNew("中".repeat(25)));
        assertDoesNotThrow(()->passwords.validateNew("中".repeat(24)));
        assertThrows(ClientException.class,()->passwords.validateNew("a".repeat(65)));
    }
    @Test void legacyShortAndLongPasswordsRemainExact() {
        assertTrue(passwords.matches("admin","admin"));
        assertTrue(passwords.matches("admin",passwords.encodeLegacy("admin")));
        String longRaw="中".repeat(40);
        String encoded=passwords.encodeLegacy(longRaw);
        assertTrue(passwords.matches(longRaw,encoded));
        assertFalse(passwords.matches(longRaw+"x",encoded));
    }
    @Test void invalidHashesAndNullsNeverMatch() {
        assertFalse(passwords.matches(null,null));
        assertFalse(passwords.matches("password","{bcrypt}invalid"));
        assertFalse(passwords.matches("password",null));
    }
}
