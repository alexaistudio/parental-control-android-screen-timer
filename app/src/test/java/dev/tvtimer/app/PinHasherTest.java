package dev.tvtimer.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public final class PinHasherTest {
    @Test
    public void permitsOnlyTheExistingAuthorizedIdentities() {
        assertTrue(RemoteControlProvider.isAuthorized(0, 10010));
        assertTrue(RemoteControlProvider.isAuthorized(2000, 10010));
        assertTrue(RemoteControlProvider.isAuthorized(10010, 10010));
        assertFalse(RemoteControlProvider.isAuthorized(10011, 10010));
    }

    @Test
    public void remotePinIsSingleUseTimeLimitedAndValidatedOnTv() throws Exception {
        RemoteControlProvider.PinChallenge challenge = new RemoteControlProvider.PinChallenge();
        byte[] sealed = seal(challenge.issue(10L), "001234");
        assertEquals("001234", challenge.consume(sealed, 20L));
        assertThrows(java.security.GeneralSecurityException.class, () -> challenge.consume(sealed, 30L));
        byte[] expired = seal(challenge.issue(100L), "123456");
        assertThrows(java.security.GeneralSecurityException.class, () -> challenge.consume(expired, 60_100L));
        byte[] malformed = seal(challenge.issue(200L), "12X4");
        assertThrows(java.security.GeneralSecurityException.class, () -> challenge.consume(malformed, 201L));
    }

    private static byte[] seal(byte[] encodedKey, String value) throws Exception {
        java.security.PublicKey key = java.security.KeyFactory.getInstance("RSA").generatePublic(
                new java.security.spec.X509EncodedKeySpec(encodedKey));
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.OAEPParameterSpec(
                "SHA-256", "MGF1", java.security.spec.MGF1ParameterSpec.SHA1,
                javax.crypto.spec.PSource.PSpecified.DEFAULT));
        return cipher.doFinal(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    public void acceptsOnlyFourToEightDigits() {
        assertTrue(PinHasher.isValidFormat("1234"));
        assertTrue(PinHasher.isValidFormat("12345678"));
        assertFalse(PinHasher.isValidFormat("123"));
        assertFalse(PinHasher.isValidFormat("123456789"));
        assertFalse(PinHasher.isValidFormat("12a4"));
        assertFalse(PinHasher.isValidFormat(null));
    }

    @Test
    public void createdRecordVerifiesOnlyTheOriginalPin() {
        PinHasher.Record record = PinHasher.create("4826");

        assertTrue(PinHasher.verify("4826", record.getSaltHex(), record.getHashHex()));
        assertFalse(PinHasher.verify("4827", record.getSaltHex(), record.getHashHex()));
        assertFalse(PinHasher.verify("4826", "not-hex", record.getHashHex()));
    }

    @Test
    public void derivationIsDeterministicAndSalted() {
        String first = PinHasher.deriveForTest("1234", "00112233445566778899aabbccddeeff");
        String same = PinHasher.deriveForTest("1234", "00112233445566778899aabbccddeeff");
        String otherSalt = PinHasher.deriveForTest("1234", "ffeeddccbbaa99887766554433221100");

        assertEquals(first, same);
        assertNotEquals(first, otherSalt);
    }

    @Test
    public void verifiesLegacyRecordsWithTheirStoredIterationCount() {
        PinHasher.Record legacy = PinHasher.create("4826", PinHasher.LEGACY_ITERATIONS);

        assertTrue(PinHasher.verify(
                "4826",
                legacy.getSaltHex(),
                legacy.getHashHex(),
                legacy.getIterations()
        ));
        assertFalse(PinHasher.verify(
                "4826",
                legacy.getSaltHex(),
                legacy.getHashHex(),
                PinHasher.CURRENT_ITERATIONS
        ));
    }
}
