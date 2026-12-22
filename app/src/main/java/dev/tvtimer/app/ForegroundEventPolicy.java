package dev.tvtimer.app;

final class ForegroundEventPolicy {
    private ForegroundEventPolicy() {
    }

    static boolean isScreenTransition(String eventClass, boolean windowStateChanged) {
        return windowStateChanged && eventClass != null && !eventClass.isEmpty()
                && !eventClass.startsWith("android.widget.")
                && !eventClass.startsWith("android.view.")
                && !eventClass.equals("android.app.Dialog")
                && !eventClass.equals("android.app.AlertDialog")
                && !eventClass.endsWith(".Toast");
    }

    static boolean shouldReplaceActivePackage(
            String eventPackage,
            String eventClass,
            String ownPackage,
            String ownActivityClass,
            boolean windowStateChanged
    ) {
        if (eventPackage == null || eventPackage.isEmpty()) {
            return false;
        }
        if (!windowStateChanged) {
            return false;
        }
        if (eventPackage.equals("android")
                || eventPackage.equals("com.android.systemui")
                || eventPackage.contains("inputmethod")
                || eventPackage.contains("keyboard")) {
            return false;
        }
        if (eventPackage.equals(ownPackage)) {
            return ownActivityClass.equals(eventClass);
        }
        return true;
    }
}
