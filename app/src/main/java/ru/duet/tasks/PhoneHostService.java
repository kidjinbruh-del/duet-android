package ru.duet.tasks;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

public final class PhoneHostService extends Service {
    static final int PORT = 8765;
    private static final String CHANNEL = "phone-host";
    private static final int MAX_LINE = 4096;
    private static final int MAX_BODY = 8192;

    record State(String pin, List<String> urls, String error) {}
    record Codes(String sender, String receiver) {}
    private record Request(String route, String code, JSONObject body) {}
    private static volatile State state = new State("", new ArrayList<>(), "");

    private final ScheduledExecutorService refresh = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService acceptors = Executors.newCachedThreadPool();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(4, 4, 0,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(12));
    private final Map<InetAddress, SSLServerSocket> listeners = new HashMap<>();
    private HostDatabase db;
    private HostTls.Identity identity;
    private Codes codes;

    static State state() { return state; }

    private static SharedPreferences config(Context context) {
        return context.getSharedPreferences("duet-host", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) { return config(context).getBoolean("enabled", false); }

    static void enable(Context context) {
        config(context).edit().putBoolean("enabled", true).apply();
        context.startForegroundService(new Intent(context, PhoneHostService.class));
    }

    static void disable(Context context) {
        config(context).edit().putBoolean("enabled", false).apply();
        context.stopService(new Intent(context, PhoneHostService.class));
    }

    static synchronized Codes codes(Context context) {
        SharedPreferences store = config(context);
        String sender = store.getString("sender", "");
        String receiver = store.getString("receiver", "");
        if (sender.isEmpty() || receiver.isEmpty()) {
            sender = "s_" + randomCode();
            receiver = "r_" + randomCode();
            store.edit().putString("sender", sender).putString("receiver", receiver).commit();
        }
        return new Codes(sender, receiver);
    }

    private static String randomCode() {
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        return Base64.encodeToString(raw, Base64.NO_PADDING | Base64.NO_WRAP | Base64.URL_SAFE);
    }

    @Override public void onCreate() {
        super.onCreate();
        db = new HostDatabase(this);
        codes = codes(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!enabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification notice = notice();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(29, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(29, notice);
        }
        if (!started) {
            started = true;
            refresh.scheduleWithFixedDelay(this::refreshListeners, 0, 3, TimeUnit.SECONDS);
        }
        return START_STICKY;
    }

    private boolean started;

    private Notification notice() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Хост «Дуэта»", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_duet)
                .setContentTitle("Дуэт · телефон принимает задачи")
                .setContentText("Хост работает, пока доступна мобильная сеть.")
                .setContentIntent(open).setOngoing(true).build();
    }

    private void refreshListeners() {
        synchronized (listeners) {
            if (refresh.isShutdown()) return;
            try {
                if (identity == null) identity = HostTls.server();
                InetAddress loopback = InetAddress.getByName("127.0.0.1");
                Set<InetAddress> needed = mobileAddresses();
                needed.add(loopback);
                var existing = listeners.entrySet().iterator();
                while (existing.hasNext()) {
                    var item = existing.next();
                    if (!needed.contains(item.getKey())) {
                        close(item.getValue());
                        existing.remove();
                    }
                }
                List<String> urls = new ArrayList<>();
                for (InetAddress address : needed) {
                    if (!listeners.containsKey(address)) {
                        try {
                            listen(address);
                        } catch (IOException error) {
                            if (address.equals(loopback)) throw error;
                            continue;
                        }
                    }
                    if (!address.equals(loopback)) urls.add(url(address));
                }
                urls.sort(String::compareTo);
                state = new State(identity.pin(), urls, "");
            } catch (Exception error) {
                state = new State("", new ArrayList<>(), "Хост не запустился. Остановите его и попробуйте снова.");
                android.util.Log.e("DuetHost", "Host initialization failed", error);
            }
        }
    }

    private void listen(InetAddress address) throws IOException {
        SSLServerSocket server = (SSLServerSocket) identity.context().getServerSocketFactory().createServerSocket();
        try {
            server.setUseClientMode(false);
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(address, PORT), 12);
            acceptors.execute(() -> accept(server));
            listeners.put(address, server);
        } catch (IOException | RuntimeException error) {
            close(server);
            throw error;
        }
    }

    private void accept(SSLServerSocket server) {
        while (!server.isClosed()) {
            try {
                SSLSocket client = (SSLSocket) server.accept();
                try {
                    client.setSoTimeout(5000);
                    requests.execute(() -> handle(client));
                } catch (IOException | RejectedExecutionException error) {
                    close(client);
                }
            } catch (IOException error) {
                break;
            }
        }
    }

    @SuppressWarnings("deprecation") // Networks are read again so listening sockets follow address changes.
    private Set<InetAddress> mobileAddresses() {
        Set<InetAddress> found = new HashSet<>();
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities capability = manager.getNetworkCapabilities(network);
            if (capability == null || !capability.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || !capability.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
            LinkProperties properties = manager.getLinkProperties(network);
            if (properties == null) continue;
            for (LinkAddress local : properties.getLinkAddresses()) {
                InetAddress address = local.getAddress();
                if (isPublic(address) && found.size() < 4) found.add(address);
            }
        }
        return found;
    }

