package dev.tvtimer.controller;
import org.junit.Test;
import static org.junit.Assert.*;
public class ShellCompletionTest {
    @Test public void ignoresEchoAndPartialMarker() {
        assertFalse(ShellCompletion.isComplete("tv:/ $ content call; echo DONE\r\n", "DONE"));
        assertFalse(ShellCompletion.isComplete("Result: Bundle[{ok=true}]\nDON", "DONE"));
    }
    @Test public void acceptsResultTerminator() {
        assertTrue(ShellCompletion.isComplete("Result: Bundle[{ok=true}]\r\nDONE\r\n", "DONE"));
    }
    @Test(expected = IllegalStateException.class) public void rejectsTruncatedResponse() {
        ShellCompletion.requireComplete("Result: Bundle[{ok=true}]", "DONE");
    }
    @Test public void acceptsCompletedResponse() {
        ShellCompletion.requireComplete("Result: Bundle[{ok=true}]\nDONE\n", "DONE");
    }
    @Test public void acceptsCompletionAcrossNewlines() {
        assertTrue(ShellCompletion.isComplete("first\r\nsecond\nDONE\r\n", "DONE"));
        assertFalse(ShellCompletion.isComplete("first\nDONE-more\n", "DONE"));
    }
    @Test public void pinEnvelopeEncryptsWithExpectedOaepParameters() throws Exception {
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        java.security.KeyPair pair = generator.generateKeyPair();
        byte[] sealed = AdbClient.sealPin("123456", pair.getPublic().getEncoded());
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance(
                "RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, pair.getPrivate(),
                new javax.crypto.spec.OAEPParameterSpec("SHA-256", "MGF1",
                        java.security.spec.MGF1ParameterSpec.SHA1,
                        javax.crypto.spec.PSource.PSpecified.DEFAULT));
        assertEquals("123456", new String(cipher.doFinal(sealed),
                java.nio.charset.StandardCharsets.US_ASCII));
    }
    @Test public void rejectsInvalidPinsAndWrongKeySize() throws Exception {
        for (String pin : new String[]{"123", "123456789", "１２３４", "12a4"}) {
            try {
                AdbClient.validatePin(pin);
                fail("Invalid PIN accepted");
            } catch (IllegalArgumentException expected) { }
        }
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        try {
            AdbClient.sealPin("1234", generator.generateKeyPair().getPublic().getEncoded());
            fail("Invalid key accepted");
        } catch (IllegalArgumentException expected) { }
    }
    @Test public void pinResponsesRequireExactSuccessTokens() {
        assertEquals("key_123", AdbClient.bundleValue(
                "Result: Bundle[{ok=true, pinPublicKey=key_123}]", "pinPublicKey"));
        assertNull(AdbClient.bundleValue("Bundle[{notok=true}]", "ok"));
        AdbClient.requirePinChanged("Result: Bundle[{ok=true, pinChanged=true}]");
        for (String response : new String[]{"Bundle[{ok=true}]", "Bundle[{ok=false, pinChanged=true}]",
                "Bundle[{ok=true, pinChanged=trueish}]"}) {
            try {
                AdbClient.requirePinChanged(response);
                fail("Unconfirmed change accepted");
            } catch (IllegalStateException expected) { }
        }
    }
    @Test public void pinShellDiagnosticsRedactCommandsAndResponses() {
        assertFalse(AdbClient.shellCommandForLog("sensitive ciphertext", true)
                .contains("ciphertext"));
        assertFalse(AdbClient.shellResponseForLog("pinPublicKey=secret", true)
                .contains("secret"));
        assertEquals("getprop test", AdbClient.shellCommandForLog("getprop test", false));
    }
}
