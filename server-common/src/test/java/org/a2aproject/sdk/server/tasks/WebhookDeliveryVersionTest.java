package org.a2aproject.sdk.server.tasks;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.a2aproject.sdk.spec.InvalidParamsError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookDeliveryVersionTest {

    @ParameterizedTest
    @CsvSource({"0.3,0.3", "1.0,1.0", "1.1,1.1", "1.1.2,1.1", "0.3.1,0.3", "' 1.0 ',1.0"})
    void canonicalizesSupportedVersions(String version, String expected) {
        assertEquals(expected, WebhookDeliveryVersion.canonicalize(version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "banana", "v1.0", "1", "1.", "1.0.", "1.0..", ".1", "1.0.5.1", "0.30", "2.0",
            "1.2", "0.2", "-1.0", "1.-0", "99999.0", "١.٠"})
    void rejectsMalformedAndUnsupportedVersions(String version) {
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.canonicalize(version));
    }

    @Test
    void validateExplicitAcceptsAbsentAndRejectsInvalid() {
        assertDoesNotThrow(() -> WebhookDeliveryVersion.validateExplicit(null));
        assertDoesNotThrow(() -> WebhookDeliveryVersion.validateExplicit("1.1"));
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.validateExplicit("nope"));
    }

    @Test
    void newConfigurationUsesExplicitThenRequestThenFallback() {
        assertEquals("1.1", WebhookDeliveryVersion.resolve("1.1", "0.3", false, null));
        assertEquals("0.3", WebhookDeliveryVersion.resolve(null, "0.3", false, null));
        assertEquals("1.0", WebhookDeliveryVersion.resolve(null, null, false, null));
        assertEquals("1.0", WebhookDeliveryVersion.resolve(null, " ", false, null));
    }

    @Test
    void existingConfigurationKeepsItsStoredVersion() {
        assertEquals("0.3", WebhookDeliveryVersion.resolve(null, "1.1", true, "0.3"));
        assertEquals("1.1", WebhookDeliveryVersion.resolve("1.1", "0.3", true, "1.1"));
        assertEquals("1.0", WebhookDeliveryVersion.resolve(null, "1.1", true, null));
        assertEquals("1.0", WebhookDeliveryVersion.resolve(null, "1.1", true, " "));
    }

    @Test
    void storedVersionWrittenByOlderCodeIsNormalizedBeforeComparison() {
        assertEquals("1.1", WebhookDeliveryVersion.resolve(null, "1.0", true, "1.1.2"));
        assertEquals("1.0", WebhookDeliveryVersion.resolve("1.0", null, true, "1.0.0"));
    }

    @Test
    void conflictingExplicitVersionIsRejected() {
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.resolve("1.1", null, true, "1.0"));
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.resolve("0.3", null, true, null));
    }

    @Test
    void invalidVersionsAreRejectedOnEveryResolvePath() {
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.resolve("x", null, false, null));
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.resolve("x", null, true, "1.0"));
        assertThrows(InvalidParamsError.class, () -> WebhookDeliveryVersion.resolve(null, "2.0", false, null));
    }
}
