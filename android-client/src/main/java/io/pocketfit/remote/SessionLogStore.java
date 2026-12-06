package io.pocketfit.remote;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class SessionLogStore {
    private static final String TAG = "PocketFitStream";
    private static final String FILE_NAME = "session-stats.log";
    private static final String SEPARATOR = "\n---\n";
    private static final int MAX_ENTRIES = 30;
    private static final Object LOCK = new Object();

    private SessionLogStore() { }

    static void append(Context context, String entry) {
        if (entry == null || entry.isBlank()) return;
        synchronized (LOCK) {
            File file = new File(context.getFilesDir(), FILE_NAME);
            List<String> entries = readEntriesLocked(file);
            entries.add(0, entry.trim());
            while (entries.size() > MAX_ENTRIES) {
                entries.remove(entries.size() - 1);
            }
            String joined = String.join(SEPARATOR, entries);
            try {
                Files.write(file.toPath(), joined.getBytes(StandardCharsets.UTF_8));
            } catch (IOException error) {
                Log.w(TAG, "Failed to save session summary", error);
            }
        }
    }

    static String readAll(Context context) {
        synchronized (LOCK) {
            File file = new File(context.getFilesDir(), FILE_NAME);
            List<String> entries = readEntriesLocked(file);
            if (entries.isEmpty()) return "";
            return String.join("\n\n", entries);
        }
    }

    static void clear(Context context) {
        synchronized (LOCK) {
            File file = new File(context.getFilesDir(), FILE_NAME);
            if (file.exists() && !file.delete()) {
                try { Files.write(file.toPath(), new byte[0]); }
                catch (IOException ignored) { }
            }
        }
    }

    private static List<String> readEntriesLocked(File file) {
        var result = new ArrayList<String>();
        if (!file.exists()) return result;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return result;
            for (String part : raw.split(Pattern.quote(SEPARATOR))) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) result.add(trimmed);
            }
        } catch (IOException error) {
            Log.w(TAG, "Failed to read session summaries", error);
        }
        return result;
    }
}
