package io.deskradar.guard;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public final class MainActivity extends Activity {

    private static final int REQ_POST_NOTIF = 101;

    // Minimalist Modern Palette
    private static final int BG_PAGE       = 0xFFF7F8FA;
    private static final int CARD_WHITE    = 0xFFFFFFFF;
    private static final int BORDER_HAIR   = 0xFFEAEEF3;
    private static final int SURFACE_SOFT  = 0xFFF1F5F9;

    private static final int INK_PRIMARY   = 0xFF0F172A;
    private static final int INK_SECONDARY = 0xFF64748B;
    private static final int INK_TERTIARY  = 0xFF94A3B8;

    private static final int COLOR_SAFE    = 0xFF10B981;
    private static final int COLOR_ARMING  = 0xFFF59E0B;
    private static final int COLOR_LOCKING = 0xFFF97316;
    private static final int COLOR_ALERT   = 0xFFEF4444;
    private static final int COLOR_IDLE    = 0xFF64748B;
    private static final int COLOR_OFFLINE = 0xFFCBD5E1;

    private static final Typeface FONT_MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface FONT_BOLD   = Typeface.create("sans-serif-medium", Typeface.BOLD);
    private static final Typeface FONT_MONO   = Typeface.create("monospace", Typeface.NORMAL);

    private final Handler uiTicker = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = this::renderState;
    private final Runnable animTick = new Runnable() {
        @Override
        public void run() {
            renderState();
            if (dialView != null) {
                dialView.invalidate();
            }
            // Smooth 80ms refresh during countdown or active alert, 400ms otherwise
            RadarGuardService.Snapshot s = RadarGuardService.STATE;
            long delay = (s.armed == 1 || s.alarm == 2) ? 80L : 400L;
            uiTicker.postDelayed(this, delay);
        }
    };

    private TextView statusPill;
    private LinearLayout alertSetupBar;
    private TextView alertSetupText;
    private RadarDialView dialView;
    private TextView heroTitle, heroSubtitle;
    private TextView distValText, stateValText, syncValText;
    private TextView segDualBtn, segRadarBtn;
    private Button armBtn, disarmBtn;
    private TextView logText;

    // Settings Modal Dialog references
    private Dialog settingsDialog;
    private TextView dialogLiveStatus;
    private EditText hostInput, portInput, userInput, passInput;
    private TextView showPassToggle;
    private Button dialogStopBtn;
    private boolean passwordVisible = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureSystemBars();
        requestNotificationPermissionIfNeeded();

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG_PAGE);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = vBox();
        root.setPadding(dp(20), dp(16), dp(20), dp(28));
        scroll.addView(root);
        setContentView(scroll);

        buildTopBar(root);
        buildSetupPromptBar(root);
        buildDialHeroCard(root);
        buildMetricsStrip(root);
        buildModeSegmentBar(root);
        buildActionRow(root);
        buildTimelineCard(root);

        SharedPreferences prefs = getSharedPreferences(RadarGuardService.PREFS_NAME, MODE_PRIVATE);
        String savedHost = prefs.getString(RadarGuardService.KEY_HOST, "").trim();
        if (!savedHost.isEmpty() && !RadarGuardService.STATE.serviceRunning && !RadarGuardService.STATE.authFailed) {
            startGuardService();
        }

        renderState();
    }

    @SuppressWarnings("deprecation")
    private void configureSystemBars() {
        Window w = getWindow();
        w.setStatusBarColor(BG_PAGE);
        w.setNavigationBarColor(BG_PAGE);
        int flags = w.getDecorView().getSystemUiVisibility();
        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        w.getDecorView().setSystemUiVisibility(flags);
    }

    @Override
    protected void onStart() {
        super.onStart();
        RadarGuardService.addUiListener(refreshTask);
        uiTicker.post(animTick);
    }

    @Override
    protected void onStop() {
        RadarGuardService.removeUiListener(refreshTask);
        uiTicker.removeCallbacks(animTick);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (settingsDialog != null && settingsDialog.isShowing()) {
            settingsDialog.dismiss();
        }
        super.onDestroy();
    }

    // --- Minimalist Layout Sections ---

    private void buildTopBar(LinearLayout parent) {
        LinearLayout bar = hBox();
        bar.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = vBox();
        LinearLayout titleRow = hBox();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("DeskRadar");
        title.setTextSize(22);
        title.setTypeface(FONT_BOLD);
        title.setTextColor(INK_PRIMARY);
        titleRow.addView(title);

        statusPill = new TextView(this);
        statusPill.setTextSize(11);
        statusPill.setTypeface(FONT_MEDIUM);
        statusPill.setPadding(dp(9), dp(3), dp(9), dp(3));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(-2, -2);
        pillLp.leftMargin = dp(10);
        titleRow.addView(statusPill, pillLp);

        left.addView(titleRow);

        TextView sub = new TextView(this);
        sub.setText("毫米波 + 红外双鉴安防终端");
        sub.setTextSize(12);
        sub.setTextColor(INK_SECONDARY);
        sub.setPadding(0, dp(2), 0, 0);
        left.addView(sub);

        bar.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView settingsBtn = new TextView(this);
        settingsBtn.setText("连接设置");
        settingsBtn.setTextSize(13);
        settingsBtn.setTypeface(FONT_MEDIUM);
        settingsBtn.setTextColor(INK_PRIMARY);
        settingsBtn.setGravity(Gravity.CENTER);
        settingsBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        settingsBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 99));
        settingsBtn.setOnClickListener(v -> showSettingsSheet());
        bar.addView(settingsBtn);

        parent.addView(bar);
    }

    private void buildSetupPromptBar(LinearLayout parent) {
        alertSetupBar = hBox();
        alertSetupBar.setGravity(Gravity.CENTER_VERTICAL);
        alertSetupBar.setPadding(dp(14), dp(10), dp(14), dp(10));
        alertSetupBar.setBackground(roundRect(0xFFFEF2F2, 14));
        alertSetupBar.setOnClickListener(v -> showSettingsSheet());

        alertSetupText = new TextView(this);
        alertSetupText.setTextSize(12);
        alertSetupText.setTypeface(FONT_MEDIUM);
        alertSetupText.setTextColor(0xFFB91C1C);
        alertSetupBar.addView(alertSetupText, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView actionHint = new TextView(this);
        actionHint.setText("去配置 ›");
        actionHint.setTextSize(12);
        actionHint.setTypeface(FONT_BOLD);
        actionHint.setTextColor(0xFFB91C1C);
        alertSetupBar.addView(actionHint);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        alertSetupBar.setVisibility(View.GONE);
        parent.addView(alertSetupBar, lp);
    }

    private void buildDialHeroCard(LinearLayout parent) {
        LinearLayout card = vBox();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 24));
        card.setPadding(dp(20), dp(24), dp(20), dp(22));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(16);
        parent.addView(card, lp);

        dialView = new RadarDialView(this);
        card.addView(dialView, new LinearLayout.LayoutParams(dp(176), dp(176)));

        heroTitle = new TextView(this);
        heroTitle.setText("等待设备连接");
        heroTitle.setTextSize(18);
        heroTitle.setTypeface(FONT_BOLD);
        heroTitle.setTextColor(INK_PRIMARY);
        heroTitle.setGravity(Gravity.CENTER);
        heroTitle.setPadding(0, dp(16), 0, dp(4));
        card.addView(heroTitle);

        heroSubtitle = new TextView(this);
        heroSubtitle.setText("连接 MQTT 服务器后自动同步防区状态");
        heroSubtitle.setTextSize(13);
        heroSubtitle.setTextColor(INK_SECONDARY);
        heroSubtitle.setGravity(Gravity.CENTER);
        card.addView(heroSubtitle);
    }

    private void buildMetricsStrip(LinearLayout parent) {
        LinearLayout strip = hBox();
        strip.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 20));
        strip.setPadding(dp(6), dp(14), dp(6), dp(14));
        strip.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        parent.addView(strip, lp);

        distValText = addStripCell(strip, "探测距离", "---");
        addVerticalDivider(strip);
        stateValText = addStripCell(strip, "目标状态", "无数据");
        addVerticalDivider(strip);
        syncValText = addStripCell(strip, "数据同步", "待接收");
    }

    private TextView addStripCell(LinearLayout row, String label, String initVal) {
        LinearLayout col = vBox();
        col.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView val = new TextView(this);
        val.setText(initVal);
        val.setTextSize(16);
        val.setTypeface(FONT_BOLD);
        val.setTextColor(INK_PRIMARY);
        col.addView(val);

        TextView cap = new TextView(this);
        cap.setText(label);
        cap.setTextSize(11);
        cap.setTextColor(INK_TERTIARY);
        cap.setPadding(0, dp(3), 0, 0);
        col.addView(cap);

        row.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));
        return val;
    }

    private void addVerticalDivider(LinearLayout row) {
        View div = new View(this);
        div.setBackgroundColor(BORDER_HAIR);
        row.addView(div, new LinearLayout.LayoutParams(dp(1), dp(28)));
    }

    private void buildModeSegmentBar(LinearLayout parent) {
        LinearLayout bar = hBox();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(roundRect(SURFACE_SOFT, 14));
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        parent.addView(bar, lp);

        segDualBtn = makeSegmentTab("抗干扰双鉴模式", () -> {
            RadarGuardService.sendCommandFromUi(this, "MODE:1");
            Toast.makeText(this, "已切换为抗干扰双鉴模式", Toast.LENGTH_SHORT).show();
        });
        segRadarBtn = makeSegmentTab("高敏单雷达模式", () -> {
            RadarGuardService.sendCommandFromUi(this, "MODE:0");
            Toast.makeText(this, "已切换为高敏单雷达模式", Toast.LENGTH_SHORT).show();
        });

        bar.addView(segDualBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        addSpacer(bar, 4);
        bar.addView(segRadarBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
    }

    private TextView makeSegmentTab(String title, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(13);
        tv.setTypeface(FONT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private void buildActionRow(LinearLayout parent) {
        LinearLayout row = hBox();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        parent.addView(row, lp);

        armBtn = makePillButton("开启布防", INK_PRIMARY, Color.WHITE, () -> {
            RadarGuardService.sendCommandFromUi(this, "ARM:1");
            Toast.makeText(this, "已发送布防指令", Toast.LENGTH_SHORT).show();
        });
        disarmBtn = makePillButton("解除布防", CARD_WHITE, INK_PRIMARY, () -> {
            RadarGuardService.sendCommandFromUi(this, "ARM:0");
            Toast.makeText(this, "已发送撤防指令", Toast.LENGTH_SHORT).show();
        });
        disarmBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 16));

        row.addView(armBtn, new LinearLayout.LayoutParams(0, dp(52), 1f));
        addSpacer(row, 12);
        row.addView(disarmBtn, new LinearLayout.LayoutParams(0, dp(52), 1f));
    }

    private void buildTimelineCard(LinearLayout parent) {
        LinearLayout card = vBox();
        card.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 20));
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        parent.addView(card, lp);

        LinearLayout headerRow = hBox();
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView headerTitle = new TextView(this);
        headerTitle.setText("最近动态");
        headerTitle.setTextSize(13);
        headerTitle.setTypeface(FONT_BOLD);
        headerTitle.setTextColor(INK_PRIMARY);
        headerRow.addView(headerTitle, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView clearLink = new TextView(this);
        clearLink.setText("清空");
        clearLink.setTextSize(12);
        clearLink.setTypeface(FONT_MEDIUM);
        clearLink.setTextColor(INK_TERTIARY);
        clearLink.setPadding(dp(8), dp(2), dp(2), dp(2));
        clearLink.setOnClickListener(v -> RadarGuardService.clearLogs());
        headerRow.addView(clearLink);

        card.addView(headerRow);

        logText = new TextView(this);
        logText.setText("暂无动态记录");
        logText.setTextSize(12);
        logText.setTypeface(FONT_MONO);
        logText.setTextColor(INK_SECONDARY);
        logText.setLineSpacing(dp(5), 1f);
        logText.setPadding(0, dp(10), 0, 0);
        logText.setTextIsSelectable(true);
        card.addView(logText);
    }

    // --- Clean Rounded Settings Modal Dialog ---

    private void showSettingsSheet() {
        if (settingsDialog != null && settingsDialog.isShowing()) {
            return;
        }
        Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = vBox();
        sheet.setBackground(roundRect(CARD_WHITE, 24));
        sheet.setPadding(dp(20), dp(20), dp(20), dp(20));

        // Sheet Header
        LinearLayout topRow = hBox();
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("服务器与通知设置");
        title.setTextSize(17);
        title.setTypeface(FONT_BOLD);
        title.setTextColor(INK_PRIMARY);
        topRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView closeBtn = new TextView(this);
        closeBtn.setText("关闭");
        closeBtn.setTextSize(13);
        closeBtn.setTypeface(FONT_MEDIUM);
        closeBtn.setTextColor(INK_SECONDARY);
        closeBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        topRow.addView(closeBtn);
        sheet.addView(topRow);

        // Live status pill box
        dialogLiveStatus = new TextView(this);
        dialogLiveStatus.setTextSize(12);
        dialogLiveStatus.setTypeface(FONT_MEDIUM);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = dp(12);
        slp.bottomMargin = dp(4);
        sheet.addView(dialogLiveStatus, slp);

        // Host + Port compact 2-column row
        LinearLayout hostPortRow = hBox();
        LinearLayout hostCol = vBox();
        hostInput = addSheetInput(hostCol, "服务器 IP / 域名", "例如 47.x.x.x", InputType.TYPE_CLASS_TEXT);
        LinearLayout portCol = vBox();
        portInput = addSheetInput(portCol, "端口", "1883", InputType.TYPE_CLASS_NUMBER);
        hostPortRow.addView(hostCol, new LinearLayout.LayoutParams(0, -2, 2.2f));
        addSpacer(hostPortRow, 10);
        hostPortRow.addView(portCol, new LinearLayout.LayoutParams(0, -2, 1f));
        sheet.addView(hostPortRow);

        userInput = addSheetInput(sheet, "MQTT 用户名", "deskradar", InputType.TYPE_CLASS_TEXT);

        // Password with subtle inline toggle
        LinearLayout passLabelRow = hBox();
        passLabelRow.setGravity(Gravity.CENTER_VERTICAL);
        passLabelRow.setPadding(0, dp(10), 0, dp(4));
        TextView pLabel = new TextView(this);
        pLabel.setText("MQTT 密码");
        pLabel.setTextSize(12);
        pLabel.setTypeface(FONT_MEDIUM);
        pLabel.setTextColor(INK_SECONDARY);
        passLabelRow.addView(pLabel, new LinearLayout.LayoutParams(0, -2, 1f));

        passwordVisible = false;
        showPassToggle = new TextView(this);
        showPassToggle.setText("显示");
        showPassToggle.setTextSize(12);
        showPassToggle.setTypeface(FONT_MEDIUM);
        showPassToggle.setTextColor(INK_PRIMARY);
        showPassToggle.setPadding(dp(8), dp(2), dp(2), dp(2));
        showPassToggle.setOnClickListener(v -> togglePasswordVisibility());
        passLabelRow.addView(showPassToggle);
        sheet.addView(passLabelRow);

        passInput = makeSheetEditText("输入连接密码",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        sheet.addView(passInput);

        // Load saved preferences
        SharedPreferences prefs = getSharedPreferences(RadarGuardService.PREFS_NAME, MODE_PRIVATE);
        hostInput.setText(prefs.getString(RadarGuardService.KEY_HOST, ""));
        portInput.setText(String.valueOf(prefs.getInt(RadarGuardService.KEY_PORT, 1883)));
        userInput.setText(prefs.getString(RadarGuardService.KEY_USER, "deskradar"));
        passInput.setText(prefs.getString(RadarGuardService.KEY_PASS, ""));

        // Primary Save & Connect Button
        Button saveBtn = makePillButton("保存并启动守护", INK_PRIMARY, Color.WHITE, () -> {
            if (saveAndConnect()) {
                dlg.dismiss();
            }
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(-1, dp(48));
        saveLp.topMargin = dp(16);
        sheet.addView(saveBtn, saveLp);

        // Secondary utility row: Test Notification & Stop Service
        LinearLayout utilRow = hBox();
        LinearLayout.LayoutParams utilLp = new LinearLayout.LayoutParams(-1, -2);
        utilLp.topMargin = dp(10);

        Button testBtn = makePillButton("测试弹窗震动", SURFACE_SOFT, INK_PRIMARY, () -> {
            requestNotificationPermissionIfNeeded();
            Intent it = new Intent(this, RadarGuardService.class);
            it.setAction(RadarGuardService.ACTION_TEST_ALERT);
            startService(it);
        });
        testBtn.setTextSize(13);

        dialogStopBtn = makePillButton("停止守护", 0xFFFEF2F2, COLOR_ALERT, () -> {
            stopGuardService();
            Toast.makeText(this, "后台守护已停止", Toast.LENGTH_SHORT).show();
        });
        dialogStopBtn.setTextSize(13);

        utilRow.addView(testBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        addSpacer(utilRow, 10);
        utilRow.addView(dialogStopBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        sheet.addView(utilRow, utilLp);

        dlg.setContentView(sheet);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.90f);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        settingsDialog = dlg;
        updateDialogLiveStatus(RadarGuardService.STATE);
        dlg.show();
    }

    private void updateDialogLiveStatus(RadarGuardService.Snapshot s) {
        if (dialogLiveStatus == null || settingsDialog == null || !settingsDialog.isShowing()) {
            return;
        }
        if (s.brokerConnected) {
            dialogLiveStatus.setText("● " + s.connectionNote);
            dialogLiveStatus.setTextColor(0xFF065F46);
            dialogLiveStatus.setBackground(roundRect(0xFFECFDF5, 10));
        } else if (s.authFailed) {
            dialogLiveStatus.setText("● " + s.connectionNote);
            dialogLiveStatus.setTextColor(0xFF991B1B);
            dialogLiveStatus.setBackground(roundRect(0xFFFEF2F2, 10));
        } else {
            dialogLiveStatus.setText("○ " + s.connectionNote);
            dialogLiveStatus.setTextColor(INK_SECONDARY);
            dialogLiveStatus.setBackground(roundRect(SURFACE_SOFT, 10));
        }
        dialogLiveStatus.setPadding(dp(12), dp(8), dp(12), dp(8));
        if (dialogStopBtn != null) {
            dialogStopBtn.setEnabled(s.serviceRunning);
            dialogStopBtn.setAlpha(s.serviceRunning ? 1.0f : 0.45f);
        }
    }

    private void togglePasswordVisibility() {
        if (passInput == null || showPassToggle == null) return;
        passwordVisible = !passwordVisible;
        int sel = passInput.getSelectionEnd();
        if (passwordVisible) {
            passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
            showPassToggle.setText("隐藏");
        } else {
            passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            showPassToggle.setText("显示");
        }
        if (sel >= 0 && sel <= passInput.getText().length()) {
            passInput.setSelection(sel);
        }
    }

    private static String stripLineBreaks(String s) {
        return s == null ? "" : s.replace("\r", "").replace("\n", "");
    }

    private boolean saveAndConnect() {
        String host = stripLineBreaks(hostInput.getText().toString()).trim();
        String portStr = stripLineBreaks(portInput.getText().toString()).trim();
        String user = stripLineBreaks(userInput.getText().toString()).trim();
        String pass = stripLineBreaks(passInput.getText().toString());

        if (host.isEmpty()) {
            Toast.makeText(this, "请填写服务器 IP 或域名", Toast.LENGTH_SHORT).show();
            return false;
        }
        int port = 1883;
        try {
            if (!portStr.isEmpty()) port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "端口号无效", Toast.LENGTH_SHORT).show();
            return false;
        }

        View focused = settingsDialog != null ? settingsDialog.getCurrentFocus() : getCurrentFocus();
        if (focused != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
            }
        }

        SharedPreferences prefs = getSharedPreferences(RadarGuardService.PREFS_NAME, MODE_PRIVATE);
        prefs.edit()
                .putString(RadarGuardService.KEY_HOST, host)
                .putInt(RadarGuardService.KEY_PORT, port)
                .putString(RadarGuardService.KEY_USER, user)
                .putString(RadarGuardService.KEY_PASS, pass)
                .commit();

        startGuardService();
        return true;
    }

    private void startGuardService() {
        requestNotificationPermissionIfNeeded();
        Intent it = new Intent(this, RadarGuardService.class);
        it.setAction(RadarGuardService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(it);
        } else {
            startService(it);
        }
    }

    private void stopGuardService() {
        Intent it = new Intent(this, RadarGuardService.class);
        it.setAction(RadarGuardService.ACTION_STOP);
        startService(it);
    }

    // --- State Rendering ---

    private void renderState() {
        RadarGuardService.Snapshot s = RadarGuardService.STATE;
        boolean brokerOk = s.brokerConnected;
        boolean boardOnline = s.isBoardOnline();

        updateDialogLiveStatus(s);

        // Setup / Auth warning prompt bar
        SharedPreferences prefs = getSharedPreferences(RadarGuardService.PREFS_NAME, MODE_PRIVATE);
        boolean hasSavedHost = !prefs.getString(RadarGuardService.KEY_HOST, "").trim().isEmpty();
        if (s.authFailed) {
            alertSetupBar.setVisibility(View.VISIBLE);
            alertSetupText.setText("MQTT 账号或密码验证失败");
        } else if (!hasSavedHost) {
            alertSetupBar.setVisibility(View.VISIBLE);
            alertSetupText.setText("尚未配置 MQTT 服务器连接信息");
        } else {
            alertSetupBar.setVisibility(View.GONE);
        }

        // Top inline connection pill
        if (boardOnline) {
            stylePill(statusPill, "● 在线", 0xFFECFDF5, 0xFF059669);
        } else if (brokerOk) {
            stylePill(statusPill, "● 待机收包", 0xFFFEF3C7, 0xFFB45309);
        } else if (s.serviceRunning) {
            stylePill(statusPill, "● 连接中", 0xFFFEF3C7, 0xFFB45309);
        } else {
            stylePill(statusPill, "○ 未连接", SURFACE_SOFT, INK_SECONDARY);
        }

        // Dial & Hero State
        if (!boardOnline && s.packetCount == 0L) {
            dialView.setVisualState(COLOR_OFFLINE, 1.0f, false, "待连接", brokerOk ? "等待上报" : "未连接");
            heroTitle.setText(brokerOk ? "等待雷达节点上线" : "后台守护未连接");
            heroSubtitle.setText(brokerOk ? "已连上服务器，给 V2 底板上电即可自动同步" : "点击右上角「连接设置」配置服务器");
            distValText.setText("---");
            stateValText.setText("无数据");
            syncValText.setText("待接收");
        } else {
            String distStr = (s.rawState >= 1 && s.rawState <= 3)
                    ? (s.dist + " cm")
                    : (s.dist > 0 ? s.dist + " cm" : "---");
            distValText.setText(distStr);
            stateValText.setText(RadarGuardService.stateLabel(s.rawState));

            long agoSec = Math.max(0L, (SystemClock.elapsedRealtime() - s.lastPacketElapsedMs) / 1000L);
            syncValText.setText(agoSec <= 1L ? "刚刚" : (agoSec + "s 前"));

            if (!boardOnline) {
                dialView.setVisualState(COLOR_OFFLINE, 1.0f, false, "离线", "信号中断");
                heroTitle.setText("设备离线");
                heroSubtitle.setText("超过 4 秒未收到遥测包，请检查开发板供电或热点");
            } else if (s.armed == 0) {
                dialView.setVisualState(COLOR_IDLE, 1.0f, false, "已撤防", "待机静默");
                heroTitle.setText("已撤防 · 待机中");
                heroSubtitle.setText("本地警笛与远程推送已静默，靠近不会触发告警");
            } else if (s.armed == 1) {
                int leftSec = s.getCountdownSec();
                float frac = s.getCountdownFraction();
                dialView.setVisualState(COLOR_ARMING, frac, false, leftSec + "s", "离场延时");
                heroTitle.setText("离场布防倒计时");
                heroSubtitle.setText("请离开探测区域，倒计时结束后自动进入警戒");
            } else {
                if (s.alarm == 2) {
                    dialView.setVisualState(COLOR_ALERT, 1.0f, true, s.dist + " cm", "防区入侵");
                    heroTitle.setText("检测到区域入侵");
                    heroSubtitle.setText("目标距离 " + s.dist + " cm · " + RadarGuardService.stateLabel(s.rawState));
                } else if (s.alarm == 1) {
                    dialView.setVisualState(COLOR_LOCKING, 1.0f, true, s.dist + " cm", "双鉴核验");
                    heroTitle.setText("双鉴核验 · 预锁定中");
                    heroSubtitle.setText("毫米波捕捉到回波，等待红外或持续驻留确认");
                } else {
                    String modeHint = (s.mode == 1) ? "毫米波 + 红外双鉴值守中" : "24GHz 单毫米波高敏值守中";
                    dialView.setVisualState(COLOR_SAFE, 1.0f, false, "安全", s.mode == 1 ? "双鉴值守" : "高敏单雷达");
                    heroTitle.setText("警戒中 · 区域安全");
                    heroSubtitle.setText(modeHint);
                }
            }
        }

        // Segmented Detection Mode Switch highlight
        boolean dualActive = (s.mode != 0);
        if (dualActive) {
            segDualBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 11));
            segDualBtn.setTextColor(INK_PRIMARY);
            segRadarBtn.setBackgroundColor(Color.TRANSPARENT);
            segRadarBtn.setTextColor(INK_SECONDARY);
        } else {
            segDualBtn.setBackgroundColor(Color.TRANSPARENT);
            segDualBtn.setTextColor(INK_SECONDARY);
            segRadarBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 11));
            segRadarBtn.setTextColor(INK_PRIMARY);
        }
        segDualBtn.setEnabled(brokerOk);
        segRadarBtn.setEnabled(brokerOk);
        segDualBtn.setAlpha(brokerOk ? 1.0f : 0.45f);
        segRadarBtn.setAlpha(brokerOk ? 1.0f : 0.45f);

        // Dynamic Action Button Weight (Minimalist visual priority)
        boolean isArmedOrArming = boardOnline && (s.armed == 1 || s.armed == 2);
        boolean isIntrusion = isArmedOrArming && s.alarm == 2;

        if (isIntrusion) {
            armBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 16));
            armBtn.setTextColor(INK_SECONDARY);
            disarmBtn.setText("立即撤防消音");
            disarmBtn.setBackground(roundRect(COLOR_ALERT, 16));
            disarmBtn.setTextColor(Color.WHITE);
        } else if (isArmedOrArming) {
            armBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 16));
            armBtn.setTextColor(INK_SECONDARY);
            disarmBtn.setText(s.armed == 1 ? "取消布防" : "解除布防");
            disarmBtn.setBackground(roundRect(INK_PRIMARY, 16));
            disarmBtn.setTextColor(Color.WHITE);
        } else {
            armBtn.setBackground(roundRect(INK_PRIMARY, 16));
            armBtn.setTextColor(Color.WHITE);
            disarmBtn.setText("解除布防");
            disarmBtn.setBackground(strokedRect(CARD_WHITE, BORDER_HAIR, 16));
            disarmBtn.setTextColor(INK_PRIMARY);
        }

        armBtn.setEnabled(brokerOk);
        disarmBtn.setEnabled(brokerOk);
        armBtn.setAlpha(brokerOk ? 1.0f : 0.45f);
        disarmBtn.setAlpha(brokerOk ? 1.0f : 0.45f);

        // Timeline Logs (compact latest 8 events)
        List<String> logs = RadarGuardService.getLogsSnapshot();
        if (logs.isEmpty()) {
            logText.setText("暂无动态记录");
        } else {
            StringBuilder sb = new StringBuilder();
            int count = Math.min(logs.size(), 8);
            for (int i = 0; i < count; i++) {
                if (i > 0) sb.append('\n');
                sb.append(logs.get(i));
            }
            logText.setText(sb.toString());
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIF);
            }
        }
    }

    // --- Custom Minimalist Radar Ring View ---

    private final class RadarDialView extends View {
        private final Paint ringTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mainTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint subTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();

        private int accentColor = COLOR_OFFLINE;
        private float sweepFraction = 1.0f;
        private boolean pulseActive = false;
        private String centerMain = "待连接";
        private String centerSub = "未连接";

        RadarDialView(Activity ctx) {
            super(ctx);
            ringTrackPaint.setStyle(Paint.Style.STROKE);
            ringTrackPaint.setStrokeWidth(dp(5));
            ringTrackPaint.setColor(SURFACE_SOFT);

            ringActivePaint.setStyle(Paint.Style.STROKE);
            ringActivePaint.setStrokeWidth(dp(5));
            ringActivePaint.setStrokeCap(Paint.Cap.ROUND);

            haloPaint.setStyle(Paint.Style.FILL);

            gridPaint.setStyle(Paint.Style.STROKE);
            gridPaint.setStrokeWidth(dp(1));
            gridPaint.setColor(0xFFF1F5F9);

            mainTextPaint.setTypeface(FONT_BOLD);
            mainTextPaint.setTextAlign(Paint.Align.CENTER);
            mainTextPaint.setColor(INK_PRIMARY);

            subTextPaint.setTypeface(FONT_MEDIUM);
            subTextPaint.setTextAlign(Paint.Align.CENTER);
            subTextPaint.setColor(INK_SECONDARY);
        }

        void setVisualState(int color, float fraction, boolean pulse, String mainText, String subText) {
            this.accentColor = color;
            this.sweepFraction = fraction;
            this.pulseActive = pulse;
            this.centerMain = mainText;
            this.centerSub = subText;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float outerR = Math.min(w, h) * 0.5f - dp(10);

            // Subtle breathing halo
            float pulsePhase = (SystemClock.elapsedRealtime() % 1400L) / 1400.0f;
            float wave = (float) (0.5 - 0.5 * Math.cos(pulsePhase * Math.PI * 2.0));
            int haloAlpha = pulseActive ? (int) (14 + 26 * wave) : 14;
            float haloR = pulseActive ? (outerR + dp(3) + dp(5) * wave) : (outerR + dp(2));
            haloPaint.setColor((accentColor & 0x00FFFFFF) | (haloAlpha << 24));
            canvas.drawCircle(cx, cy, haloR, haloPaint);

            // Inner minimalist radar hairline rings
            canvas.drawCircle(cx, cy, outerR * 0.72f, gridPaint);
            canvas.drawCircle(cx, cy, outerR * 0.44f, gridPaint);

            // Outer ring track + active arc
            arcBounds.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR);
            canvas.drawOval(arcBounds, ringTrackPaint);

            ringActivePaint.setColor(accentColor);
            float sweepDeg = Math.max(8f, 360f * sweepFraction);
            canvas.drawArc(arcBounds, -90f, sweepDeg, false, ringActivePaint);

            // Crisp centered typography
            float spMain = centerMain.length() > 4 ? 25f : 29f;
            mainTextPaint.setTextSize(sp(spMain));
            mainTextPaint.setColor(accentColor == COLOR_ALERT ? COLOR_ALERT : INK_PRIMARY);
            canvas.drawText(centerMain, cx, cy + dp(4), mainTextPaint);

            subTextPaint.setTextSize(sp(12f));
            subTextPaint.setColor(accentColor == COLOR_ALERT ? COLOR_ALERT : INK_SECONDARY);
            canvas.drawText(centerSub, cx, cy + dp(26), subTextPaint);
        }
    }

    // --- UI Helpers ---

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private float sp(float v) {
        return getResources().getDisplayMetrics().scaledDensity * v;
    }

    private LinearLayout vBox() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        return b;
    }

    private LinearLayout hBox() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.HORIZONTAL);
        return b;
    }

    private void addSpacer(LinearLayout row, int widthDp) {
        View v = new View(this);
        row.addView(v, new LinearLayout.LayoutParams(dp(widthDp), 1));
    }

    private GradientDrawable roundRect(int fillColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private GradientDrawable strokedRect(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        gd.setStroke(dp(1), strokeColor);
        return gd;
    }

    private void stylePill(TextView tv, String text, int bgColor, int fgColor) {
        tv.setText(text);
        tv.setTextColor(fgColor);
        tv.setBackground(roundRect(bgColor, 99));
    }

    private Button makePillButton(String title, int bgColor, int textColor, Runnable onClick) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(FONT_BOLD);
        b.setTextColor(textColor);
        b.setBackground(roundRect(bgColor, 16));
        b.setStateListAnimator(null);
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private EditText makeSheetEditText(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setTextSize(14);
        et.setTextColor(INK_PRIMARY);
        et.setHintTextColor(INK_TERTIARY);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setBackground(strokedRect(BG_PAGE, 0xFFE2E8F0, 12));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private EditText addSheetInput(LinearLayout parent, String label, String hint, int inputType) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTypeface(FONT_MEDIUM);
        tv.setTextColor(INK_SECONDARY);
        tv.setPadding(0, dp(10), 0, dp(4));
        parent.addView(tv);

        EditText et = makeSheetEditText(hint, inputType);
        parent.addView(et);
        return et;
    }
}
