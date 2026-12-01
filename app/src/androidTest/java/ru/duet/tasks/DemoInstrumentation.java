package ru.duet.tasks;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class DemoInstrumentation extends Instrumentation {
    private static final String TITLE = "Забрать заказ";
    private static final String SAMPLE = "Забрать заказ по пути домой";
    private String mode;
    private Activity activity;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        mode = arguments == null ? "" : arguments.getString("mode", "demo");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Intent intent = new Intent(getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            activity = startActivitySync(intent);
            waitForIdleSync();
            if ("invite".equals(mode)) invite(result);
            else if ("host".equals(mode)) host(result);
            else demo(result);
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError error) {
            result.putString("stream", "\nDuet test failed: " + error);
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void invite(Bundle result) {
        String code = "s_abcdefghijklmnopqrstuvwxyz123456";
        String pin = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String host = "https://[2001:db8::1]:8765";
        String link = PairInvite.link(code, pin, host);
        PairInvite.Credentials parsed = PairInvite.parse(link);
        if (!code.equals(parsed.code()) || !pin.equals(parsed.pin())
                || !host.equals(parsed.endpoint())) {
            throw new AssertionError("Invite link round trip failed");
        }
        String legacy = PairInvite.link(code, pin);
        if (!PairInvite.parse(legacy).endpoint().isEmpty()) {
            throw new AssertionError("Legacy invite link changed");
        }
        result.putString("stream", "\nDuet invite link: " + link + "\n");
    }

    private void demo(Bundle result) throws Exception {
        require("Демо на этом телефоне");
        click("Отправленные");
        click("+  Новая задача");
        runOnMainSync(() -> {
            List<EditText> fields = new ArrayList<>();
            fieldList(activity.getWindow().getDecorView(), fields);
            if (fields.size() != 2) throw new AssertionError("Expected two task fields");
            fields.get(0).setText(SAMPLE);
            fields.get(1).setText("Пункт выдачи открыт до 21:00.");
        });
        capture("01-send.png");
        click("Отправить задачу");
        require(SAMPLE);
        require("Ожидает выполнения");
        click("Входящие");
        require(SAMPLE);
        capture("02-inbox.png");
        click("Отметить выполненной: " + SAMPLE);
        clickPrefix("Готово · ");
        require(SAMPLE);
        capture("03-done.png");
        click("Отправленные");
        clickPrefix("Готово · ");
        require(SAMPLE);
        require("Выполнена");
        result.putString("stream", "\nDuet demo: sent, displayed, marked complete, sender saw completion.\n");
    }

    private void host(Bundle result) throws Exception {
        click("Пара");
        if (!PhoneHostService.enabled(getTargetContext())) click("Сделать этот телефон хостом");
        PhoneHostService.State state = PhoneHostService.state();
        long limit = SystemClock.elapsedRealtime() + 20000;
        while (state.pin().isEmpty() && state.error().isEmpty() && SystemClock.elapsedRealtime() < limit) {
            SystemClock.sleep(350);
            state = PhoneHostService.state();
        }
        if (state.pin().isEmpty()) throw new AssertionError("Phone host did not start: " + state.error());
        PhoneHostService.Codes codes = PhoneHostService.codes(getTargetContext());
        String local = "https://127.0.0.1:" + PhoneHostService.PORT;
        TaskApi.Link sender = TaskApi.Link.parse(local, codes.sender(), state.pin());
        TaskApi.Link receiver = TaskApi.Link.parse(local, codes.receiver(), state.pin());
        String title = "Задача с сервера телефона";
        String wrong = (state.pin().startsWith("0") ? "1" : "0") + state.pin().substring(1);
        try {
            TaskApi.fetch(TaskApi.Link.parse(local, codes.sender(), wrong));
            throw new AssertionError("Wrong certificate pin was accepted");
        } catch (javax.net.ssl.SSLException expected) {}
        String id = UUID.randomUUID().toString();
        TaskApi.Task task = new TaskApi.Task(id, title, "Проверка защищённого обмена", false);
        if (!TaskApi.create(sender, task).contains(task)) throw new AssertionError("Sender write missing");
        if (!TaskApi.fetch(receiver).contains(task)) throw new AssertionError("Receiver read missing");
        try {
            TaskApi.complete(sender, id, true);
            throw new AssertionError("Sender updated receiver status");
        } catch (java.io.IOException expected) {
            if (!expected.getMessage().contains("недоступно")) throw expected;
        }
        click("←  Назад");
        waitFor("Отметить выполненной: " + title, 18000);
        click("Отметить выполненной: " + title);
        for (long end = SystemClock.elapsedRealtime() + 18000; SystemClock.elapsedRealtime() < end;) {
            if (TaskApi.fetch(sender).contains(task.withDone(true))) {
                int v4 = 0, v6 = 0;
                for (String endpoint : state.urls()) {
                    if (endpoint.startsWith("https://[")) v6++;
                    else v4++;
                }
                result.putString("stream", "\nPhone host TLS, separate sender/receiver roles and status callback verified."
                        + " Cellular IPv4 listeners=" + v4 + ", IPv6 listeners=" + v6 + ".\n");
                return;
            }
            SystemClock.sleep(500);
        }
        throw new AssertionError("Completion did not reach sender");
    }

    private void fieldList(View view, List<EditText> fields) {
        if (view instanceof EditText edit && view.isShown()) fields.add(edit);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) fieldList(group.getChildAt(i), fields);
        }
    }

    private View find(View view, String text, boolean prefix, boolean clickable) {
        if (view.isShown() && (!clickable || view.isClickable())) {
            CharSequence actual = view instanceof TextView label ? label.getText() : view.getContentDescription();
            if (actual != null && (prefix ? actual.toString().startsWith(text) : text.contentEquals(actual))) return view;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), text, prefix, clickable);
                if (found != null) return found;
            }
        }
        return null;
    }

    private boolean exists(String text) {
        boolean[] found = {false};
        runOnMainSync(() -> found[0] = find(activity.getWindow().getDecorView(), text, false, false) != null);
        return found[0];
    }

    private void require(String text) {
        if (!exists(text)) throw new AssertionError("Unexpected UI content: " + text);
    }

    private void waitFor(String text, int milliseconds) {
        long end = SystemClock.elapsedRealtime() + milliseconds;
        while (SystemClock.elapsedRealtime() < end) {
            if (exists(text)) return;
            SystemClock.sleep(300);
        }
        throw new AssertionError("Timed out waiting for " + text);
    }

    private void click(String text) { tap(text, false); }
    private void clickPrefix(String text) { tap(text, true); }

    private void tap(String text, boolean prefix) {
        runOnMainSync(() -> {
            View button = find(activity.getWindow().getDecorView(), text, prefix, true);
            if (button == null) throw new AssertionError("Missing Duet action: " + text);
            button.performClick();
        });
        waitForIdleSync();
    }

    private void capture(String name) throws Exception {
        waitForIdleSync();
        SystemClock.sleep(1800);
        Bitmap frame = getUiAutomation().takeScreenshot();
        if (frame == null) throw new AssertionError("Screen capture unavailable");
        File folder = new File(getTargetContext().getFilesDir(), "duet-demo");
        if (!folder.isDirectory() && !folder.mkdirs()) throw new AssertionError("Cannot create screenshot directory");
        try (FileOutputStream stream = new FileOutputStream(new File(folder, name))) {
            if (!frame.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw new AssertionError("PNG encoding failed");
        } finally {
            frame.recycle();
        }
    }
}
