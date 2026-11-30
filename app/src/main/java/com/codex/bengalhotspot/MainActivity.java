package com.codex.bengalhotspot;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.graphics.drawable.Icon;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.content.pm.PackageManager;
import android.graphics.Rect;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean activityResumed;
    private boolean clientEventsRegistered;
    private boolean startupAccessReady;
    private final Runnable refreshAfterClientEvent = () -> {
        if (activityResumed && startupAccessReady) refreshClients(false, false);
    };
    private final BroadcastReceiver clientChangeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            mainHandler.removeCallbacks(refreshAfterClientEvent);
            mainHandler.postDelayed(refreshAfterClientEvent, 1200);
            if (intent.getBooleanExtra("active", false)) {
                // Association can be reported before the client's DHCP exchange finishes.
                mainHandler.postDelayed(refreshAfterClientEvent, 4500);
                mainHandler.postDelayed(refreshAfterClientEvent, 10000);
            }
        }
    };
    private final List<Row> rows = new ArrayList<>();
    private EditText ssid, password, gateway, first, last;
    private CheckBox autoStart;
    private LinearLayout reservationList;
    private LinearLayout clientsList;
    private TextView status;
    private TextView clientsStatus;
    private Button clearInactive;
    private Button start, stop;
    private Row selectedReservation;
    private boolean startupAccessCheckStarted;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        buildUi();
        restore();
        bindHotspotIdentityPersistence();
        beginStartupPermissionFlow();
        autoStart.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                try {
                    RouterConfig config = readConfig();
                    validate(config);
                    save(config);
                    AutoStartJobService.cancel(this);
                    status.setText("Автозапуск включён для следующей загрузки.");
                } catch (IllegalArgumentException e) {
                    button.setChecked(false);
                    Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
                }
            } else {
                getSharedPreferences("router", MODE_PRIVATE).edit().putBoolean("autoStart", false).apply();
                AutoStartJobService.cancel(this);
            }
        });
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        Row selected = selectedReservation;
        if (event.getAction() == MotionEvent.ACTION_DOWN && selected != null &&
                !selected.draft && !selected.editing) {
            Rect bounds = new Rect();
            boolean visible = selected.view.getGlobalVisibleRect(bounds);
            if (!visible || !bounds.contains((int) event.getRawX(), (int) event.getRawY()))
                clearReservationSelection();
        }
        return super.dispatchTouchEvent(event);
    }

    private void requestQuickSettingsTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        var prefs = getSharedPreferences("router", MODE_PRIVATE);
        StatusBarManager statusBar = getSystemService(StatusBarManager.class);
        if (statusBar == null) return;
        statusBar.requestAddTileService(
                new ComponentName(this, RouterQuickSettingsTile.class),
                "Shnabs 4g Router",
                Icon.createWithResource(this, R.drawable.ic_status_hotspot),
                getMainExecutor(),
                result -> {
                    if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                            result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                        prefs.edit().putBoolean("tileAdded", true).apply();
                        status.setText("Android принял запрос на добавление Shnabs. Проверяю, сохранила ли плитку система…");
                        worker.execute(() -> {
                            try {
                                Thread.sleep(1200);
                                boolean saved = RootController.readQuickSettingsTiles()
                                        .contains("RouterQuickSettingsTile");
                                runOnUiThread(() -> status.setText(saved
                                        ? "Плитка Shnabs сохранена в быстрых настройках."
                                        : "Прошивка приняла запрос, но не сохранила отдельную плитку Shnabs."));
                            } catch (Exception e) {
                                runOnUiThread(() -> status.setText("Запрос принят; не удалось проверить сохранение плитки."));
                            }
                        });
                    } else {
                        status.setText("Android не добавил плитку (код " + result + ").");
                    }
                });
    }

    private void beginStartupPermissionFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            clientsStatus.setText("Разрешите уведомления, затем подтвердите root-доступ Magisk.");
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 701);
            return;
        }
        requestRootAccess();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 701) requestRootAccess();
    }

    private void requestRootAccess() {
        if (startupAccessCheckStarted) return;
        startupAccessCheckStarted = true;
        clientsStatus.setText("Проверяю root-доступ Magisk…");
        worker.execute(() -> {
            try {
                String output = RootController.readClients();
                if (output.contains("AP_ACTIVE")) {
                    try {
                        RouteMonitorService.watch(this);
                        RootController.ensureClientMonitor();
                        output = RootController.readClients();
                    } catch (Exception ignored) { }
                }
                String clientOutput = output;
                List<Client> clients = parseClients(clientOutput);
                runOnUiThread(() -> {
                    startupAccessReady = true;
                    showClients(clients, clientOutput);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    startupAccessReady = true;
                    clientsStatus.setText("Для управления роутером нужен root-доступ Magisk: " + e.getMessage());
                    setRouterStateUnknown();
                });
            }
        });
    }

    private void bindHotspotIdentityPersistence() {
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { persistHotspotIdentity(false); }
        };
        ssid.addTextChangedListener(watcher);
        password.addTextChangedListener(watcher);
    }

    private void persistHotspotIdentity(boolean waitForDisk) {
        var editor = getSharedPreferences("router", MODE_PRIVATE).edit()
                .putString("ssid", ssid.getText().toString())
                .putString("password", password.getText().toString());
        if (waitForDisk) editor.commit();
        else editor.apply();
    }

    @Override protected void onPause() {
        activityResumed = false;
        mainHandler.removeCallbacks(refreshAfterClientEvent);
        if (clientEventsRegistered) {
            unregisterReceiver(clientChangeReceiver);
            clientEventsRegistered = false;
        }
        persistHotspotIdentity(true);
        if (autoStart != null && autoStart.isChecked()) {
            try {
                RouterConfig config = readConfig();
                validate(config);
                save(config);
            } catch (IllegalArgumentException e) {
                autoStart.setChecked(false);
                status.setText("Автозапуск выключен: проверьте настройки.");
            }
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        mainHandler.removeCallbacks(refreshAfterClientEvent);
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (!clientEventsRegistered) {
            IntentFilter filter = new IntentFilter(ClientStateReceiver.ACTION_REFRESH_UI);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                registerReceiver(clientChangeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(clientChangeReceiver, filter);
            clientEventsRegistered = true;
        }
        if (clientsStatus != null && startupAccessReady) refreshClients();
    }

    private void buildUi() {
        boolean wide = getResources().getConfiguration().screenWidthDp >= 700;
        int pad = dp(wide ? 10 : 10);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(page);
        setContentView(scroll);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Shnabs 4g Router");
        title.setTextSize(20);
        heading.addView(title, full());
        TextView note = new TextView(this);
        note.setText("Root-доступ Magisk нужен для точки доступа, DHCP и NAT.");
        note.setTextSize(11);
        heading.addView(note, top(2));
        if (wide) header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        else header.addView(heading, full());
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout settingsColumn = new LinearLayout(this);
        settingsColumn.setOrientation(LinearLayout.VERTICAL);
        LinearLayout clientsColumn = new LinearLayout(this);
        clientsColumn.setOrientation(LinearLayout.VERTICAL);
        content.addView(settingsColumn, full());
        content.addView(clientsColumn, full());
        page.addView(content, new LinearLayout.LayoutParams(-1, -2));

        section(settingsColumn, "Точка доступа");
        ssid = field(settingsColumn, "SSID", InputType.TYPE_CLASS_TEXT);
        password = field(settingsColumn, "Пароль WPA2", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        gateway = field(settingsColumn, "Шлюз", InputType.TYPE_CLASS_TEXT);
        LinearLayout range = new LinearLayout(this);
        first = compactField("DHCP: первый IP", InputType.TYPE_CLASS_TEXT);
        last = compactField("DHCP: последний IP", InputType.TYPE_CLASS_TEXT);
        range.addView(first, new LinearLayout.LayoutParams(0, dp(38), 1));
        LinearLayout.LayoutParams lastParams = new LinearLayout.LayoutParams(0, dp(38), 1);
        lastParams.leftMargin = dp(6);
        range.addView(last, lastParams);
        settingsColumn.addView(range, top(2));
        View.OnClickListener clearSelection = v -> clearReservationSelection();
        ssid.setOnClickListener(clearSelection);
        password.setOnClickListener(clearSelection);
        gateway.setOnClickListener(clearSelection);
        first.setOnClickListener(clearSelection);
        last.setOnClickListener(clearSelection);


        section(clientsColumn, "DHCP-резервации");
        TextView hint = new TextView(this);
        hint.setText("Нажмите запись для редактирования или удаления.");
        hint.setTextSize(12);
        clientsColumn.addView(hint, top(1));
        reservationList = new LinearLayout(this);
        reservationList.setOrientation(LinearLayout.VERTICAL);
        clientsColumn.addView(reservationList, top(2));
        Button add = new Button(this);
        add.setText("Добавить резервацию");
        compactButton(add, 36);
        add.setOnClickListener(v -> { clearReservationSelection(); addDraftRow("", "", "", null); });
        clientsColumn.addView(add, top(2));

        section(clientsColumn, "Клиенты");
        clientsStatus = new TextView(this);
        clientsStatus.setText("Подключите клиента к Wi-Fi и обновите список.");
        clientsStatus.setTextSize(12);
        clientsColumn.addView(clientsStatus, top(1));
        Button refresh = new Button(this);
        refresh.setText("Обновить клиентов");
        compactButton(refresh, 36);
        refresh.setOnClickListener(v -> { clearReservationSelection(); refreshClients(); });
        clientsColumn.addView(refresh, top(2));
        clearInactive = new Button(this);
        clearInactive.setText("Очистить неактивных");
        compactButton(clearInactive, 36);
        clearInactive.setEnabled(false);
        clearInactive.setOnClickListener(v -> refreshClients(true));
        clientsColumn.addView(clearInactive, top(2));
        clientsList = new LinearLayout(this);
        clientsList.setOrientation(LinearLayout.VERTICAL);
        clientsColumn.addView(clientsList, top(2));

        autoStart = new CheckBox(this);
        autoStart.setText("Автозапуск роутера после перезагрузки");
        autoStart.setTextSize(12);
        autoStart.setOnClickListener(clearSelection);
        settingsColumn.addView(autoStart, top(4));

        status = new TextView(this);
        status.setText("Остановлено");
        status.setTextSize(12);
        settingsColumn.addView(status, top(4));
        LinearLayout actions = new LinearLayout(this);
        start = new Button(this);
        start.setText("Запустить");
        compactButton(start, 40);
        start.setOnClickListener(v -> { clearReservationSelection(); startRouter(); });
        stop = new Button(this);
        stop.setText("Остановить");
        compactButton(stop, 40);
        stop.setOnClickListener(v -> { clearReservationSelection(); stopRouter(); });
        start.setEnabled(false);
        stop.setEnabled(false);
        actions.addView(start, new LinearLayout.LayoutParams(0, dp(40), 1));
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(0, dp(40), 1);
        stopParams.leftMargin = dp(4);
        actions.addView(stop, stopParams);
        settingsColumn.addView(actions, top(4));

        LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(-1, -2);
        footerParams.topMargin = dp(10);
        footerParams.bottomMargin = dp(2);
        page.addView(poweredByFooter(), footerParams);
    }

    private View poweredByFooter() {
        FrameLayout container = new FrameLayout(this);
        container.setPadding(0, dp(3), 0, dp(3));
        container.setAlpha(0.78f);

        TextView version = new TextView(this);
        try {
            version.setText(getPackageManager().getPackageInfo(getPackageName(), 0).versionName);
        } catch (PackageManager.NameNotFoundException ignored) { }
        version.setTextSize(8);
        container.addView(version, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL));

        TextView credit = new TextView(this);
        credit.setText("Powered by Shnabs");
        credit.setTextSize(10);
        container.addView(credit, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        return container;
    }

    private void restore() {
        var p = getSharedPreferences("router", MODE_PRIVATE);
        ssid.setText(p.getString("ssid", "shnabs"));
        password.setText(p.getString("password", ""));
        gateway.setText(p.getString("gateway", "192.168.50.1"));
        first.setText(p.getString("first", "192.168.50.20"));
        last.setText(p.getString("last", "192.168.50.200"));
        autoStart.setChecked(p.getBoolean("autoStart", false));
        status.setText(p.getString("lastStatus", "Остановлено"));
        try {
            JSONArray saved = new JSONArray(p.getString("reservations", "[]"));
            for (int i=0; i<saved.length(); i++) {
                JSONObject item = saved.getJSONObject(i);
                addRow(item.optString("mac"), item.optString("ip"), item.optString("hostname"));
            }
        } catch (Exception ignored) { }
    }

    private void addRow(String macValue, String ipValue, String nameValue) {
        addReservationRow(macValue, ipValue, nameValue, false, null, null);
    }

    private void addDraftRow(String macValue, String ipValue, String nameValue, Runnable afterSave) {
        addDraftRow(macValue, ipValue, nameValue, afterSave, null);
    }

    private void addDraftRow(String macValue, String ipValue, String nameValue, Runnable afterSave, Runnable afterDelete) {
        clearReservationSelection();
        addReservationRow(macValue, ipValue, nameValue, true, afterSave, afterDelete);
    }

    private void clearReservationSelection() {
        selectedReservation = null;
        for (Row item : rows) {
            boolean keepActions = item.draft || item.editing;
            styleReservation(item, false);
            item.actions.setVisibility(keepActions ? View.VISIBLE : View.GONE);
            item.remove.setVisibility(keepActions ? View.VISIBLE : View.GONE);
            item.edit.setVisibility(View.GONE);
            item.saveButton.setVisibility(item.draft || item.editing ? View.VISIBLE : View.GONE);
        }
    }

    private void addReservationRow(String macValue, String ipValue, String nameValue, boolean draft,
                                  Runnable afterSave, Runnable afterDelete) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.VERTICAL);
        EditText mac = compact("MAC", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        EditText ip = compact("IPv4", InputType.TYPE_CLASS_TEXT);
        EditText name = compact("Имя", InputType.TYPE_CLASS_TEXT);
        mac.setText(macValue); ip.setText(ipValue); name.setText(nameValue);
        LinearLayout fields = new LinearLayout(this);
        fields.setGravity(Gravity.CENTER_VERTICAL);
        fields.addView(mac, new LinearLayout.LayoutParams(0, dp(36), 1.2f));
        fields.addView(ip, new LinearLayout.LayoutParams(0, dp(36), 1.1f));
        fields.addView(name, new LinearLayout.LayoutParams(0, dp(36), 1f));
        line.addView(fields, full());
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        Button saveReservation = new Button(this);
        saveReservation.setText("Сохранить");
        Button remove = new Button(this);
        remove.setText(draft ? "Отмена" : "Удалить");
        Button edit = new Button(this);
        edit.setText("Редактировать");
        compactButton(edit, 38);
        compactButton(saveReservation, 38);
        compactButton(remove, 38);
        actions.addView(edit, new LinearLayout.LayoutParams(-2, dp(40)));
        actions.addView(saveReservation, new LinearLayout.LayoutParams(-2, dp(40)));
        actions.addView(remove, new LinearLayout.LayoutParams(-2, dp(40)));
        actions.setVisibility(draft ? View.VISIBLE : View.GONE);
        line.addView(actions, top(2));
        if (!draft) {
            mac.setFocusable(false); ip.setFocusable(false); name.setFocusable(false);
            mac.setFocusableInTouchMode(false); ip.setFocusableInTouchMode(false); name.setFocusableInTouchMode(false);
            mac.setCursorVisible(false); ip.setCursorVisible(false); name.setCursorVisible(false);
        }
        Row row = new Row(mac, ip, name, line, actions, edit, saveReservation, remove, draft);
        if (!draft) row.saved = reservationFromFields(row);
        rows.add(row);
        styleReservation(row, false);
        Runnable toggleSelection = () -> {
            selectedReservation = selectedReservation == row ? null : row;
            for (Row item : rows) {
                boolean selected = item == selectedReservation;
                styleReservation(item, selected);
                item.actions.setVisibility(item.draft || item.editing || selected ? View.VISIBLE : View.GONE);
                item.remove.setVisibility(item.draft || item.editing || selected ? View.VISIBLE : View.GONE);
                item.edit.setVisibility(selected && !item.draft && !item.editing ? View.VISIBLE : View.GONE);
                item.saveButton.setVisibility(item.draft || item.editing ? View.VISIBLE : View.GONE);
            }
        };
        line.setClickable(true);
        fields.setClickable(true);
        line.setOnClickListener(v -> { if (!row.draft && !row.editing) toggleSelection.run(); });
        fields.setOnClickListener(v -> { if (!row.draft && !row.editing) toggleSelection.run(); });
        View.OnClickListener selectSavedRow = v -> { if (!row.draft && !row.editing) toggleSelection.run(); };
        mac.setOnClickListener(selectSavedRow);
        ip.setOnClickListener(selectSavedRow);
        name.setOnClickListener(selectSavedRow);
        edit.setOnClickListener(v -> {
            row.editing = true;
            mac.setEnabled(true); ip.setEnabled(true); name.setEnabled(true);
            mac.setFocusable(true); ip.setFocusable(true); name.setFocusable(true);
            mac.setFocusableInTouchMode(true); ip.setFocusableInTouchMode(true); name.setFocusableInTouchMode(true);
            mac.setCursorVisible(true); ip.setCursorVisible(true); name.setCursorVisible(true);
            edit.setVisibility(View.GONE);
            saveReservation.setVisibility(View.VISIBLE);
        });
        saveReservation.setOnClickListener(v -> {
            try {
                if (row.mac.getText().toString().trim().isEmpty() || row.ip.getText().toString().trim().isEmpty())
                    throw new IllegalArgumentException("Введите MAC и IP для резервации.");
                if (row.name.getText().toString().trim().isEmpty()) row.name.setText("device" + (rows.indexOf(row) + 1));
                RouterConfig config = readConfig(row);
                validateReservations(config);
                save(config);
                row.saved = reservationFromFields(row);
                row.draft = false;
                row.editing = false;
                styleReservation(row, selectedReservation == row);
                applyLiveReservations(config);
                row.remove.setText("Удалить");
                row.mac.setFocusable(false); row.ip.setFocusable(false); row.name.setFocusable(false);
                row.mac.setFocusableInTouchMode(false); row.ip.setFocusableInTouchMode(false); row.name.setFocusableInTouchMode(false);
                row.mac.setCursorVisible(false); row.ip.setCursorVisible(false); row.name.setCursorVisible(false);
                if (selectedReservation == row) {
                    row.actions.setVisibility(View.VISIBLE);
                    row.saveButton.setVisibility(View.GONE);
                    row.edit.setVisibility(View.VISIBLE);
                    row.remove.setVisibility(View.VISIBLE);
                } else row.actions.setVisibility(View.GONE);
                if (afterSave != null) afterSave.run();
                Toast.makeText(this, "Резервация сохранена.", Toast.LENGTH_SHORT).show();
            } catch (IllegalArgumentException e) {
                Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        remove.setOnClickListener(v -> {
            Runnable delete = () -> {
                boolean wasSaved = !row.draft;
                rows.remove(row);
                if (selectedReservation == row) selectedReservation = null;
                reservationList.removeView(line);
                if (wasSaved) {
                    RouterConfig config = readConfig();
                    save(config);
                    applyLiveReservations(config);
                }
                if (afterDelete != null) afterDelete.run();
            };
            if (row.draft) delete.run();
            else {
                LinearLayout dialogContent = new LinearLayout(this);
                dialogContent.setOrientation(LinearLayout.VERTICAL);
                dialogContent.setPadding(dp(24), dp(4), dp(24), dp(4));
                TextView address = new TextView(this);
                address.setText(row.mac.getText() + " → " + row.ip.getText());
                address.setTextSize(16);
                dialogContent.addView(address, full());
                LinearLayout.LayoutParams dialogFooterParams = new LinearLayout.LayoutParams(-1, -2);
                dialogFooterParams.topMargin = dp(12);
                dialogContent.addView(poweredByFooter(), dialogFooterParams);
                new AlertDialog.Builder(this).setTitle("Удалить резервацию?")
                        .setView(dialogContent)
                        .setNegativeButton("Отмена", null).setPositiveButton("Удалить", (dialog, which) -> delete.run()).show();
            }
        });
        if (!draft) {
            saveReservation.setVisibility(View.GONE);
            remove.setVisibility(View.GONE);
            edit.setVisibility(View.GONE);
            actions.setVisibility(View.GONE);
        }
        reservationList.addView(line, top(4));
    }

    private void styleReservation(Row row, boolean selected) {
        float alpha = row.draft || row.editing || selected ? 1f : 0.62f;
        row.mac.setAlpha(alpha);
        row.ip.setAlpha(alpha);
        row.name.setAlpha(alpha);
    }

    private void applyLiveReservations(RouterConfig config) {
        worker.execute(() -> {
            try {
                RootController.reloadReservations(config);
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Резервации сохранены, но DHCP не обновлён: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    private void validateReservations(RouterConfig config) {
        long gw = ipv4(gateway.getText().toString().trim(), "Шлюз");
        List<String> seenMac = new ArrayList<>();
        List<String> seenIp = new ArrayList<>();
        for (int i = 0; i < config.reservations.size(); i++) {
            RouterConfig.Reservation r = config.reservations.get(i);
            if (!isMac(r.mac)) throw new IllegalArgumentException("Введите MAC в формате AA:BB:CC:DD:EE:FF.");
            if (!Pattern.matches("[A-Za-z0-9-]{1,63}", r.hostname)) throw new IllegalArgumentException("Имя: латиница, цифры и дефис (до 63 символов).");
            long address = ipv4(r.ip, "IP резервации");
            if (!same24(gw, address) || address == gw || address == 0xffffffffL || (address & 0xff) == 0 || (address & 0xff) == 255)
                throw new IllegalArgumentException("IP резервации должен быть доступным адресом в сети шлюза.");
            if (seenMac.contains(r.mac.toUpperCase(Locale.ROOT)) || seenIp.contains(r.ip))
                throw new IllegalArgumentException("MAC и IP должны быть уникальны.");
            seenMac.add(r.mac.toUpperCase(Locale.ROOT));
            seenIp.add(r.ip);
        }
    }

    private void validateReservation(String mac, String ip, String hostname) {
        if (!isMac(mac)) throw new IllegalArgumentException("Введите MAC в формате AA:BB:CC:DD:EE:FF.");
        if (!Pattern.matches("[A-Za-z0-9-]{1,63}", hostname)) throw new IllegalArgumentException("Имя: латиница, цифры и дефис (до 63 символов).");
        long address = ipv4(ip, "IP резервации");
        long gw = ipv4(gateway.getText().toString().trim(), "Шлюз");
        if (!same24(gw, address) || address == gw || address == 0xffffffffL || (address & 0xff) == 0 || (address & 0xff) == 255)
            throw new IllegalArgumentException("IP резервации должен быть доступным адресом в сети шлюза.");
        for (Row row : rows) {
            String rowMac = row.mac.getText().toString().trim();
            String rowIp = row.ip.getText().toString().trim();
            if (rowMac.equalsIgnoreCase(mac) || rowIp.equals(ip))
                throw new IllegalArgumentException("Такой MAC или IP уже используется в другой резервации.");
        }
    }

    private void startRouter() {
        RouterConfig c;
        try { c = readConfig(); validate(c); save(c); }
        catch (IllegalArgumentException e) { Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show(); return; }
        busy(true, "Запускаю отдельную точку, DHCP и NAT…");
        worker.execute(() -> {
            try {
                String result = RootController.start(this, c);
                getSharedPreferences("router", MODE_PRIVATE).edit().putString("lastStatus", result).apply();
                RouterNotification.show(this, "Точка доступа активна · " + c.upstream + " · " + c.ssid);
                runOnUiThread(() -> {
                    busy(false, result);
                    setRouterRunning(true);
                });
            } catch (Exception e) {
                String message = "Ошибка запуска: " + e.getMessage();
                RouterNotification.show(this, message);
                runOnUiThread(() -> {
                    busy(false, message);
                    refreshClients();
                });
            }
        });
    }

    private void stopRouter() {
        busy(true, "Останавливаю…");
        worker.execute(() -> {
            try {
                String result = RootController.stop(this);
                getSharedPreferences("router", MODE_PRIVATE).edit().putString("lastStatus", result).apply();
                RouterNotification.show(this, "Точка доступа выключена");
                runOnUiThread(() -> {
                    busy(false, result);
                    setRouterRunning(false);
                });
            } catch (Exception e) {
                String message = "Ошибка остановки: " + e.getMessage();
                RouterNotification.show(this, message);
                runOnUiThread(() -> {
                    busy(false, message);
                    refreshClients();
                });
            }
        });
    }

    private void refreshClients() { refreshClients(false); }

    private void refreshClients(boolean purge) { refreshClients(purge, true); }

    private void refreshClients(boolean purge, boolean showProgress) {
        if (showProgress) {
            clearInactive.setEnabled(false);
            clientsStatus.setText("Читаю список клиентов с устройства…");
            clientsList.removeAllViews();
        }
        worker.execute(() -> {
            try {
                String output = RootController.readClients();
                String clientOutput = output;
                List<Client> clients = parseClients(clientOutput);
                runOnUiThread(() -> showClients(clients, clientOutput, purge));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    clientsStatus.setText("Не удалось прочитать клиентов: " + e.getMessage());
                    setRouterStateUnknown();
                });
            }
        });
    }

    private List<Client> parseClients(String output) {
        Map<String, Client> stations = new LinkedHashMap<>();
        Map<String, Client> tetherClients = new LinkedHashMap<>();
        Map<String, String> neighbors = new LinkedHashMap<>();
        Map<String, Client> leases = new LinkedHashMap<>();
        Pattern tetherClientPattern = Pattern.compile("client:\\s*/([0-9]{1,3}(?:\\.[0-9]{1,3}){3})\\s+\\(([0-9a-fA-F:]{17})\\)");
        String section = "";
        long now = System.currentTimeMillis() / 1000L;
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.equals("ROUTER_STOPPED")) return new ArrayList<>();
            if (line.equals("STATIONS") || line.equals("TETHERING") || line.equals("NEIGHBORS") || line.equals("LEASES")) {
                section = line;
                continue;
            }
            String[] part = line.split("\\s+");
            if (section.equals("STATIONS") && part.length >= 2 &&
                    (part[0].equals("Station") || part[0].equals("STA")) && isMac(part[1])) {
                String mac = part[1].toUpperCase(Locale.ROOT);
                stations.put(mac, new Client(mac, "", "", true));
            } else if (section.equals("TETHERING")) {
                Matcher matcher = tetherClientPattern.matcher(line);
                while (matcher.find()) {
                    String mac = matcher.group(2).toUpperCase(Locale.ROOT);
                    String ip = matcher.group(1);
                    if (isIpv4(ip) && isMac(mac)) tetherClients.put(mac, new Client(mac, ip, "", true));
                }
            } else if (section.equals("NEIGHBORS")) {
                String ip = null, mac = null, state = "";
                if (part.length >= 4 && part[1].equals("lladdr") && isMac(part[2])) {
                    ip = part[0]; mac = part[2]; state = part[3];
                } else if (part.length >= 6 && part[1].equals("dev") && part[3].equals("lladdr") && isMac(part[4])) {
                    ip = part[0]; mac = part[4]; state = part[part.length - 1];
                }
                if (ip != null && !state.equalsIgnoreCase("FAILED") && !state.equalsIgnoreCase("INCOMPLETE") && isIpv4(ip)) {
                    neighbors.put(mac.toUpperCase(Locale.ROOT), ip);
                }
            } else if (section.equals("LEASES") && part.length >= 4 && part[0].matches("\\d+") && isMac(part[1]) && isIpv4(part[2])) {
                try {
                    long expiry = Long.parseLong(part[0]);
                    if (expiry == 0 || expiry > now) {
                        String mac = part[1].toUpperCase(Locale.ROOT);
                        String hostname = part[3].equals("*") ? "" : part[3];
                        leases.put(mac, new Client(mac, part[2], hostname));
                    }
                } catch (NumberFormatException ignored) { }
            }
        }

        Map<String, Client> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : neighbors.entrySet())
            mergeClient(result, entry.getKey(), entry.getValue(), "", false);
        for (Client station : stations.values()) {
            Client lease = leases.get(station.mac);
            mergeClient(result, station.mac, "", lease == null ? "" : lease.hostname, true);
        }
        for (Client client : tetherClients.values()) {
            Client lease = leases.get(client.mac);
            mergeClient(result, client.mac, client.ip, lease == null ? "" : lease.hostname, true);
        }
        // A live lease takes priority over cached ARP and system tethering addresses.
        for (Client lease : leases.values())
            mergeClient(result, lease.mac, lease.ip, lease.hostname, false);
        return new ArrayList<>(result.values());
    }

    private static void mergeClient(Map<String, Client> clients, String mac, String ip, String hostname, boolean active) {
        String normalizedMac = mac.toUpperCase(Locale.ROOT);
        Client current = clients.get(normalizedMac);
        String mergedIp = ip == null || ip.isEmpty() ? (current == null ? "" : current.ip) : ip;
        String mergedHostname = hostname == null || hostname.isEmpty()
                ? (current == null ? "" : current.hostname) : hostname;
        clients.put(normalizedMac, new Client(normalizedMac, mergedIp, mergedHostname,
                active || (current != null && current.active)));
    }

    private void showClients(List<Client> clients, String raw) { showClients(clients, raw, false); }

    private void showClients(List<Client> clients, String raw, boolean purge) {
        clientsList.removeAllViews();
        boolean stopped = raw.contains("AP_STOPPED");
        boolean reliable = stopped || raw.contains("STATIONS_READY");
        List<Client> displayClients = mergeKnownClients(clients, raw, purge && reliable);
        clearInactive.setEnabled(reliable && displayClients.stream().anyMatch(c -> !c.active));
        if (stopped) {
            clientsStatus.setText("Точка доступа выключена.");
            status.setText("Точка доступа выключена.");
            setRouterRunning(false);
            return;
        }
        String apInterface = "";
        for (String line : raw.split("\\r?\\n")) if (line.startsWith("AP_IF=")) apInterface = line.substring(6).trim();
        status.setText("Точка доступа активна" + (apInterface.isEmpty() ? "." : " — " + apInterface));
        setRouterRunning(true);
        if (displayClients.isEmpty()) {
            clientsStatus.setText("Клиенты не обнаружены. Подключите их к Wi-Fi и обновите список.");
            return;
        }
        int activeCount = 0;
        for (Client client : displayClients) if (client.active) activeCount++;
        clientsStatus.setText("Активно: " + activeCount + " · Неактивно: " + (displayClients.size() - activeCount) + ".");
        for (Client client : displayClients) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView label = new TextView(this);
            String title = client.hostname.isEmpty() ? client.mac : client.hostname + "  ·  " + client.mac;
            label.setText((client.active ? "Активно · " : "Неактивно · ") + title +
                    "\nIP: " + (client.ip.isEmpty() ? "не получен" : client.ip));
            label.setTextSize(12);
            if (!client.active) label.setAlpha(0.68f);
            row.addView(label, new LinearLayout.LayoutParams(0, dp(42), 1));
            Button reserve = new Button(this);
            boolean reserved = isAlreadyReserved(client.mac);
            reserve.setText(reserved ? "В резервации" : "В резервацию");
            compactButton(reserve, 36);
            reserve.setEnabled(!reserved && !client.ip.isEmpty());
            reserve.setOnClickListener(v -> {
                String host = client.hostname.matches("[A-Za-z0-9-]{1,63}") ? client.hostname : "device" + (rows.size() + 1);
                reserve.setEnabled(false);
                addDraftRow(client.mac, client.ip, host, () -> {
                    reserve.setText("В резервации");
                    reserve.setEnabled(false);
                }, () -> reserve.setEnabled(true));
            });
            row.addView(reserve, new LinearLayout.LayoutParams(dp(120), dp(36)));
            clientsList.addView(row, top(4));
        }
    }

    private List<Client> mergeKnownClients(List<Client> detected, String raw, boolean purge) {
        SharedPreferences prefs = getSharedPreferences("router", MODE_PRIVATE);
        JSONObject history;
        try { history = new JSONObject(prefs.getString("knownClients", "{}")); }
        catch (Exception ignored) { history = new JSONObject(); }
        boolean stationSnapshotComplete = raw.contains("STATIONS_READY") || raw.contains("AP_STOPPED");
        java.util.Set<String> cleared = new java.util.HashSet<>(prefs.getStringSet("clearedInactive", java.util.Collections.emptySet()));
        Map<String, Client> result = new LinkedHashMap<>();
        long now = System.currentTimeMillis();

        for (Client client : detected) {
            JSONObject previous = history.optJSONObject(client.mac);
            String ip = client.ip.isEmpty() && previous != null ? previous.optString("ip", "") : client.ip;
            String hostname = client.hostname.isEmpty() && previous != null
                    ? previous.optString("hostname", "") : client.hostname;
            boolean active = client.active || (!stationSnapshotComplete && previous != null && previous.optBoolean("active", false));
            if (active) cleared.remove(client.mac);
            else if (cleared.contains(client.mac)) continue;
            Client merged = new Client(client.mac, ip, hostname, active);
            result.put(merged.mac, merged);
            saveKnownClient(history, merged, now);
        }

        List<String> savedMacs = new ArrayList<>();
        java.util.Iterator<String> keys = history.keys();
        while (keys.hasNext()) savedMacs.add(keys.next());
        for (String mac : savedMacs) {
            if (result.containsKey(mac)) continue;
            JSONObject saved = history.optJSONObject(mac);
            if (saved == null) continue;
            boolean active = !stationSnapshotComplete && saved.optBoolean("active", false);
            Client remembered = new Client(mac, saved.optString("ip", ""), saved.optString("hostname", ""), active);
            result.put(mac, remembered);
            saveKnownClient(history, remembered, now);
        }
        if (purge) {
            final JSONObject stored = history;
            result.values().removeIf(client -> {
                if (client.active) return false;
                stored.remove(client.mac);
                cleared.add(client.mac);
                return true;
            });
        }
        prefs.edit().putString("knownClients", history.toString()).putStringSet("clearedInactive", cleared).apply();

        List<Client> ordered = new ArrayList<>(result.values());
        ordered.sort((left, right) -> Boolean.compare(right.active, left.active));
        return ordered;
    }

    private static void saveKnownClient(JSONObject history, Client client, long now) {
        JSONObject saved = history.optJSONObject(client.mac);
        if (saved == null) saved = new JSONObject();
        try {
            saved.put("ip", client.ip);
            saved.put("hostname", client.hostname);
            saved.put("active", client.active);
            if (client.active) saved.put("lastSeen", now);
            history.put(client.mac, saved);
        } catch (Exception ignored) { }
    }

    private boolean isAlreadyReserved(String mac) {
        String normalized = mac.toUpperCase(Locale.ROOT);
        for (Row row : rows) if (row.mac.getText().toString().trim().equalsIgnoreCase(normalized)) return true;
        return false;
    }

    private static boolean tetheringHasClients(String raw) {
        return Pattern.compile("client:\\s*/[0-9]{1,3}(?:\\.[0-9]{1,3}){3}\\s+\\([0-9a-fA-F:]{17}\\)").matcher(raw).find();
    }

    private static boolean isMac(String value) { return value.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}"); }
    private static boolean isIpv4(String value) {
        try { ipv4(value, "IP"); return true; } catch (IllegalArgumentException e) { return false; }
    }

    private static RouterConfig.Reservation reservationFromFields(Row row) {
        return new RouterConfig.Reservation(
                row.mac.getText().toString().trim().toUpperCase(Locale.ROOT),
                row.ip.getText().toString().trim(),
                row.name.getText().toString().trim());
    }

    private RouterConfig readConfig() {
        return readConfig(null);
    }

    private RouterConfig readConfig(Row currentEdit) {
        RouterConfig c = new RouterConfig();
        c.ssid = ssid.getText().toString().trim();
        c.password = password.getText().toString();
        c.gateway = gateway.getText().toString().trim();
        c.dhcpStart = first.getText().toString().trim();
        c.dhcpEnd = last.getText().toString().trim();
        for (Row row : rows) {
            RouterConfig.Reservation reservation = row == currentEdit ? reservationFromFields(row) : row.saved;
            if (reservation != null) c.reservations.add(reservation);
        }
        return c;
    }

    private void validate(RouterConfig c) {
        int ssidBytes = c.ssid.getBytes(StandardCharsets.UTF_8).length;
        int keyBytes = c.password.getBytes(StandardCharsets.UTF_8).length;
        if (ssidBytes < 1 || ssidBytes > 32 || lineBreak(c.ssid)) throw new IllegalArgumentException("SSID должен занимать 1–32 байта.");
        if (keyBytes < 8 || keyBytes > 63 || lineBreak(c.password)) throw new IllegalArgumentException("Пароль WPA2 должен занимать 8–63 байта.");
        long gw = ipv4(c.gateway, "Шлюз"), lo = ipv4(c.dhcpStart, "Начальный IP"), hi = ipv4(c.dhcpEnd, "Конечный IP");
        if (!same24(gw, lo) || !same24(gw, hi) || lo >= hi || (gw >= lo && gw <= hi))
            throw new IllegalArgumentException("Шлюз и DHCP-диапазон должны быть в одной сети /24 и не пересекаться.");
        Pattern macPattern = Pattern.compile("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}");
        Pattern hostPattern = Pattern.compile("[A-Za-z0-9-]{1,63}");
        List<String> seenMac = new ArrayList<>();
        List<Long> seenIp = new ArrayList<>();
        for (RouterConfig.Reservation r : c.reservations) {
            if (!macPattern.matcher(r.mac).matches()) throw new IllegalArgumentException("Неверный MAC: " + r.mac);
            if (!hostPattern.matcher(r.hostname).matches()) throw new IllegalArgumentException("Имя: латиница, цифры и дефис.");
            long ip = ipv4(r.ip, "IP резервации");
            if (!same24(gw, ip) || ip == gw || ip == 0xffffffffL || (ip & 0xff) == 0 || (ip & 0xff) == 255)
                throw new IllegalArgumentException("IP резервации должен быть доступным адресом в сети: " + r.ip);
            String normalized = r.mac.toUpperCase();
            if (seenMac.contains(normalized) || seenIp.contains(ip)) throw new IllegalArgumentException("MAC и IP должны быть уникальны.");
            seenMac.add(normalized); seenIp.add(ip);
        }
    }

    private void save(RouterConfig c) {
        JSONArray data = new JSONArray();
        for (RouterConfig.Reservation r : c.reservations) {
            JSONObject item = new JSONObject();
            try { item.put("mac", r.mac); item.put("ip", r.ip); item.put("hostname", r.hostname); data.put(item); }
            catch (Exception ignored) { }
        }
        getSharedPreferences("router", MODE_PRIVATE).edit()
                .putString("ssid", c.ssid).putString("password", c.password)
                .putString("gateway", c.gateway).putString("first", c.dhcpStart)
                .putString("last", c.dhcpEnd).remove("upstream")
                .putString("reservations", data.toString())
                .putBoolean("autoStart", autoStart.isChecked()).apply();
    }

    private void busy(boolean value, String text) {
        status.setText(text);
        if (value) {
            start.setEnabled(false);
            stop.setEnabled(false);
        }
    }

    private void setRouterRunning(boolean running) {
        start.setEnabled(!running);
        stop.setEnabled(running);
    }

    private void setRouterStateUnknown() {
        start.setEnabled(true);
        stop.setEnabled(true);
    }
    private static boolean lineBreak(String s) { return s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0; }
    private static long ipv4(String s, String label) {
        String[] p = s.split("\\.");
        if (p.length != 4) throw new IllegalArgumentException(label + ": введите IPv4.");
        long value = 0;
        try { for (String part : p) { int n = Integer.parseInt(part); if (n < 0 || n > 255) throw new NumberFormatException(); value = (value << 8) | n; } }
        catch (NumberFormatException e) { throw new IllegalArgumentException(label + ": неверный IPv4."); }
        return value;
    }
    private static boolean same24(long a, long b) { return (a & 0xffffff00L) == (b & 0xffffff00L); }

    private EditText field(LinearLayout parent, String hint, int type) {
        EditText e = compactField(hint, type);
        parent.addView(e, top(2));
        return e;
    }
    private EditText compactField(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(13);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setPadding(dp(4), 0, dp(4), 0);
        e.setMinHeight(dp(36));
        return e;
    }
    private EditText compact(String hint, int type) {
        EditText e = new EditText(this); e.setHint(hint); e.setTextSize(12); e.setSingleLine(true); e.setInputType(type); e.setPadding(dp(3), 0, dp(3), 0); e.setMinHeight(dp(38)); return e;
    }
    private void compactButton(Button button, int heightDp) {
        button.setTextSize(12);
        button.setMinHeight(dp(heightDp));
        button.setMinimumHeight(dp(heightDp));
        button.setPadding(dp(6), 0, dp(6), 0);
    }
    private void section(LinearLayout parent, String text) {
        TextView t = new TextView(this); t.setText(text); t.setTextSize(14); t.setPadding(0, dp(4), 0, dp(1)); parent.addView(t, full());
    }
    private LinearLayout.LayoutParams full() { return new LinearLayout.LayoutParams(-1, -2); }
    private LinearLayout.LayoutParams top(int n) { LinearLayout.LayoutParams p = full(); p.topMargin = dp(n); return p; }
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private static final class Row {
        final EditText mac, ip, name;
        final View view;
        final LinearLayout actions;
        final Button edit, saveButton, remove;
        RouterConfig.Reservation saved;
        boolean draft, editing;
        Row(EditText mac, EditText ip, EditText name, View view, LinearLayout actions, Button edit, Button saveButton, Button remove, boolean draft) {
            this.mac=mac; this.ip=ip; this.name=name; this.view=view; this.actions=actions;
            this.edit=edit; this.saveButton=saveButton; this.remove=remove; this.draft=draft;
        }
    }

    private static final class Client {
        final String mac, ip, hostname;
        final boolean active;
        Client(String mac, String ip, String hostname) { this(mac, ip, hostname, false); }
        Client(String mac, String ip, String hostname, boolean active) {
            this.mac=mac; this.ip=ip; this.hostname=hostname; this.active=active;
        }
    }
}
