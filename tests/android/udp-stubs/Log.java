package android.util;

public final class Log {
    public static final int DEBUG = 3;
    public static boolean isLoggable(String tag, int priority) { return false; }
    public static int d(String tag, String msg) { return 0; }
    public static int i(String tag, String msg) { return 0; }
    public static int w(String tag, String msg, Throwable error) { throw new AssertionError(error); }
}
