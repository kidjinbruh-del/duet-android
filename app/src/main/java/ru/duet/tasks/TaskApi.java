package ru.duet.tasks;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;

final class TaskApi {
    record Task(String id, String title, String note, boolean done) {
        JSONObject json() throws Exception {
            return new JSONObject().put("id", id).put("title", title).put("note", note).put("done", done);
        }

        Task withDone(boolean value) {
            return new Task(id, title, note, value);
        }
    }

    record Link(String base, String code, String pin) {
        boolean sender() {
            return code.startsWith("s_");
        }

        static Link parse(String address, String code) {
            return parse(address, code, "");
        }

        static Link parse(String address, String code, String pin) {
            URI uri = URI.create(address.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || !("".equals(uri.getRawPath()) || "/".equals(uri.getRawPath()))) {
                throw new IllegalArgumentException("Введите адрес сервера без пути, например http://192.168.1.10:8765");
            }
            if (!"https".equals(scheme) && !("http".equals(scheme) && isLocal(host))) {
                throw new IllegalArgumentException("Для внешнего сервера нужен HTTPS. HTTP доступен только в локальной сети.");
            }
            if (!code.matches("[sr]_[A-Za-z0-9_-]{32}")) {
                throw new IllegalArgumentException("Проверьте код приглашения. Он начинается с s_ или r_.");
            }
            if (!pin.isEmpty() && (!"https".equals(scheme) || !pin.matches("[0-9a-f]{64}"))) {
                throw new IllegalArgumentException("Проверьте приглашение от телефона-хоста.");
            }
            return new Link(address.trim().replaceFirst("/$", ""), code, pin);
        }

        static Link parseInvitation(String address, String value) {
            // Новая индивидуальная ссылка приложения: duet://join/<token>.
            if (value.startsWith("duet://join/")) {
                PairInvite.Credentials invitation = PairInvite.parse(value);
                String target = invitation.endpoint().isEmpty()
                        ? address : invitation.endpoint();
                return parse(target, invitation.code(), invitation.pin());
            }
            // Старый формат оставлен для совместимости с уже разосланными приглашениями.
            if (!value.startsWith("duet:v1|")) return parse(address, value);
            String[] fields = value.split("\\|", -1);
            if (fields.length != 4 || !fields[2].startsWith("s_") || fields[3].isEmpty()) {
                throw new IllegalArgumentException("Проверьте приглашение от телефона-хоста.");
            }
            return parse(fields[1], fields[2], fields[3]);
        }

        private static boolean isLocal(String host) {
            return host.matches("(?:10|127)\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")
                    || host.matches("192\\.168\\.\\d{1,3}\\.\\d{1,3}")
                    || host.matches("172\\.(?:1[6-9]|2[0-9]|3[01])\\.\\d{1,3}\\.\\d{1,3}");
        }
    }

    static List<Task> decode(JSONArray source) throws Exception {
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < source.length(); i++) {
            JSONObject item = source.getJSONObject(i);
            tasks.add(new Task(item.getString("id"), item.getString("title"), item.getString("note"), item.getBoolean("done")));
        }
        return tasks;
    }

    static JSONArray encode(List<Task> tasks) throws Exception {
        JSONArray array = new JSONArray();
        for (Task task : tasks) array.put(task.json());
        return array;
    }

    static List<Task> fetch(Link link) throws Exception {
        return request(link, "/tasks", null);
    }

    static List<Task> create(Link link, Task task) throws Exception {
        return request(link, "/tasks", task.json());
    }

    static List<Task> complete(Link link, String id, boolean done) throws Exception {
        JSONObject body = new JSONObject().put("id", id).put("done", done);
        return request(link, "/complete", body);
    }

    private static List<Task> request(Link link, String path, JSONObject body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) URI.create(link.base() + path).toURL().openConnection();
        try {
            if (conn instanceof HttpsURLConnection secure && !link.pin().isEmpty()) {
                secure.setSSLSocketFactory(HostTls.client(link.pin()).getSocketFactory());
                secure.setHostnameVerifier((hostname, session) -> HostTls.matchesPeer(session, link.pin()));
            }
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            conn.setRequestProperty("Authorization", "Bearer " + link.code());
            conn.setRequestProperty("Accept", "application/json");
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (var output = conn.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            if (status == 401) throw new IOException("Сервер не принял код приглашения.");
            if (status == 403) throw new IOException("Это действие недоступно для этого участника.");
            if (status == 409) throw new IOException("Эта задача уже была отправлена с другим текстом.");
            if (status == 422) throw new IOException("Сервер достиг лимита задач для этой пары.");
            if (status != 200) throw new IOException("Сервер ответил с ошибкой. Попробуйте ещё раз.");
            try (InputStream input = conn.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int n; (n = input.read(buffer)) != -1; ) {
                    if (bytes.size() + n > 1024 * 1024) throw new IOException("Ответ сервера слишком большой.");
                    bytes.write(buffer, 0, n);
                }
                return decode(new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8)).getJSONArray("tasks"));
            }
        } finally {
            conn.disconnect();
        }
    }
}