    private boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isSiteLocalAddress()
                || address.isLinkLocalAddress() || address.isMulticastAddress()) return false;
        byte[] raw = address.getAddress();
        if (address instanceof Inet6Address) return (raw[0] & 0xE0) == 0x20;
        int a = raw[0] & 255, b = raw[1] & 255, c = raw[2] & 255;
        return a > 0 && a < 224 && !(a == 100 && b >= 64 && b < 128)
                && !(a == 192 && b == 0 && (c == 0 || c == 2))
                && !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
                && !(a == 203 && b == 0 && c == 113);
    }

    private String url(InetAddress address) {
        String host = address.getHostAddress().split("%", 2)[0];
        return "https://" + (address instanceof Inet6Address ? "[" + host + "]" : host) + ":" + PORT;
    }

    private void handle(SSLSocket client) {
        try (client) {
            try {
                client.startHandshake();
                Request request = read(new BufferedInputStream(client.getInputStream()));
                boolean sender = secureEquals(request.code(), codes.sender());
                if (!sender && !secureEquals(request.code(), codes.receiver())) {
                    throw new HostDatabase.Problem(401, "Invalid invitation");
                }
                reply(client, 200, db.access(request.route(), sender, request.body()));
            } catch (HostDatabase.Problem error) {
                reply(client, error.status, new JSONObject().put("error", error.getMessage()));
            } catch (org.json.JSONException error) {
                reply(client, 400, new JSONObject().put("error", "Invalid JSON"));
            }
        } catch (javax.net.ssl.SSLException error) {
            android.util.Log.e("DuetHost", "TLS handshake failed: " + error.getClass().getSimpleName()
                    + ": " + error.getMessage(), error);
        } catch (IOException ignored) {
            // Connection ended or timed out.
        } catch (Exception error) {
            android.util.Log.w("DuetHost", "Host request failed", error);
        }
    }

    private boolean secureEquals(String first, String second) {
        return MessageDigest.isEqual(first.getBytes(StandardCharsets.US_ASCII),
                second.getBytes(StandardCharsets.US_ASCII));
    }

    private Request read(InputStream input) throws Exception {
        String[] parts = line(input).split(" ", -1);
        if (parts.length != 3 || !parts[2].matches("HTTP/1\\.[01]")) throw new HostDatabase.Problem(400, "Invalid request");
        boolean post = parts[0].equals("POST");
        String path = parts[1];
        if (!(path.equals("/tasks") && (post || parts[0].equals("GET")) || path.equals("/complete") && post)) {
            throw new HostDatabase.Problem(404, "Not found");
        }
        Map<String, String> headers = new HashMap<>();
        for (int count = 0; ; count++) {
            String row = line(input);
            if (row.isEmpty()) break;
            int split = row.indexOf(':');
            if (count >= 24 || split < 1) throw new HostDatabase.Problem(400, "Invalid headers");
            String name = row.substring(0, split).toLowerCase(Locale.ROOT);
            if (headers.put(name, row.substring(split + 1).trim()) != null) {
                throw new HostDatabase.Problem(400, "Duplicate header");
            }
        }
        String auth = headers.get("authorization");
        if (auth == null || !auth.matches("Bearer [sr]_[A-Za-z0-9_-]{32}")) {
            throw new HostDatabase.Problem(401, "Invalid invitation");
        }
        String key = auth.substring(7);
        boolean sender = secureEquals(key, codes.sender());
        if (!sender && !secureEquals(key, codes.receiver())) throw new HostDatabase.Problem(401, "Invalid invitation");
        if (!post) return new Request(path, key, null);
        if (headers.containsKey("transfer-encoding")) throw new HostDatabase.Problem(400, "Unsupported encoding");
        int length;
        try {
            length = Integer.parseInt(headers.get("content-length"));
        } catch (NumberFormatException error) {
            throw new HostDatabase.Problem(400, "Invalid content length");
        }
        if (length <= 0 || length > MAX_BODY) throw new HostDatabase.Problem(413, "Invalid request size");
        byte[] content = new byte[length];
        for (int offset = 0; offset < length;) {
            int read = input.read(content, offset, length - offset);
            if (read < 0) throw new EOFException();
            offset += read;
        }
        return new Request(path, key, new JSONObject(new String(content, StandardCharsets.UTF_8)));
    }

    private String line(InputStream input) throws IOException, HostDatabase.Problem {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        for (int i = 0; i < MAX_LINE; i++) {
            int byteValue = input.read();
            if (byteValue < 0) throw new EOFException();
            if (byteValue == '\r' && input.read() == '\n') {
                return new String(text.toByteArray(), StandardCharsets.US_ASCII);
            }
            if (byteValue < 32 || byteValue > 126) throw new HostDatabase.Problem(400, "Invalid HTTP line");
            text.write(byteValue);
        }
        throw new HostDatabase.Problem(400, "HTTP line too long");
    }

    private void reply(SSLSocket client, int status, JSONObject payload) throws IOException {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Error")
                + "\r\nContent-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: "
                + bytes.length + "\r\nConnection: close\r\n\r\n";
        var stream = client.getOutputStream();
        stream.write(header.getBytes(StandardCharsets.US_ASCII));
        stream.write(bytes);
        stream.flush();
    }

    private static void close(java.io.Closeable socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public void onDestroy() {
        refresh.shutdownNow();
        synchronized (listeners) {
            for (SSLServerSocket server : listeners.values()) close(server);
            listeners.clear();
        }
        acceptors.shutdownNow();
        // Drain queued accepted sockets so their handlers close them, even during shutdown.
        requests.shutdown();
        state = new State("", new ArrayList<>(), "");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()) && enabled(context)) {
                context.startForegroundService(new Intent(context, PhoneHostService.class));
            }
        }
    }
}
