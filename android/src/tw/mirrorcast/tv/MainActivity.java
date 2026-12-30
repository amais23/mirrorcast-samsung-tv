package tw.mirrorcast.tv;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.List;

public final class MainActivity extends Activity implements MirrorService.StatusListener {
    private static final int REQ_CAPTURE = 100;
    private static final int REQ_PERMS = 101;
    private static final String PREFS = "mirrorcast_prefs";
    private static final String DEFAULT_TV_IP = "192.168.0.50";

    private static final String[] MODE_LABELS = {
            "⚡ 電視接收器超低延遲（~0.5 秒，需開電視 App）",
            "📺 電視內建 DLNA（~2.5 秒，免開電視 App）"
    };

    private static final String[] MSE_PROFILE_LABELS = {
            "1080p 30fps 高畫質穩流（16M CBR，推薦）",
            "1080p 30fps 穩定順暢（12M CBR，弱 Wi-Fi）",
            "720p 30fps 省電最穩（6M CBR）"
    };
    private static final int[][] MSE_PROFILE_SPEC = {
            {1920, 1080, 16_000_000, 6},
            {1920, 1080, 12_000_000, 6},
            {1280, 720,   6_000_000, 6}
    };

    private static final String[] DLNA_PROFILE_LABELS = {
            "4K 超低延遲（3840×2160，35M CBR）",
            "4K 低延遲（3840×2160，25M CBR）",
            "1080p 低延遲（25M CBR，推薦）",
            "1080p 極速（35M CBR）",
            "720p 省電（25M CBR）",
            "1080p 省頻寬（6M）"
    };
    private static final int[][] DLNA_PROFILE_SPEC = {
            {3840, 2160, 35_000_000},
            {3840, 2160, 25_000_000},
            {1920, 1080, 25_000_000},
            {1920, 1080, 35_000_000},
            {1280, 720,  25_000_000},
            {1920, 1080,  6_000_000}
    };

    private static final String[] ASPECT_LABELS = {
            "16:9 橫向滿版（自動裁左右黑邊，YouTube 推薦）",
            "維持原比例（不裁切）",
            "16:9 拉伸填滿（不裁切）"
    };

