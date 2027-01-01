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
    @Test public void classifiesOnlySupportedDeviceEvidence() {
        assertEquals(AdbClient.DeviceKind.TV, AdbClient.classifyDevice(
                "default\nfeature:android.software.leanback\nPhysical size: 1920x1080\nPhysical density: 160"));
        assertEquals(AdbClient.DeviceKind.TV, AdbClient.classifyDevice("tablet,tv"));
        assertEquals(AdbClient.DeviceKind.TABLET, AdbClient.classifyDevice(
                "default\nPhysical size: 1600x2560\nPhysical density: 320"));
        assertEquals(AdbClient.DeviceKind.UNKNOWN, AdbClient.classifyDevice(
                "default\nPhysical size: 1080x2400\nPhysical density: 420"));
        assertEquals(AdbClient.DeviceKind.PHONE, AdbClient.classifyDevice(
                "default\nfeature:android.hardware.telephony\nPhysical size: 1080x2400\nPhysical density: 420"));
        assertEquals(AdbClient.DeviceKind.UNKNOWN, AdbClient.classifyDevice(
                "feature:android.hardware.type.watch\nfeature:android.hardware.telephony\nPhysical size: 400x400\nPhysical density: 320"));
        assertEquals(AdbClient.DeviceKind.UNKNOWN, AdbClient.classifyDevice(
                "phone\nfeature:android.hardware.type.automotive\nfeature:android.hardware.telephony\nPhysical size: 1080x2400\nPhysical density: 420"));
        assertEquals(AdbClient.DeviceKind.TV, AdbClient.classifyDevice(
                "feature:android.hardware.type.television\nfeature:android.hardware.telephony\nPhysical size: 1080x2400\nPhysical density: 420"));
        assertEquals(AdbClient.DeviceKind.PHONE, AdbClient.classifyDevice("phone"));
        assertEquals(AdbClient.DeviceKind.UNKNOWN, AdbClient.classifyDevice(""));
    }
    @Test public void packagePathDistinguishesMissingAndUnexpectedResponses() {
        assertTrue(AdbClient.parsePackagePath("package:/data/app/base.apk\npackage:/data/app/split.apk"));
        assertFalse(AdbClient.parsePackagePath(""));
        assertFalse(AdbClient.parsePackagePath("Error: package dev.tvtimer.app not found"));
        for (String value : new String[]{null, "Error: service unavailable", "package:", "not package:/fake"}) {
            try { AdbClient.parsePackagePath(value); fail("Unexpected response accepted"); }
            catch (IllegalStateException expected) { }
        }
    }
    @Test public void timerAvailabilityOnlyMatchesSpecificReplies() {
        for (String response : new String[]{
                "Error: Could not find provider: dev.tvtimer.app.parentcontrol", "Result: null",
                "Error while accessing provider: content://dev.tvtimer.app.parentcontrol\n"
                        + "java.lang.IllegalStateException: Could not find provider: dev.tvtimer.app.parentcontrol\n"
                        + "    at com.android.commands.content.Content.main(Content.java:1)"}) {
            try { AdbClient.parseTimerState(response); fail("Missing provider accepted"); }
            catch (AdbClient.TimerUnavailableException expected) { assertTrue(expected.needsInstall); }
        }
        String shellOutput = AdbClient.sanitizeShellOutput("Error while accessing provider: content://dev.tvtimer.app.parentcontrol\n"
                + "java.lang.IllegalStateException: Could not find provider: dev.tvtimer.app.parentcontrol\n"
                + "    at com.android.commands.content.Content.main(Content.java:1)\n__AST_COMMAND_DONE__\n");
        try { AdbClient.parseTimerState(shellOutput); fail("Missing provider accepted after sanitizing"); }
        catch (AdbClient.TimerUnavailableException expected) { assertTrue(expected.needsInstall); }
        try {
            AdbClient.parseTimerState("Result: Bundle[{ok=false, error=Timer has not been configured on the TV}]");
            fail("Unconfigured timer accepted");
        } catch (AdbClient.TimerUnavailableException expected) { assertFalse(expected.needsInstall); }
        try {
            AdbClient.parseTimerState("Result: Bundle[{ok=false, error=ADB authorization is required}]");
            fail("Rejected request accepted");
        } catch (AdbClient.TimerUnavailableException wrong) { fail("Authorization misclassified"); }
        catch (IllegalStateException expected) { }
        try {
            AdbClient.parseTimerState("Error while accessing provider: content://dev.tvtimer.app.parentcontrol\n"
                    + "java.lang.SecurityException: Permission denied");
            fail("Permission failure accepted");
        } catch (AdbClient.TimerUnavailableException wrong) { fail("Permission failure misclassified"); }
        catch (IllegalStateException expected) { }
    }
    @Test public void deviceKeysArePrivateToTheParentInstallation() {
        String key = AdbClient.localKey("parent-one", "device:abcdef1234");
        assertTrue(key.matches("[a-f0-9]{64}"));
        assertEquals(key, AdbClient.localKey("parent-one", "device:abcdef1234"));
        assertFalse(key.equals(AdbClient.localKey("parent-two", "device:abcdef1234")));
        assertFalse(key.equals(AdbClient.localKey("parent-one", "device:abcdef5678")));
        assertEquals(key, AdbClient.deviceToken("parent-one", "  ABCDEF1234\r\n"));
        for (String invalid : new String[]{null, "null", "", "0000000000000000", "Permission denied"}) {
            assertNull(AdbClient.deviceToken("parent-one", invalid));
        }
    }

    @Test public void pairingDetectionFollowsWrappedLibraryExceptionOnly() {
        Throwable pairing = new io.github.muntashirakon.adb.AdbPairingRequiredException("pairing");
        assertTrue(AdbClient.isPairingRequired(new java.util.concurrent.ExecutionException(pairing)));
        assertFalse(AdbClient.isPairingRequired(new IllegalStateException("pairing required")));
        assertFalse(AdbClient.isPairingRequired(null));
    }
}
