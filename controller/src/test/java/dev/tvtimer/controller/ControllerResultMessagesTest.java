package dev.tvtimer.controller;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class ControllerResultMessagesTest {
    @Test
    public void pairingPortIsNeverUsedForControl() {
        DeviceEndpoint codes = new DeviceEndpoint("target", "Android", 41411, 41411);
        assertTrue(codes.canPair());
        assertFalse(codes.canConnect());
        assertFalse(new DeviceEndpoint("target", "Android", 65536, -1).canPair());
        assertFalse(new DeviceEndpoint("target", "Android", -1, 65536).canConnect());
    }

    @Test
    public void pairingDiscoveryStaysOnTheSelectedDevice() {
        DeviceEndpoint offer = new DeviceEndpoint("a", "Android", 40400, -1);
        assertTrue(offer.matchesSelection("a", "a"));
        assertFalse(offer.matchesSelection("a", "b"));
        assertFalse(offer.matchesSelection("b", "b"));
        assertFalse(offer.canConnect());
        assertTrue(offer.needsPairingFirst());
        assertFalse(offer.merge(new DeviceEndpoint("a", "Android", -1, 41560)).needsPairingFirst());
        assertEquals(null, offer.identityKey());
    }

    @Test
    public void deviceTypeFollowsServiceNameAndNeverAnIpOrTemporaryPairingName() {
        DeviceEndpoint raw = new DeviceEndpoint("a", "a", -1, 5555);
        DeviceEndpoint pairing = new DeviceEndpoint("a", "Android temporary-token", 40400, -1);
        DeviceEndpoint tls = new DeviceEndpoint("a", "Android test-unit-123", -1, 43211);
        assertEquals(null, raw.identityKey());
        assertEquals(null, pairing.identityKey());
        assertEquals(tls.identityKey(), pairing.merge(tls).identityKey());
        assertEquals(tls.identityKey(), tls.merge(pairing).identityKey());
        assertEquals("Android test-unit-123", tls.identityKey());
    }

    @Test
    public void installSuccessAlwaysContainsTargetAndPackageManagerResult() {
        String message = ControllerResultMessages.installed(
                "192.168.31.55", 37123, "dev.tvtimer.app", "Success");

        assertTrue(message.contains("SUCCESS: APP INSTALLED"));
        assertTrue(message.contains("target=192.168.31.55:37123"));
        assertTrue(message.contains("package=dev.tvtimer.app"));
        assertTrue(message.contains("packageManagerResponse=Success"));
    }

    @Test
    public void connectionFailureAlwaysContainsAttemptedTarget() {
        String message = ControllerResultMessages.failed(
                "CONNECT", "192.168.31.55", 37123, new IllegalStateException("refused"));

        assertTrue(message.contains("FAILURE: CONNECT"));
        assertTrue(message.contains("target=192.168.31.55:37123"));
        assertTrue(message.contains("IllegalStateException: refused"));
    }

    @Test
    public void parsesTimerStateReturnedByTheTvContentProvider() {
        AdbClient.TimerState state = AdbClient.TimerState.parse(
                "Result: Bundle[{ok=true, usedMillis=120000, bonusMillis=-300000, "
                        + "remainingMillis=180000, dailyLimitMillis=600000, "
                        + "enforcementEnabled=true}]"
        );

        assertEquals(120000L, state.getUsedMillis());
        assertEquals(-300000L, state.getBonusMillis());
        assertEquals(180000L, state.getRemainingMillis());
        assertTrue(state.isEnforcementEnabled());
    }

    @Test
    public void quotesRemoteCommentsWithoutAllowingShellCommands() {
        assertEquals("'bad'\"'\"'; reboot; '\"'\"''",
                AdbClient.shellQuote("bad'; reboot; '"));
    }

    @Test
    public void keepsRussianCommentInsideTheAdbOpenFrameBudget() {
        String comment = AdbClient.compactComment(
                "за плохое поведение и очень длинное объяснение, которое не должно ломать ADB");
        assertEquals("за плохое поведение и очень длинно", comment);
        assertTrue(comment.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 64);
    }
}
