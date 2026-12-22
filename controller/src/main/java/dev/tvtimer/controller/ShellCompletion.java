package dev.tvtimer.controller;

final class ShellCompletion {
    private ShellCompletion() { }
    static void requireComplete(String output, String marker) {
        if (!isComplete(output, marker)) {
            throw new IllegalStateException("ADB command ended before its completion marker; result is unknown");
        }
    }
    static boolean isComplete(String output, String marker) {
        for (String line : output.split("\n", -1)) {
            if (line.replace("\r", "").equals(marker)) return true;
        }
        return false;
    }
}
