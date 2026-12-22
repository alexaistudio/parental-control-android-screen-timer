package dev.tvtimer.app;

import java.util.Locale;

final class RemovalProtectionPolicy {
    private static final String HOME_NAVIGATION_REASON = "homekey";
    private RemovalProtectionPolicy() {
    }

    static boolean isSensitiveScreen(String packageName, String className) {
        return isSensitiveScreen(packageName, className, true);
    }

    static boolean isSensitiveScreen(
            String packageName,
            String className,
            boolean protectSystemSettings
    ) {
        String packageValue = lower(packageName);
        String classValue = lower(className);
        boolean settings = isSettingsPackage(packageValue);
        boolean installer = isInstallerPackage(packageValue);
        if (!settings && !installer && !packageValue.equals("android")) return false;
        // The installer also hosts ordinary runtime permission prompts.
        if (installer && containsAny(classValue, "grantpermissions", "requestpermissions",
                "reviewpermissions", "permissiondialog")) return false;
        if (installer || (protectSystemSettings && settings)) return true;
        return containsAny(
                classValue,
                "uninstall",
                "deletepackage",
                "appmanagement",
                "appinfo",
                "appdetails",
                "manageapp",
                "manageapplications",
                "installedappdetails",
                "applicationdetails",
                "accessibilitysettings",
                "accessibilityservice",
                "deviceadmin"
        ) || (settings && classValue.contains("accessibility"));
    }

    static boolean isProtectionPackage(String packageName) {
        return isProtectionPackage(packageName, true);
    }

    static boolean isProtectionPackage(String packageName, boolean protectSystemSettings) {
        String value = lower(packageName);
        return value.equals("android")
                || (protectSystemSettings && isSettingsPackage(value))
                || isInstallerPackage(value);
    }

    static boolean shouldBlock(boolean sensitiveScreenActive, long nowElapsed,
                               long eligibleAtElapsed, boolean maintenanceAllowed) {
        return sensitiveScreenActive
                && nowElapsed >= eligibleAtElapsed
                && !maintenanceAllowed;
    }

    static boolean isHomeNavigationReason(String reason) {
        return HOME_NAVIGATION_REASON.equals(reason);
    }

    private static boolean isSettingsPackage(String value) {
        return value.endsWith(".settings") || value.endsWith(".tvsettings")
                || value.endsWith(".settings.intelligence") && value.startsWith("com.android.")
                || value.equals("com.miui.securitycenter")
                || value.equals("com.huawei.systemmanager")
                || value.equals("com.honor.systemmanager")
                || value.endsWith(".packagecontrol");
    }

    private static boolean isInstallerPackage(String value) {
        return value.endsWith(".packageinstaller")
                || value.endsWith(".permissioncontroller");
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) {
            if (value.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
