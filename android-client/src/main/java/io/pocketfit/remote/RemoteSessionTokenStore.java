package io.pocketfit.remote;

import java.util.HashMap;
import java.util.Map;

// インターネットモード（設計書 3.3）：遠隔接続時のセッショントークン保管庫。
// 一時的な通信切断からの再接続で PIN 再入力を省略するための、有効期限付きトークン。
// メモリ内のみに保持し、SharedPreferences など永続化領域には絶対に保存しない。
// アプリプロセス終了時に消える。トークン自体は PIN ではないが、端末認証と紐付けて使う。
final class RemoteSessionTokenStore {
    private static final long VALIDITY_MS = 30 * 60 * 1000L;
    private static final Map<String, Entry> TOKENS = new HashMap<>();

    private record Entry(String token, long expiresAt) { }

    static synchronized String get(String fingerprintHex) {
        String key = Wire.normalizeFingerprint(fingerprintHex);
        if (key.isEmpty()) return null;
        Entry entry = TOKENS.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() > entry.expiresAt()) {
            TOKENS.remove(key);
            return null;
        }
        return entry.token();
    }

    static synchronized void put(String fingerprintHex, String token) {
        String key = Wire.normalizeFingerprint(fingerprintHex);
        if (key.isEmpty() || token == null || token.isEmpty()) return;
        TOKENS.put(key, new Entry(token, System.currentTimeMillis() + VALIDITY_MS));
    }

    static synchronized void clear(String fingerprintHex) {
        String key = Wire.normalizeFingerprint(fingerprintHex);
        if (key.isEmpty()) return;
        TOKENS.remove(key);
    }
}