    private LinearLayout ipCard;
    private EditText ipEdit;
    private Spinner modeSpinner;
    private Spinner profileSpinner;
    private Spinner aspectSpinner;
    private CheckBox audioCheck;
    private CheckBox autoPromptCheck;
    private CheckBox keepAwakeCheck;
    private boolean didAutoPrompt = false;
    private TextView phoneIpText;
    private TextView statusText;
    private TextView logText;
    private Button toggleBtn;
    private Button scanBtn;
    private ScrollView logScroll;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setBackgroundColor(Color.parseColor("#0F1115"));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(42), dp(20), dp(28));
        rootScroll.addView(root);

        TextView title = new TextView(this);
        title.setText("MirrorCast 電視投影 v2.1.3");
        title.setTextColor(Color.WHITE);
        title.setTextSize(25);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        phoneIpText = new TextView(this);
        phoneIpText.setText("本機位址（電視接收器填這組）：" + MirrorService.localWifiIp() + ":" + MirrorService.STREAM_PORT);
        phoneIpText.setTextColor(Color.parseColor("#38BDF8"));
        phoneIpText.setTextSize(13);
        phoneIpText.setPadding(0, dp(4), 0, dp(16));
        root.addView(phoneIpText);

        // Status card
        LinearLayout statusCard = card();
        statusText = new TextView(this);
        statusText.setText("就緒");
        statusText.setTextColor(Color.parseColor("#4ADE80"));
        statusText.setTextSize(16);
        statusText.setTypeface(null, Typeface.BOLD);
        statusCard.addView(statusText);
        root.addView(statusCard, spaced(14));

        // Options card (mode + profile + aspect + audio)
        LinearLayout optCard = card();
        optCard.addView(label("傳輸模式"));
        modeSpinner = new Spinner(this);
        modeSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, MODE_LABELS));
        int savedMode = prefs.getInt("transportMode", MirrorService.MODE_MSE);
        if (savedMode < 0 || savedMode > 1) savedMode = MirrorService.MODE_MSE;
        modeSpinner.setSelection(savedMode);
        modeSpinner.setBackgroundColor(Color.parseColor("#232833"));
        optCard.addView(modeSpinner, spaced(12));

        optCard.addView(label("畫質 / 延遲設定"));
        profileSpinner = new Spinner(this);
        profileSpinner.setBackgroundColor(Color.parseColor("#232833"));
        optCard.addView(profileSpinner, spaced(12));

        optCard.addView(label("電視畫面比例"));
        aspectSpinner = new Spinner(this);
        aspectSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, ASPECT_LABELS));
        int savedAspect = prefs.getInt("aspectIdx", 0);
        if (savedAspect < 0 || savedAspect >= ASPECT_LABELS.length) savedAspect = 0;
        aspectSpinner.setSelection(savedAspect);
        aspectSpinner.setBackgroundColor(Color.parseColor("#232833"));
        optCard.addView(aspectSpinner, spaced(12));

        audioCheck = new CheckBox(this);
        audioCheck.setText("一併投影手機內部聲音（AAC 48kHz）");
        audioCheck.setTextColor(Color.WHITE);
        audioCheck.setChecked(prefs.getBoolean("audio", true));
        optCard.addView(audioCheck);

        autoPromptCheck = new CheckBox(this);
        autoPromptCheck.setText("開啟 App 自動彈出投影授權（一鍵連線）");
        autoPromptCheck.setTextColor(Color.WHITE);
        autoPromptCheck.setChecked(prefs.getBoolean("autoPrompt", true));
        autoPromptCheck.setOnCheckedChangeListener((b, checked) -> prefs.edit().putBoolean("autoPrompt", checked).apply());
        optCard.addView(autoPromptCheck);

        keepAwakeCheck = new CheckBox(this);
        keepAwakeCheck.setText("投影時阻止手機螢幕休眠（自動微暗省電）");
        keepAwakeCheck.setTextColor(Color.WHITE);
        keepAwakeCheck.setChecked(prefs.getBoolean("keepAwake", true));
        keepAwakeCheck.setOnCheckedChangeListener((b, checked) -> prefs.edit().putBoolean("keepAwake", checked).apply());
        optCard.addView(keepAwakeCheck);
        root.addView(optCard, spaced(14));

        // TV IP card (DLNA mode)
        ipCard = card();
        ipCard.addView(label("電視 IP 位址（DLNA 免開電視 App 用）"));
        LinearLayout ipRow = new LinearLayout(this);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);
        ipEdit = new EditText(this);
        ipEdit.setText(prefs.getString("tvIp", DEFAULT_TV_IP));
        ipEdit.setTextColor(Color.WHITE);
        ipEdit.setHint(DEFAULT_TV_IP);
        ipEdit.setHintTextColor(Color.parseColor("#666D7A"));
        ipEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipEdit.setBackgroundColor(Color.parseColor("#232833"));
        ipEdit.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        editLp.rightMargin = dp(8);
        ipRow.addView(ipEdit, editLp);

        scanBtn = new Button(this);
        scanBtn.setText("搜尋電視");
        scanBtn.setAllCaps(false);
        scanBtn.setTextColor(Color.WHITE);
        scanBtn.setBackground(pill("#2F384A"));
        scanBtn.setOnClickListener(v -> scanTvs());
        ipRow.addView(scanBtn);
        ipCard.addView(ipRow);
        root.addView(ipCard, spaced(16));

        // Start / Stop button
        toggleBtn = new Button(this);
        toggleBtn.setText("開始投影");
        toggleBtn.setAllCaps(false);
        toggleBtn.setTextSize(17);
        toggleBtn.setTypeface(null, Typeface.BOLD);
        toggleBtn.setTextColor(Color.parseColor("#08110A"));
        toggleBtn.setBackground(pill("#4ADE80"));
        toggleBtn.setPadding(0, dp(14), 0, dp(14));
        toggleBtn.setOnClickListener(v -> onToggle());
        root.addView(toggleBtn, spaced(16));

        // Log card
        LinearLayout logCard = card();
        logCard.addView(label("即時狀態紀錄"));
        logScroll = new ScrollView(this);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(160));
        logText = new TextView(this);
        logText.setTextColor(Color.parseColor("#B9C2D0"));
        logText.setTextSize(12);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setText("等待操作…\n");
        logScroll.addView(logText);
        logCard.addView(logScroll, logLp);
        root.addView(logCard, spaced(8));

        modeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("transportMode", pos).apply();
                applyModeUi(pos);
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) { }
        });
        applyModeUi(savedMode);

        setContentView(rootScroll);
        requestNeededPermissions();

        if (savedMode == MirrorService.MODE_MSE
                && autoPromptCheck.isChecked()
                && !MirrorService.isRunning()
                && !didAutoPrompt
                && hasNeededPermissions()) {
            didAutoPrompt = true;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (!isFinishing()
                        && !MirrorService.isRunning()
                        && modeSpinner.getSelectedItemPosition() == MirrorService.MODE_MSE) {
                    onToggle();
                }
            }, 350);
        }
    }

    private boolean hasNeededPermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return true;
    }

    private void applyModeUi(int mode) {
        boolean isMse = (mode == MirrorService.MODE_MSE);
        ipCard.setVisibility(isMse ? View.GONE : View.VISIBLE);
        String[] labels = isMse ? MSE_PROFILE_LABELS : DLNA_PROFILE_LABELS;
        String key = isMse ? "mseProfileIdx" : "dlnaProfileIdx";
        int idx = prefs.getInt(key, 0);
        if (idx < 0 || idx >= labels.length) idx = 0;
        profileSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        profileSpinner.setSelection(idx);
    }

    @Override
    protected void onResume() {
        super.onResume();
        phoneIpText.setText("本機位址（電視接收器填這組）：" + MirrorService.localWifiIp() + ":" + MirrorService.STREAM_PORT);
        MirrorService.setListener(this);
    }

    @Override
    protected void onPause() {
        MirrorService.setListener(null);
        super.onPause();
    }

    private void onToggle() {
        if (MirrorService.isRunning()) {
            Intent stop = new Intent(this, MirrorService.class).setAction(MirrorService.ACTION_STOP);
            startService(stop);
            return;
        }
        int mode = modeSpinner.getSelectedItemPosition();
        String ip = ipEdit.getText().toString().trim();
        if (mode == MirrorService.MODE_DLNA && ip.isEmpty()) {
            appendLog("請先輸入電視 IP");
            return;
        }
        String pKey = (mode == MirrorService.MODE_MSE) ? "mseProfileIdx" : "dlnaProfileIdx";
        prefs.edit()
                .putInt("transportMode", mode)
                .putString("tvIp", ip)
                .putInt(pKey, profileSpinner.getSelectedItemPosition())
                .putInt("aspectIdx", aspectSpinner.getSelectedItemPosition())
                .putBoolean("audio", audioCheck.isChecked())
                .putBoolean("autoPrompt", autoPromptCheck.isChecked())
                .putBoolean("keepAwake", keepAwakeCheck.isChecked())
                .apply();
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            int mode = modeSpinner.getSelectedItemPosition();
            int[][] specs = (mode == MirrorService.MODE_MSE) ? MSE_PROFILE_SPEC : DLNA_PROFILE_SPEC;
            int idx = Math.max(0, Math.min(specs.length - 1, profileSpinner.getSelectedItemPosition()));
            int[] spec = specs[idx];
            Intent svc = new Intent(this, MirrorService.class)
                    .setAction(MirrorService.ACTION_START)
                    .putExtra(MirrorService.EXTRA_MODE, mode)
                    .putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(MirrorService.EXTRA_RESULT_DATA, data)
                    .putExtra(MirrorService.EXTRA_TV_IP, ipEdit.getText().toString().trim())
                    .putExtra(MirrorService.EXTRA_WIDTH, spec[0])
                    .putExtra(MirrorService.EXTRA_HEIGHT, spec[1])
                    .putExtra(MirrorService.EXTRA_BITRATE, spec[2])
                    .putExtra(MirrorService.EXTRA_GOP_FRAMES, spec.length > 3 ? spec[3] : 6)
                    .putExtra(MirrorService.EXTRA_AUDIO, audioCheck.isChecked())
                    .putExtra(MirrorService.EXTRA_KEEP_AWAKE, keepAwakeCheck.isChecked())
                    .putExtra(MirrorService.EXTRA_ASPECT, aspectSpinner.getSelectedItemPosition());
            startForegroundService(svc);
        } else if (requestCode == REQ_CAPTURE) {
            appendLog("已取消螢幕錄製授權");
        }
    }

    private void scanTvs() {
        scanBtn.setEnabled(false);
        appendLog("搜尋區網 DLNA 電視中…");
        new Thread(() -> {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiManager.MulticastLock lock = wm != null ? wm.createMulticastLock("mirrorcast_ssdp") : null;
            if (lock != null) lock.acquire();
            List<DlnaClient.Device> devs;
            try {
                devs = DlnaClient.discover(3000);
            } finally {
                if (lock != null && lock.isHeld()) lock.release();
            }
            runOnUiThread(() -> {
                scanBtn.setEnabled(true);
                if (devs.isEmpty()) {
                    appendLog("未掃到裝置（可直接使用已填入的 IP " + ipEdit.getText() + "）");
                } else {
                    for (DlnaClient.Device d : devs) {
                        appendLog("找到：" + d.name + " @ " + d.ip);
                    }
                    DlnaClient.Device pick = devs.get(0);
                    for (DlnaClient.Device d : devs) {
                        if (d.name.contains("JU6000") || d.name.toLowerCase().contains("samsung")) {
                            pick = d;
                            break;
                        }
                    }
                    ipEdit.setText(pick.ip);
                    prefs.edit().putString("tvIp", pick.ip).apply();
                }
            });
        }).start();
    }

    private void requestNeededPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.POST_NOTIFICATIONS
                }, REQ_PERMS);
            }
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERMS);
        }
    }

    @Override
    public void onStatus(String status, boolean running) {
        runOnUiThread(() -> {
            statusText.setText(status);
            statusText.setTextColor(running ? Color.parseColor("#4ADE80") : Color.parseColor("#FACC15"));
            toggleBtn.setText(running ? "停止投影" : "開始投影");
            toggleBtn.setBackground(pill(running ? "#F87171" : "#4ADE80"));
            toggleBtn.setTextColor(Color.parseColor("#08110A"));
            if (running && keepAwakeCheck != null && keepAwakeCheck.isChecked()) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });
    }

    @Override
    public void onLog(String line) {
        runOnUiThread(() -> appendLog(line));
    }

    private void appendLog(String line) {
        logText.append(line + "\n");
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        l.setBackground(pill("#1A1E26"));
        return l;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#CBD5E1"));
        tv.setTextSize(13);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private GradientDrawable pill(String hex) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(hex));
        d.setCornerRadius(dp(14));
        return d;
    }

    private LinearLayout.LayoutParams spaced(int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(bottomDp);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
