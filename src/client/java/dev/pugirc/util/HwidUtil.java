package dev.pugirc.util;

import java.security.MessageDigest;

public class HwidUtil {

    private static String cachedHwid = null;

    public static String getHwid() {
        if (cachedHwid != null) return cachedHwid;

        try {
            String raw = safe(System.getenv("PROCESSOR_IDENTIFIER"))
                    + safe(System.getenv("COMPUTERNAME"))
                    + safe(System.getProperty("user.name"))
                    + safe(System.getProperty("os.name"))
                    + safe(System.getProperty("os.arch"));

            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes());
            cachedHwid = bytesToHex(hash);
        } catch (Exception e) {
            cachedHwid = "FALLBACK-" + Long.toHexString(System.nanoTime()).toUpperCase();
        }

        return cachedHwid;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02X", b & 0xFF));
        }
        return sb.toString();
    }
}
