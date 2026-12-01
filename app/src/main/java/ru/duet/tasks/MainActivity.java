package ru.duet.tasks;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static ru.duet.tasks.TaskApi.Link;
import static ru.duet.tasks.TaskApi.Task;

public final class MainActivity extends Activity {
    private static final int PAPER = Color.rgb(250,246,241);
    private static final int INK = Color.rgb(42,32,31);
    private static final int MUTED = Color.rgb(112,91,87);
    private static final int WINE = Color.rgb(139,48,61);
    private static final int ROSE = Color.rgb(246,224,220);
    private static final int LINE = Color.rgb(232,216,209);
    private static final int WHITE = Color.rgb(255,253,250);
    private static final int GREEN = Color.rgb(60,91,67);
    private static final Typeface SERIF = Typeface.create("serif", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private enum Screen { LIST, WRITE, PAIR }
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            updateHost();
            if (link != null && page == Screen.LIST && !busy) synchronize();
            ui.postDelayed(this, 4000);
        }
    };
    private SharedPreferences prefs;
    private List<Task> demo = new ArrayList<>();
    private List<Task> shared = new ArrayList<>();
    private Link link;
    private PairInvite.Credentials pendingInvite;
    private boolean autoConnect;
    private Screen page = Screen.LIST;
    private boolean sent;
    private boolean completed;
    private boolean busy;
    private boolean connected;
    private boolean destroyed;
    private String syncMessage = "";
    private PhoneHostService.State lastHost;
    private String draftId;
    private String draftTitle = "";
    private String draftNote = "";
    private ScrollView scroll;
    private TextView syncLabel;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("duet", MODE_PRIVATE);
        demo = loadTasks("demo");
        if (!prefs.contains("demo")) {
            demo.add(new Task("sample-1", "Забрать заказ", "Пункт выдачи работает до 21:00.", false));
            demo.add(new Task("sample-2", "Захватить чай", "Тот самый зелёный, если будет.", false));
            demo.add(new Task("sample-3", "Забронировать столик", "На двоих, в субботу вечером.", true));
            saveTasks("demo", demo);
        }
        try {
            link = Link.parse(prefs.getString("base", ""), prefs.getString("code", ""), prefs.getString("pin", ""));
            shared = loadTasks("shared");
            sent = link.sender();
        } catch (IllegalArgumentException ignored) {
            link = null;
        }
        render(false);
        handleInvite(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleInvite(intent);
    }

    private void handleInvite(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        android.net.Uri data = intent.getData();
        if (data == null || !"duet".equals(data.getScheme()) || !"join".equals(data.getHost())) return;
        try {
            pendingInvite = PairInvite.parse(data.toString());
            autoConnect = !pendingInvite.endpoint().isEmpty();
            android.widget.Toast.makeText(this, autoConnect
                            ? "Ссылка приглашения открыта. Подключаюсь…"
                            : "Ссылка приглашения открыта. Введите адрес телефона-хоста.",
                    android.widget.Toast.LENGTH_LONG).show();
            open(Screen.PAIR);
        } catch (IllegalArgumentException error) {
            android.widget.Toast.makeText(this, error.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (PhoneHostService.enabled(this)) PhoneHostService.enable(this);
        ui.post(ticker);
    }

    @Override protected void onStop() {
        ui.removeCallbacks(ticker);
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        io.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (page == Screen.LIST) {
            super.onBackPressed();
        } else {
            open(Screen.LIST);
        }
    }

    private List<Task> loadTasks(String key) {
        try {
            return TaskApi.decode(new JSONArray(prefs.getString(key, "[]")));
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
    }

    private void saveTasks(String key, List<Task> values) {
        try {
            prefs.edit().putString(key, TaskApi.encode(values).toString()).apply();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private List<Task> tasks() { return link == null ? demo : shared; }

    private void updateHost() {
        if (!PhoneHostService.enabled(this)) return;
        PhoneHostService.State now = PhoneHostService.state();
        if (link == null && !now.pin().isEmpty()) {
            PhoneHostService.Codes codes = PhoneHostService.codes(this);
            link = Link.parse("https://127.0.0.1:" + PhoneHostService.PORT, codes.receiver(), now.pin());
            remember(link);
            sent = false;
            completed = false;
            if (page == Screen.LIST) render(true);
        }
        if (page == Screen.PAIR && !now.equals(lastHost)) render(true);
        lastHost = now;
    }

    private void remember(Link value) {
        prefs.edit().putString("base", value.base()).putString("code", value.code())
                .putString("pin", value.pin()).apply();
    }

    private void disconnect() {
        pendingInvite = null;
        autoConnect = false;
        prefs.edit().remove("base").remove("code").remove("pin").remove("shared").apply();
        link = null;
        shared = new ArrayList<>();
        connected = false;
        syncMessage = "";
        sent = false;
        completed = false;
        open(Screen.LIST);
    }

    private void updateShared(List<Task> values) {
        shared = values;
        saveTasks("shared", values);
        connected = true;
        syncMessage = "";
    }

    private void synchronize() {
        Link active = link;
        work(() -> TaskApi.fetch(active), values -> {
            boolean changed = !shared.equals(values);
            updateShared(values);
            if (page == Screen.LIST) {
                if (changed) render(true);
                else refreshSyncLabel();
            }
        }, error -> {
            connected = false;
            syncMessage = "Связь потеряна · показана последняя копия";
            if (page == Screen.LIST) refreshSyncLabel();
        });
    }

    private interface Request { List<Task> request() throws Exception; }
    private interface Success { void show(List<Task> values); }
    private interface Failure { void show(String error); }

    private void work(Request request, Success success, Failure failure) {
        if (busy) return;
        busy = true;
        io.execute(() -> {
            try {
                List<Task> result = request.request();
                ui.post(() -> {
                    busy = false;
                    if (!destroyed) success.show(result);
                });
            } catch (Exception error) {
                String message = error.getMessage();
                String detail;
                if (error instanceof javax.net.ssl.SSLException) {
                    Throwable cause = error.getCause();
                    String reason = cause != null && cause.getMessage() != null
                            ? cause.getMessage() : message;
                    if (reason != null && reason.contains("does not match the invitation")) {
                        detail = "Сертификат телефона-хоста изменился. Создайте новое приглашение и отправьте его заново.";
                    } else {
                        detail = "Ошибка TLS: " + (reason != null ? reason : "не удалось проверить сертификат хоста");
                    }
                } else {
                    detail = message != null && (message.startsWith("Сервер")
                            || message.startsWith("Это действие") || message.startsWith("Эта задача"))
                            ? message : "Нет связи с сервером. Проверьте адрес и сеть.";
                }
                ui.post(() -> {
                    busy = false;
                    if (!destroyed) failure.show(detail);
                });
            }
        });
    }

    private void open(Screen screen) {
        page = screen;
        render(false);
    }

    private void render(boolean keepScroll) {
        int position = keepScroll && scroll != null ? scroll.getScrollY() : 0;
        syncLabel = null;
        LinearLayout shell = column();
        shell.setBackgroundColor(PAPER);
        setContentView(shell);
        shell.addView(topBar());
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        shell.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout content = column();
        content.setPadding(dp(22), dp(12), dp(22), dp(22));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        switch (page) {
            case LIST -> list(content, shell);
            case WRITE -> write(content);
            case PAIR -> pair(content);
        }
        if (position > 0) scroll.post(() -> scroll.scrollTo(0, position));
    }

    private View topBar() {
        LinearLayout header = row();
        header.setPadding(dp(22), dp(5), dp(22), dp(6));
        if (page != Screen.LIST) {
            TextView back = action("←  Назад", 14, WINE, PAPER, 12, () -> open(Screen.LIST));
            header.addView(back, new LinearLayout.LayoutParams(-2, dp(48)));
        } else {
            Glyph mark = new Glyph(this, "brand", WINE);
            mark.setBackground(box(ROSE, 13, null));
            header.addView(mark, new LinearLayout.LayoutParams(dp(40), dp(40)));
            TextView name = text("Дуэт", 24, INK, SERIF);
            LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(0, -2, 1);
            nameParams.leftMargin = dp(10);
            header.addView(name, nameParams);
            TextView pair = action("Пара", 14, WINE, WHITE, 14, () -> open(Screen.PAIR));
            pair.setContentDescription("Настройки пары");
            header.addView(pair, new LinearLayout.LayoutParams(dp(74), dp(48)));
        }
        return header;
    }

    private void list(LinearLayout content, LinearLayout shell) {
        String date = LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, d MMMM", new Locale("ru")));
        label(content, date.substring(0,1).toUpperCase(new Locale("ru")) + date.substring(1), 13, MUTED, MEDIUM, 0);
        label(content, sent ? "Отправленные" : "Входящие", 43, INK, SERIF, 5);
        syncLabel = label(content, "", 13, MUTED, null, 6);
        refreshSyncLabel();

        int open = 0;
        for (Task task : tasks()) if (!task.done()) open++;
        LinearLayout summary = row();
        summary.setPadding(dp(17), dp(12), dp(13), dp(12));
        summary.setBackground(box(ROSE, 20, null));
        add(content, summary, -2, 19);
        LinearLayout summaryText = column();
        summary.addView(summaryText, new LinearLayout.LayoutParams(0,-2,1));
        label(summaryText, "В работе", 13, WINE, MEDIUM, 0);
        label(summaryText, countLine(open), 22, INK, SERIF, 3);
        Glyph motif = new Glyph(this, "brand", WINE);
        summary.addView(motif, new LinearLayout.LayoutParams(dp(57), dp(48)));

        LinearLayout filters = row();
        add(content, filters, dp(48), 17);
        filter(filters, "В работе · " + open, !completed, false);
        filter(filters, "Готово · " + (tasks().size() - open), completed, true);

        boolean empty = true;
        for (Task task : tasks()) {
            if (task.done() == completed) {
                empty = false;
                add(content, taskCard(task), -2, 8);
            }
        }
        if (empty) {
            LinearLayout emptyBox = column();
            emptyBox.setPadding(dp(16),dp(15),dp(16),dp(15));
            emptyBox.setBackground(box(WHITE, 18, LINE));
            add(content, emptyBox,-2,8);
            label(emptyBox, completed ? "Здесь будут выполненные задачи"
                    : sent ? "Отправьте первую задачу" : "Новых задач пока нет", 16, INK, MEDIUM, 0);
        }

        if (sent) {
            LinearLayout dock = column();
            dock.setPadding(dp(22), dp(8), dp(22), dp(9));
            TextView compose = action("+  Новая задача", 16, WHITE, WINE, 17, () -> {
                if (draftId == null) draftId = UUID.randomUUID().toString();
                open(Screen.WRITE);
            });
            dock.addView(compose, new LinearLayout.LayoutParams(-1, dp(52)));
            shell.addView(dock);
        }
        if (link == null) {
            LinearLayout tabs = row();
            tabs.setPadding(dp(15), dp(4), dp(15), dp(6));
            tabs.setBackgroundColor(WHITE);
            shell.addView(tabs, new LinearLayout.LayoutParams(-1, dp(62)));
            tab(tabs, "Входящие", false);
            tab(tabs, "Отправленные", true);
        }
    }

    private void refreshSyncLabel() {
        if (syncLabel == null) return;
        syncLabel.setText(link == null ? "Демо на этом телефоне"
                : !syncMessage.isEmpty() ? syncMessage
                : connected ? "Задачи синхронизированы" : "Подключаюсь к паре…");
        syncLabel.setTextColor(link != null && connected ? GREEN : MUTED);
    }

    private String countLine(int number) {
        int mod = number % 100;
        int digit = number % 10;
        String unit = mod > 10 && mod < 15 ? "задач" : digit == 1 ? "задача" : digit >= 2 && digit <= 4 ? "задачи" : "задач";
        return number + " " + unit;
    }

    private void tab(LinearLayout tabs, String title, boolean value) {
        TextView item = action(title, 14, sent == value ? WINE : MUTED, sent == value ? ROSE : WHITE, 15, () -> {
            sent = value;
            completed = false;
            render(false);
        });
        item.setSelected(sent == value);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
        params.setMargins(dp(4),0,dp(4),0);
        tabs.addView(item, params);
    }

    private void filter(LinearLayout filters, String title, boolean active, boolean value) {
        TextView chip = action(title, 13, active ? WHITE : MUTED, active ? WINE : WHITE, 13, () -> {
            completed = value;
            render(false);
        });
        chip.setPadding(dp(13),0,dp(13),0);
        chip.setSelected(active);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(44));
        params.rightMargin = dp(8);
        filters.addView(chip, params);
    }

    private View taskCard(Task task) {
        LinearLayout card = row();
        card.setGravity(Gravity.TOP);
        card.setPadding(dp(10),dp(9),dp(13),dp(9));
        card.setBackground(box(WHITE, 17, LINE));
        Glyph state = new Glyph(this, task.done() ? "done" : "check", task.done() ? GREEN : WINE);
        card.addView(state, new LinearLayout.LayoutParams(dp(48),dp(48)));
        if (!sent) {
            String description = (task.done() ? "Вернуть в работу: " : "Отметить выполненной: ") + task.title();
            state.setContentDescription(description);
            state.setFocusable(true);
            state.setBackground(clickable(WHITE, 14));
            state.setOnClickListener(v -> toggle(task));
        }
        LinearLayout words = column();
        words.setPadding(dp(4), dp(6),0,dp(6));
        card.addView(words,new LinearLayout.LayoutParams(0,-2,1));
        label(words, task.title(), 17, INK, MEDIUM, 0);
        if (!task.note().isEmpty()) label(words, task.note(),14, MUTED,null,5);
        if (sent) label(words, task.done() ? "Выполнена" : "Ожидает выполнения", 12, task.done() ? GREEN : WINE, MEDIUM, 7);
        return card;
    }

    private void toggle(Task task) {
        boolean next = !task.done();
        if (link == null) {
            int index = demo.indexOf(task);
            if (index >= 0) demo.set(index, task.withDone(next));
            saveTasks("demo", demo);
            render(true);
        } else {
            if (busy) {
                android.widget.Toast.makeText(this, "Подождите завершения синхронизации", android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            Link active = link;
            work(() -> TaskApi.complete(active, task.id(), next), result -> {
                updateShared(result);
                if (page == Screen.LIST) render(true);
            }, error -> {
                android.widget.Toast.makeText(this,error,android.widget.Toast.LENGTH_LONG).show();
            });
        }
    }

    private void write(LinearLayout content) {
        label(content, "Новая задача", 38, INK, SERIF, 1);
        label(content, link == null ? "Появится во входящих этого демо" : "Появится во входящих у получателя", 15, MUTED, null, 8);
        label(content, "Что нужно сделать", 14, INK, MEDIUM, 25);
        EditText title = field("Например, забрать заказ", draftTitle, 100, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        add(content, title, -2, 7);
        label(content,"Подробности",14,INK,MEDIUM,17);
        EditText note = field("Адрес, время или всё, что важно", draftNote, 400, true, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        add(content, note,-2,7);
        title.addTextChangedListener(new DraftWatcher(value -> draftTitle = value));
        note.addTextChangedListener(new DraftWatcher(value -> draftNote = value));
        TextView message = label(content,"",14,WINE,MEDIUM,12);
        TextView submit = action("Отправить задачу", 16, WHITE, WINE, 17, () -> {
            if (busy) { message.setText("Подождите завершения синхронизации."); return; }
            String name = draftTitle.trim();
            if (name.isEmpty()) { title.setError("Введите название задачи"); return; }
            Task task = new Task(draftId, name, draftNote.trim(), false);
            hideKeyboard(title);
            if (link == null) {
                demo.add(0, task);
                saveTasks("demo",demo);
                sentTask();
                return;
            }
            message.setText("Отправляю…");
            Link active = link;
            work(() -> TaskApi.create(active, task), values -> {
                updateShared(values);
                sentTask();
            }, message::setText);
        });
        add(content,submit,dp(54),12);
        content.setFocusableInTouchMode(true);
        content.requestFocus();
    }

    private void sentTask() {
        draftTitle="";
        draftNote="";
        draftId=null;
        completed=false;
        if (page == Screen.WRITE) open(Screen.LIST);
        android.widget.Toast.makeText(this,"Задача отправлена",android.widget.Toast.LENGTH_SHORT).show();
    }

    private void pair(LinearLayout content) {
        label(content,"Ваша пара",38,INK,SERIF,1);
        if (PhoneHostService.enabled(this)) {
            showHost(content);
            return;
        }
        if (link != null) {
            label(content, sent ? "Подключено для отправки" : "Подключено для получения",17,GREEN,MEDIUM,13);
            label(content,link.base(),14,MUTED,null,8);
            TextView disconnect = action("Вернуться в демо", 15, WINE, ROSE, 16, () -> {
                if (busy) return;
                disconnect();
            });
            add(content,disconnect,dp(52),24);
            return;
        }
        label(content, pendingInvite == null
                        ? "Вставьте ссылку приглашения и адрес телефона-хоста."
                        : "Ссылка приглашения уже открыта. Осталось ввести адрес телефона-хоста.",
                15,MUTED,null,8);
        label(content,"Ссылка приглашения",14,INK,MEDIUM,23);
        String preset = pendingInvite == null ? ""
                : PairInvite.link(pendingInvite.code(), pendingInvite.pin());
        EditText code = field("duet://join/...",preset,340,false,InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        add(content,code,-2,7);
        label(content,"Адрес телефона-хоста",14,INK,MEDIUM,15);
        String endpointPreset = pendingInvite == null ? "" : pendingInvite.endpoint();
        EditText base = field("https://[::1]:8765",endpointPreset,220,false,InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        add(content,base,-2,7);
        TextView message = label(content,"",14,WINE,MEDIUM,12);
        TextView connect = action("Подключиться",16,WHITE,WINE,17, () -> {
            if (busy) return;
            try {
                Link newLink = Link.parseInvitation(base.getText().toString(), code.getText().toString().trim());
                hideKeyboard(code);
                message.setText("Проверяю подключение…");
                work(() -> TaskApi.fetch(newLink), values -> {
                    link = newLink;
                    sent = link.sender();
                    completed = false;
                    remember(link);
                    pendingInvite = null;
                    updateShared(values);
                    open(Screen.LIST);
                }, message::setText);
            } catch (IllegalArgumentException error) {
                String errorText = error.getMessage();
                message.setText(errorText != null && (errorText.startsWith("Введите") || errorText.startsWith("Для") || errorText.startsWith("Проверьте"))
                    ? errorText : "Проверьте формат адреса сервера.");
            }
        });
        add(content,connect,dp(54),12);
        if (autoConnect) {
            autoConnect = false;
            ui.post(connect::performClick);
        }
        TextView host = action("Сделать этот телефон хостом", 15, WINE, ROSE, 16, () -> {
            if (busy) return;
            PhoneHostService.enable(this);
            open(Screen.PAIR);
        });
        add(content,host,dp(54),12);
        content.setFocusableInTouchMode(true);
        content.requestFocus();
    }

    private void showHost(LinearLayout content) {
        PhoneHostService.State status = PhoneHostService.state();
        label(content, "Этот телефон — хост", 17, GREEN, MEDIUM, 13);
        if (!status.error().isEmpty()) {
            label(content, status.error(), 15, WINE, null, 8);
        } else if (status.pin().isEmpty()) {
            label(content, "Запускается…", 15, MUTED, null, 8);
        } else if (status.urls().isEmpty()) {
            label(content, "Мобильная сеть пока не выдала публичный адрес. Для связи из другой сети нужен доступный адрес оператора.", 15, MUTED, null, 8);
        } else {
            label(content, "Отправьте ссылку приглашения и адрес телефона-хоста отдельными сообщениями.", 15, MUTED, null, 8);
            for (String endpoint : status.urls()) {
                boolean ipv6 = endpoint.startsWith("https://[");
                TextView address = label(content, "Адрес хоста: " + endpoint, 14, MUTED, null, 8);
                address.setTextIsSelectable(true);
                TextView share = action(ipv6 ? "Поделиться ссылкой (IPv6)" : "Поделиться ссылкой (IPv4)",
                        15, WHITE, WINE, 16, () -> {
                    String code = PhoneHostService.codes(this).sender();
                    Intent message = new Intent(Intent.ACTION_SEND).setType("text/plain");
                    message.putExtra(Intent.EXTRA_TEXT, PairInvite.link(code, status.pin(), endpoint));
                    startActivity(Intent.createChooser(message, "Ссылка приглашения в «Дуэт»"));
                });
                add(content, share, dp(52), 12);
            }
        }
        TextView stop = action("Остановить хост", 15, WINE, ROSE, 16, () -> {
            if (busy) return;
            PhoneHostService.disable(this);
            disconnect();
        });
        add(content,stop,dp(52),24);
    }

    private void hideKeyboard(View field) {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(),0);
    }

    private EditText field(String hint, String value, int limit, boolean multiline, int inputType) {
        EditText field = new EditText(this);
        field.setTextSize(16);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setSingleLine(!multiline);
        field.setInputType(inputType);
        field.setFilters(new InputFilter[] { new InputFilter.LengthFilter(limit) });
        field.setMinHeight(dp(multiline ? 104 : 54));
        field.setGravity(multiline ? Gravity.TOP : Gravity.CENTER_VERTICAL);
        field.setPadding(dp(14),dp(13),dp(14),dp(13));
        field.setBackground(box(WHITE,14,LINE));
        field.setHint(hint);
        field.setText(value);
        return field;
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private LinearLayout row() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void add(LinearLayout parent, View view, int height, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1,height);
        params.topMargin=dp(margin);
        parent.addView(view,params);
    }

    private TextView text(String value, int size, int color, Typeface font) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (font != null) text.setTypeface(font);
        return text;
    }

    private TextView label(LinearLayout out, String value, int size, int color, Typeface font, int margin) {
        TextView text = text(value,size,color,font);
        add(out,text,-2,margin);
        return text;
    }

    private TextView action(String title,int size,int fg,int bg,int radius,Runnable click) {
        TextView button = text(title,size,fg,MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setBackground(clickable(bg,radius));
        button.setFocusable(true);
        button.setOnClickListener(view -> click.run());
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host,info);
                info.setClassName("android.widget.Button");
            }
        });
        return button;
    }

    private GradientDrawable box(int bg,int radius,Integer stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(bg);
        shape.setCornerRadius(dp(radius));
        if (stroke != null) shape.setStroke(dp(1),stroke);
        return shape;
    }

    private RippleDrawable clickable(int bg,int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x288B303D),box(bg,radius,null),null);
    }

    private static final class DraftWatcher implements android.text.TextWatcher {
        private final java.util.function.Consumer<String> receive;
        DraftWatcher(java.util.function.Consumer<String> receive) { this.receive = receive; }
        @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
        @Override public void onTextChanged(CharSequence s,int start,int before,int count) { receive.accept(s.toString()); }
        @Override public void afterTextChanged(android.text.Editable s) {}
    }

    private final class Glyph extends View {
        private final String kind;
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path tick = new Path();
        private final int color;

        Glyph(Context context, String kind, int color) {
            super(context);
            this.kind = kind;
            this.color = color;
            tick.moveTo(-4,0);
            tick.lineTo(-1,3);
            tick.lineTo(5,-4);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.translate(getWidth()/2f,getHeight()/2f);
            float scale = Math.min(getWidth(), getHeight())/48f;
            canvas.scale(scale,scale);
            brush.setColor(color);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(1.7f);
            brush.setStrokeCap(Paint.Cap.ROUND);
            brush.setStrokeJoin(Paint.Join.ROUND);
            if (kind.equals("brand")) {
                canvas.drawOval(-17,-8,3,8,brush);
                canvas.drawOval(-3,-8,17,8,brush);
                canvas.drawLine(-6,0,6,0,brush);
            } else {
                if (kind.equals("done")) {
                    brush.setColor(0xFFE7EFE6);
                    brush.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(0,0,12,brush);
                    brush.setColor(color);
                    brush.setStyle(Paint.Style.STROKE);
                    canvas.drawPath(tick,brush);
                } else {
                    canvas.drawCircle(0,0,10,brush);
                }
            }
            canvas.restore();
        }
    }
}
