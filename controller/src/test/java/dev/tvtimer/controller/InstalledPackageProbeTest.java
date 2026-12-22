package dev.tvtimer.controller;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class InstalledPackageProbeTest {
    @Test
    public void cannotConfirmReinstallFromUnchangedOrUnknownVersion() {
        String before = "versionCode=16 minSdk=23\nversionName=1.4.5";
        assertFalse(InstalledPackageProbe.isDifferentVersion(before, "1.4.5", 16L));
        assertFalse(InstalledPackageProbe.isDifferentVersion("Permission denied", "1.4.5", 16L));
        assertTrue(InstalledPackageProbe.isDifferentVersion(before, "1.6.0", 28L));
    }

    @Test
    public void requiresExplicitPackageManagerSuccess() {
        assertTrue(InstalledPackageProbe.isSuccess("notice\r\nSuccess\r\n"));
        assertTrue(InstalledPackageProbe.isSuccess("Success (verified installed version=1.6.0)"));
        assertFalse(InstalledPackageProbe.isSuccess("Failure [unsuccessful]"));
        assertFalse(InstalledPackageProbe.isSuccess("Success\nFailure"));
    }

    @Test
    public void matchesExpectedInstalledVersion() {
        String dump = "versionCode=16 minSdk=23 targetSdk=35\nversionName=1.4.5\n";

        assertTrue(InstalledPackageProbe.matches(dump, "1.4.5", 16L));
        assertFalse(InstalledPackageProbe.matches(dump, "1.4.4", 15L));
        assertFalse(InstalledPackageProbe.matches("package missing", "1.4.5", 16L));
    }
}
