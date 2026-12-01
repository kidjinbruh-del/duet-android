package ru.duet.tasks;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Индивидуальная ссылка приложения на пару «Дуэт».
 *
 * В ссылке лежат только учётные данные пары (код и отпечаток сертификата),
 * адрес телефона-хоста вводится отдельно. Формат: duet://join/<base64url>.
 * Бинарное тело: [version=1][code length u8][code][pin 32 bytes].
 */
final class PairInvite {
    private static final String PREFIX = "duet://join/";

    record Credentials(String code, String pin) {}

    private PairInvite() {}

    static String link(String code, String pin) {
        byte[] codeBytes = code.getBytes(StandardCharsets.US_ASCII);
        byte[] pinBytes = pinBytes(pin);
        if (codeBytes.length < 1 || codeBytes.length > 255 || pinBytes.length != 32) {
            throw new IllegalArgumentException("Не удалось создать ссылку приглашения.");
        }
        byte[] body = new byte[2 + codeBytes.length + pinBytes.length];
        body[0] = 1;
        body[1] = (byte) codeBytes.length;
        System.arraycopy(codeBytes, 0, body, 2, codeBytes.length);
        System.arraycopy(pinBytes, 0, body, 2 + codeBytes.length, pinBytes.length);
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
        if (token.isEmpty() || token.length() > 256) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        final byte[] body;
        try {
            body = Base64.getUrlDecoder().decode(token);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        if (body.length < 35 || body[0] != 1 || body[1] < 1
                || body.length != 2 + (body[1] & 0xFF) + 32) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        String code = new String(body, 2, body[1] & 0xFF, StandardCharsets.US_ASCII);
        if (!code.matches("[sr]_[A-Za-z0-9_-]{32}")) {
            throw new IllegalArgumentException("Ссылка приглашения повреждена.");
        }
        byte[] pin = new byte[32];
        System.arraycopy(body, 2 + code.length(), pin, 0, 32);
        return new Credentials(code, hex(pin));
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
