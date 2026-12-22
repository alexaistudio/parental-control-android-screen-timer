package dev.tvtimer.controller;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class InstalledPackageProbe {
    private static final Pattern VERSION_CODE = Pattern.compile("(?:^|\\s)versionCode=(\\d+)");
    private static final Pattern VERSION_NAME = Pattern.compile("(?:^|\\s)versionName=([^\\s]+)");

    private InstalledPackageProbe() {
    }

    static boolean isDifferentVersion(String dump, String name, long code) {
        return dump != null && VERSION_CODE.matcher(dump).find() && VERSION_NAME.matcher(dump).find()
                && !matches(dump, name, code);
    }

    static boolean isSuccess(String response) {
        String result = response.trim();
        return result.equals("Success") || result.endsWith("\nSuccess")
                || result.startsWith("Success (verified installed version=");
    }

    static boolean matches(String packageDump, String expectedVersionName,
                           long expectedVersionCode) {
        if (packageDump == null || expectedVersionName == null) {
            return false;
        }
        Matcher code = VERSION_CODE.matcher(packageDump);
        Matcher name = VERSION_NAME.matcher(packageDump);
        return code.find()
                && name.find()
                && Long.toString(expectedVersionCode).equals(code.group(1))
                && expectedVersionName.equals(name.group(1));
    }
}
