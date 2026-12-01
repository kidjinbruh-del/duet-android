package ru.duet.tasks;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Индивидуальная ссылка приложения на пару «Дуэт».
 *
 * duet://join/<base64url>. Тело:
 *   v1: [1][длина кода u8][код][отпечаток 32 байта]
 *   v2: [2][флаги u8][длина кода u8][код][отпечаток 32 байта]
 *       [длина адреса u16][адрес UTF-8]  — флаг 0x01 означает, что адрес есть.
 * Старые ссылки без адреса продолжают работать.
 */
final class PairInvite {
    private static final String PREFIX = "duet://join/";
    private static final int HAS_ENDPOINT = 0x01;

    record Credentials(String code, String pin, String endpoint) {}

    private PairInvite() {}

    static String link(String code, String pin) {
        return link(code, pin, "");
    }

    static String link(String code, String pin, String endpoint) {
        byte[] codeBytes = code.getBytes(StandardCharsets.US_ASCII);
        byte[] pinBytes = pinBytes(pin);
        byte[] endpointBytes = endpoint == null
                ? new byte[0] : endpoint.getBytes(StandardCharsets.UTF_8);
        if (codeBytes.length < 1 || codeBytes.length > 255 || pinBytes.length != 32
                || endpointBytes.length > 65535) {
            throw new IllegalArgumentException("Не удалось создать ссылку приглашения.");
        }
        int size = endpointBytes.length == 0
                ? 2 + codeBytes.length + pinBytes.length
                : 5 + codeBytes.length + pinBytes.length + endpointBytes.length;
        byte[] body = new byte[size];
        body[0] = (byte) (endpointBytes.length == 0 ? 1 : 2);
        int at = 1;
        if (endpointBytes.length != 0) {
            body[at++] = (byte) HAS_ENDPOINT;
        }
        body[at++] = (byte) codeBytes.length;
        System.arraycopy(codeBytes, 0, body, at, codeBytes.length);
        at += codeBytes.length;
        System.arraycopy(pinBytes, 0, body, at, pinBytes.length);
        at += pinBytes.length;
        if (endpointBytes.length != 0) {
            body[at++] = (byte) (endpointBytes.length >>> 8);
            body[at++] = (byte) endpointBytes.length;
            System.arraycopy(endpointBytes, 0, body, at, endpointBytes.length);
        }
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(body);
    }

    static Credentials parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Пустая ссылка приглашения.");
        }
        String text = value.trim();
        if (!text.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Это не ссылка приглашения «Дуэт».");
        }
        String token = text.substring(PREFIX.length());
        if (token.isEmpty() || token.length() > 512) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        final byte[] body;
        try {
            body = Base64.getUrlDecoder().decode(token);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        if (body.length < 35 || (body[0] != 1 && body[0] != 2)) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        boolean hasEndpoint = body[0] == 2 && (body[1] & HAS_ENDPOINT) != 0;
        int codeLength = body[hasEndpoint ? 2 : 1] & 0xFF;
        if (codeLength < 1) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        int codeAt = hasEndpoint ? 3 : 2;
        if (body.length < codeAt + codeLength + 32) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        String code = new String(body, codeAt, codeLength, StandardCharsets.US_ASCII);
        if (!code.matches("[sr]_[A-Za-z0-9_-]{32}")) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        int pinAt = codeAt + codeLength;
        byte[] pin = new byte[32];
        System.arraycopy(body, pinAt, pin, 0, 32);
        String endpoint = "";
        int endpointAt = pinAt + 32;
        if (hasEndpoint) {
            if (body.length < endpointAt + 2) {
                throw new IllegalArgumentException("Ссылка приглашения повреждена.");
            }
            int length = ((body[endpointAt] & 0xFF) << 8) | (body[endpointAt + 1] & 0xFF);
            if (body.length != endpointAt + 2 + length) {
                throw new IllegalArgumentException("Ссылка приглашения повреждена.");
            }
            endpoint = new String(body, endpointAt + 2, length, StandardCharsets.UTF_8);
        } else if (body.length != endpointAt) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        return new Credentials(code, hex(pin), endpoint);
    }

    private static byte[] pinBytes(String pin) {
        if (pin == null || !pin.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Не удалось создать ссылку приглашения.");
        }
        byte[] bytes = new byte[32];
        for (int i = 0; i < 32; i++) {
            bytes[i] = (byte) Integer.parseInt(pin.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(String.format("%02x", value & 0xFF));
        return text.toString();
    }
}
