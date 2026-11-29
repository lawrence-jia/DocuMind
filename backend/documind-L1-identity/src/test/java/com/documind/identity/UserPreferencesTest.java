package com.documind.identity;
import com.documind.identity.controller.dto.UserPreferences;
import com.documind.foundation.exceptions.ClientException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class UserPreferencesTest {
    @Test void persistedPreferencesRoundTripAndLegacyNullUsesDefaults() {
        assertEquals(new UserPreferences("dark",20),UserPreferences.fromStored("{\"theme\":\"dark\",\"pageSize\":20}"));
        assertEquals(UserPreferences.defaults(),UserPreferences.fromStored(null));
    }
    @Test void unsupportedChoicesAreRejected() {
        assertThrows(ClientException.class,()->new UserPreferences("rainbow",20).validated());
        assertThrows(ClientException.class,()->new UserPreferences("dark",999).validated());
    }
}
