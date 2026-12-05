package com.codex.brydgerelay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService settingsWorker = Executors.newSingleThreadExecutor();
    private Shizuku.UserServiceArgs args;
    private IBinder relay;
    private TextView status;
    private Button start, stop;
    private Switch tapDragging;
    private TextView tapDraggingHelp;
    private TextView touchModeSummary;
    private Button touchModePermission;
    private boolean tapDraggingPending;
    private boolean pending;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (relay != null) readStatus();
            handler.postDelayed(this, 1000);
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            if (isDestroyed() || isFinishing()) return;
            relay = service;
            TouchModeService.setRelay(service);
            pending = false;
            setButtons();
            readStatus();
            requestTapDragging(-1);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            if (isDestroyed() || isFinishing()) return;
            disconnected();
            status.setText("Relay stopped");
        }
    };
    private final Shizuku.OnBinderReceivedListener available = this::checkService;
    private final Shizuku.OnBinderDeadListener unavailable = () -> {
        disconnected();
        status.setText("Start Shizuku to use the trackpad relay.");
    };
    private final Shizuku.OnRequestPermissionResultListener permission = (request, result) -> {
        if (request != 1) return;
        if (result == PackageManager.PERMISSION_GRANTED) startRelay();
        else status.setText("Allow Brydge Trackpad in Shizuku to start the relay.");
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        args = serviceArgs(this);
        createScreen();
        Shizuku.addRequestPermissionResultListener(permission);
        Shizuku.addBinderDeadListener(unavailable);
        Shizuku.addBinderReceivedListenerSticky(available);
        if (!Shizuku.pingBinder()) unavailable.onBinderDead();
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(tick);
        requestTapDragging(-1);
        updateTouchModeSummary();
    }

    @Override protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(available);
        Shizuku.removeBinderDeadListener(unavailable);
        Shizuku.removeRequestPermissionResultListener(permission);
        if (Shizuku.pingBinder() && (relay != null || pending)) {
            try { Shizuku.unbindUserService(args, connection, false); }
            catch (RuntimeException ignored) {}
        }
        handler.removeCallbacksAndMessages(null);
        settingsWorker.shutdownNow();
        super.onDestroy();
    }

    private void checkService() {
        try {
            if (Shizuku.getVersion() < 13 || Shizuku.getUid() != 2000) {
                status.setText("Start Shizuku using Wireless debugging.");
            } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                status.setText("Ready. Shizuku will ask for access when you start.");
            } else if (Shizuku.peekUserService(args, connection) < 0) {
                status.setText("Ready to start");
            }
        } catch (RuntimeException exception) {
            status.setText("Could not contact Shizuku. Open Shizuku and check its status.");
        }
    }

    private void startRelay() {
        if (!Shizuku.pingBinder()) {
            unavailable.onBinderDead();
            return;
        }
        try {
            if (Shizuku.getVersion() < 13 || Shizuku.getUid() != 2000) {
                status.setText("Start Shizuku using Wireless debugging.");
            } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(1);
            } else {
                pending = true;
                setButtons();
                status.setText("Starting trackpad relay");
                Shizuku.bindUserService(args, connection);
                handler.postDelayed(() -> {
                    if (pending) {
                        disconnected();
                        status.setText("The relay could not start. Open Shizuku and try again.");
                    }
                }, 12000);
            }
        } catch (RuntimeException exception) {
            disconnected();
            status.setText("Could not start the relay. " + exception.getMessage());
        }
    }

    private void stopRelay() {
        try {
            Shizuku.unbindUserService(args, connection, true);
            status.setText("Relay stopped");
        } catch (RuntimeException exception) {
            status.setText("Could not stop the relay. " + exception.getMessage());
        } finally {
            disconnected();
        }
    }

    private void disconnected() {
        relay = null;
        TouchModeService.setRelay(null);
        pending = false;
        tapDraggingPending = false;
        tapDraggingHelp.setText("Start the relay to change this Android setting.");
        setButtons();
    }

    static Shizuku.UserServiceArgs serviceArgs(Context context) {
        return new Shizuku.UserServiceArgs(new ComponentName(context, RelayService.class))
                .tag("brydge-relay").processNameSuffix("relay").daemon(true).version(13);
    }

    private void selectTouchModeApps() {
        Map<String, String> launchableApps = new LinkedHashMap<>();
        getPackageManager().queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .stream()
                .filter(entry -> !getPackageName().equals(entry.activityInfo.packageName))
                .sorted(Comparator.comparing(entry -> entry.loadLabel(getPackageManager()).toString(), String.CASE_INSENSITIVE_ORDER))
                .forEach(entry -> launchableApps.putIfAbsent(entry.activityInfo.packageName, entry.loadLabel(getPackageManager()).toString()));
        var preferences = TouchModeService.preferences(this);
        Set<String> chosen = new HashSet<>(preferences.getStringSet(TouchModeService.SELECTED_APPS, Set.of()));
        chosen.retainAll(launchableApps.keySet());
        LinearLayout picker = new LinearLayout(this);
        picker.setOrientation(LinearLayout.VERTICAL);
        picker.setPadding(dp(22), 0, dp(22), 0);
        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search apps");
        picker.addView(search, new LinearLayout.LayoutParams(-1, -2));
        ListView list = new ListView(this);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        picker.addView(list, new LinearLayout.LayoutParams(-1, dp(300)));
        List<String> visiblePackages = new ArrayList<>();
        ArrayAdapter<String> names = new ArrayAdapter<>(this, android.R.layout.simple_list_item_multiple_choice);
        list.setAdapter(names);
        Runnable filter = () -> {
            String needle = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            list.clearChoices();
            visiblePackages.clear();
            names.setNotifyOnChange(false);
            names.clear();
            for (var app : launchableApps.entrySet()) {
                if (app.getValue().toLowerCase(Locale.ROOT).contains(needle) || app.getKey().contains(needle)) {
                    visiblePackages.add(app.getKey());
                    names.add(app.getValue());
                }
            }
            names.notifyDataSetChanged();
            for (int index = 0; index < visiblePackages.size(); index++) {
                list.setItemChecked(index, chosen.contains(visiblePackages.get(index)));
            }
        };
        filter.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { filter.run(); }
            @Override public void afterTextChanged(Editable text) {}
        });
        list.setOnItemClickListener((parent, row, position, id) -> {
            String selected = visiblePackages.get(position);
            if (list.isItemChecked(position)) chosen.add(selected);
            else chosen.remove(selected);
        });
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Apps that use Touch mode")
                .setView(picker)
                .setPositiveButton("Save", (currentDialog, which) -> {
                    preferences.edit().putStringSet(TouchModeService.SELECTED_APPS, chosen).apply();
                    updateTouchModeSummary();
                })
                .setNegativeButton("Cancel", null)
                .show();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void updateTouchModeSummary() {
        Set<String> selected = TouchModeService.preferences(this).getStringSet(TouchModeService.SELECTED_APPS, Set.of());
        boolean permission = TouchModeService.isEnabled(this);
        if (selected.isEmpty()) {
            touchModeSummary.setText("No apps selected");
        } else {
            String selection = selected.size() == 1 ? "1 app selected" : selected.size() + " apps selected";
            touchModeSummary.setText(permission ? selection + ". Touch mode turns on automatically." : selection + ". Enable Brydge Touch mode in Accessibility.");
        }
        touchModePermission.setVisibility(!selected.isEmpty() && !permission ? View.VISIBLE : View.GONE);
    }

    private void readStatus() {
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try {
            request.writeInterfaceToken(RelayService.INTERFACE);
            if (!relay.transact(RelayService.READ_STATUS, request, response, 0)) {
                throw new IllegalStateException("Relay service is unavailable");
            }
            response.readException();
            status.setText(response.readString());
        } catch (Exception exception) {
            disconnected();
            status.setText("Relay disconnected");
        } finally {
            request.recycle();
            response.recycle();
        }
    }


    private void setButtons() {
        start.setEnabled(relay == null && !pending);
        stop.setEnabled(relay != null);
        tapDragging.setEnabled(relay != null && !tapDraggingPending);
    }

    private void requestTapDragging(int requested) {
        if (relay == null || tapDraggingPending || settingsWorker.isShutdown()) return;
        IBinder connectionAtRequest = relay;
        boolean previous = requested == -1 ? tapDragging.isChecked() : requested == 0;
        tapDraggingPending = true;
        setButtons();
        settingsWorker.execute(() -> {
            Boolean result = null;
            Parcel request = Parcel.obtain();
            Parcel response = Parcel.obtain();
            try {
                request.writeInterfaceToken(RelayService.INTERFACE);
                request.writeInt(requested);
                if (connectionAtRequest.transact(RelayService.TAP_DRAGGING, request, response, 0)) {
                    response.readException();
                    result = response.readInt() != 0;
                }
            } catch (RuntimeException | android.os.RemoteException error) {
                android.util.Log.w("BrydgeTrackpad", "Tap dragging request failed", error);
            } finally {
                request.recycle();
                response.recycle();
            }
            Boolean enabled = result;
            handler.post(() -> {
                if (isDestroyed() || relay != connectionAtRequest) return;
                tapDragging.setChecked(enabled == null ? previous : enabled);
                tapDraggingHelp.setText(enabled == null
                        ? "Could not access tap dragging. Restart the relay and try again."
                        : "Tap once, then touch again and slide to drag.");
                tapDraggingPending = false;
                setButtons();
            });
        });
    }

    private void createScreen() {
        getWindow().getDecorView().setSystemUiVisibility(0);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(19, 28, 27));
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        LinearLayout frame = new LinearLayout(this);
        frame.setOrientation(LinearLayout.VERTICAL);
        frame.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        frame.setPadding(dp(24), dp(35), dp(24), dp(28));
        scroll.addView(frame);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(48), dp(560));
        frame.addView(content, new LinearLayout.LayoutParams(width, -2));

        TextView title = text("Brydge Trackpad", 32, 0xffeef8f3);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        add(content, title, 0);
        add(content, text("For the Brydge 12.3 Pro+ paired with your Fold.", 16, 0xffbecfc6), 8);

        status = text("Checking Shizuku", 17, 0xffeff9f3);
        status.setPadding(dp(17), dp(17), dp(17), dp(17));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setBackground(shape(0xff293c34, 14));
        add(content, status, 27);
        start = button("Start relay", 0xff98e5bd, 0xff133526);
        start.setOnClickListener(view -> startRelay());
        add(content, start, 18);
        stop = button("Stop relay", 0xff35493f, 0xffeff9f3);
        stop.setOnClickListener(view -> stopRelay());
        add(content, stop, 8);
        tapDragging = new Switch(this);
        tapDragging.setText("Tap dragging");
        tapDragging.setTextColor(0xffeff9f3);
        tapDragging.setTextSize(17);
        tapDragging.setMinHeight(dp(48));
        tapDragging.setOnClickListener(view -> requestTapDragging(tapDragging.isChecked() ? 1 : 0));
        add(content, tapDragging, 14);
        tapDraggingHelp = text("Start the relay to change this Android setting.", 14, 0xffbecfc6);
        add(content, tapDraggingHelp, 0);
        Button chooseTouchMode = button("Touch mode apps", 0xff35493f, 0xffeff9f3);
        chooseTouchMode.setOnClickListener(view -> selectTouchModeApps());
        add(content, chooseTouchMode, 15);
        touchModeSummary = text("", 14, 0xffbecfc6);
        add(content, touchModeSummary, 0);
        touchModePermission = button("Open Accessibility settings", 0xff35493f, 0xffeff9f3);
        touchModePermission.setOnClickListener(view -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        add(content, touchModePermission, 6);
        Button shizuku = button("Open Shizuku", 0xff35493f, 0xffeff9f3);
        shizuku.setOnClickListener(view -> {
            Intent launch = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (launch == null) status.setText("Install Shizuku to use the relay.");
            else startActivity(launch);
        });
        add(content, shizuku, 8);
        add(content, text("After a restart, start Shizuku with Wireless debugging, then start the relay here.", 15, 0xffbecfc6), 21);
        setButtons();
        setContentView(scroll);
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String label, int background, int foreground) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(foreground);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setMinHeight(dp(52));
        button.setBackgroundTintList(ColorStateList.valueOf(background));
        return button;
    }

    private void add(LinearLayout content, View child, int space) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(space);
        content.addView(child, layout);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
