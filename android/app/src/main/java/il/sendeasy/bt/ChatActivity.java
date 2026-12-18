package il.sendeasy.bt;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Vibrator;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * צ'אט עם מכשיר מצומד: טקסט, הודעות קוליות וקבצים, בשני סגנונות (ווטסאפ או גוגל צ'אט).
 * מקשים: אישור = פעולה, תפריט = הקלטה/קובץ/עיצוב, בזמן הקלטה: אישור = שלח, חזרה = בטל.
 */
public class ChatActivity extends Activity implements Events.Listener {
    static final String EXTRA_ADDRESS = "address";
    static final String EXTRA_ANNOUNCE_NEW = "announce_new";
    private static final int REQ_MIC = 4002;
    private static final long MAX_RECORD_MS = 5 * 60 * 1000;
    /** הגבלת גודל לקובץ מצורף בצ'אט (שליחה רגילה ממסך השליחה אינה מוגבלת). */
    private static final long MAX_ATTACH_BYTES = 100L * 1024 * 1024;

    private String address;
    private String deviceName;
    private String realName;
    /** שיחת קבוצה (address = "grp:..."), או null בשיחה עם מכשיר. */
    private Groups.Group group;
    private ListView list;
    private TextView emptyT, recT, recHintT, titleT, subT, avatarT, sendProgressT;
    private IconView micBtn, sendBtn, attachBtn, emoBtn;
    private IconView recPauseBtn, recSendBtn, recCancelBtn;
    private View recBar;
    private PasteEditText input;
    private View root, header, inputRow;
    private final List<ChatStore.Msg> msgs = new ArrayList<ChatStore.Msg>();
    private Adapter adapter;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile Session session; // נכתב מהשרשור של io; onDestroy סוגר אותו ישירות
    private volatile boolean destroyed;
    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.US);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean touch;
    private int lastPicPos = -1;
    private long lastPicTime;
    private int highlightPos = -1;
    private final AtomicBoolean picCancel = new AtomicBoolean(false);
    private volatile boolean picSending;
    /** קבלת קובץ מהצ'אט בעיצומה (מוצגת בשורת ההתקדמות). */
    private boolean rxActive;
    /** כתובת הצ'אט שפתוח כעת בחזית (או null). */
    static volatile String openAddress;

    // פלטת הצבעים של הסגנון הנוכחי
    private int style;
    // סגנון "טקסט פשוט" (style == 2)
    private View kpCompose, kpBar, kpCaret;
    private TextView kpWho, kpEmo;
    private IconView kpAttach, kpMic;
    private TextView lblPause;
    private android.widget.FrameLayout kpField;
    private boolean kpCaretOn;
    /** סמן מהבהב קבוע בשורה הריקה כשהשדה לא בפוקוס, כדי שיהיה ברור שאפשר לכתוב. */
    private final Runnable kpBlink = new Runnable() {
        @Override public void run() {
            if (style != 2 || destroyed || kpCaret == null) return;
            boolean show = input.getText().length() == 0 && !input.hasFocus();
            kpCaretOn = !kpCaretOn;
            kpCaret.setVisibility(show && kpCaretOn ? View.VISIBLE : View.INVISIBLE);
            ui.postDelayed(this, 530);
        }
    };
    private int cBg, cHeader, cHeaderText, cHeaderSub, cText, cSub, cMine, cTheirs, cAccent, cInput;

    private final VoiceRecorder recorder = new VoiceRecorder();
    private final Runnable recTick = new Runnable() {
        @Override public void run() {
            if (!recorder.isRecording()) return;
            long ms = recorder.elapsedMs();
            if (recorder.hasFailed()) {
                cancelRecording();
                Toast.makeText(ChatActivity.this, R.string.voice_no_mic, Toast.LENGTH_LONG).show();
                return;
            }
            if (ms >= MAX_RECORD_MS) { stopRecordingAndSend(); return; }
            updateRecUi();
            ui.postDelayed(this, 300);
        }
    };

    private MediaPlayer player;
    private String playingFile;
    private UiKit.WaveView playingWave;
    private final Runnable playTick = new Runnable() {
        @Override public void run() {
            MediaPlayer p = player;
            if (p == null) return;
            try {
                int d = p.getDuration();
                if (playingWave != null && d > 0) playingWave.setProgress(p.getCurrentPosition() / (float) d);
            } catch (RuntimeException ignored) { }
            ui.postDelayed(this, 150);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        ThemeUtil.applyTheme(this);
        super.onCreate(b);
        setContentView(R.layout.activity_chat);
        ThemeUtil.forceRtl(this);

        address = getIntent().getStringExtra(EXTRA_ADDRESS);
        final boolean announceNew = getIntent().getBooleanExtra(EXTRA_ANNOUNCE_NEW, false);
        if (announceNew && b == null) announceNewChat(); // אחרי recreate (החלפת סגנון) לא מכריזים שוב
        if (address == null) { finish(); return; }
        if (Groups.isGroup(address)) {
            group = Groups.get(this, address);
            if (group == null) { finish(); return; }
            realName = group.name;
            deviceName = group.name;
        } else {
            BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
            realName = address;
            if (bt != null) {
                try { realName = MainActivity.nameOf(bt.getRemoteDevice(address)); } catch (RuntimeException ignored) { }
            }
            deviceName = DeviceNames.resolve(this, address, realName);
        }

        root = findViewById(R.id.chatRoot);
        header = findViewById(R.id.chatHeader);
        menuBtn = UiKit.addMenuButton(this, (android.view.ViewGroup) header, 0xFFFFFFFF, new View.OnClickListener() {
            @Override public void onClick(View v) { showMenu(); }
        });
        inputRow = findViewById(R.id.chatInputRow);
        titleT = (TextView) findViewById(R.id.chatTitle);
        subT = (TextView) findViewById(R.id.chatSub);
        avatarT = (TextView) findViewById(R.id.chatAvatar);
        list = (ListView) findViewById(R.id.chatList);
        emptyT = (TextView) findViewById(R.id.chatEmpty);
        recT = (TextView) findViewById(R.id.chatRec);
        recHintT = (TextView) findViewById(R.id.chatRecHint);
        recBar = findViewById(R.id.chatRecBar);
        recPauseBtn = (IconView) findViewById(R.id.chatRecPause);
        recSendBtn = (IconView) findViewById(R.id.chatRecSend);
        recCancelBtn = (IconView) findViewById(R.id.chatRecCancel);
        attachBtn = (IconView) findViewById(R.id.chatAttach);
        emoBtn = (IconView) findViewById(R.id.chatEmo);
        emoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showEmoticons(); }
        });
        sendProgressT = (TextView) findViewById(R.id.chatSendProgress);
        touch = getPackageManager().hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN);
        if (!touch) {
            recHintT.setText(R.string.voice_rec_hint);
            recHintT.setVisibility(View.VISIBLE);
        }
        input = (PasteEditText) findViewById(R.id.chatInput);
        input.setImageListener(new PasteEditText.Listener() {
            @Override public void onImagePasted(Uri uri) { ChatActivity.this.onImagePasted(uri); }
        });
        sendBtn = (IconView) findViewById(R.id.chatSend);
        micBtn = (IconView) findViewById(R.id.chatMic);
        kpCompose = findViewById(R.id.chatKpCompose);
        kpBar = findViewById(R.id.chatKpBar);
        kpCaret = findViewById(R.id.chatKpCaret);
        kpWho = (TextView) findViewById(R.id.chatKpWho);
        kpEmo = (TextView) findViewById(R.id.chatKpEmo);
        kpAttach = (IconView) findViewById(R.id.chatKpAttach);
        kpMic = (IconView) findViewById(R.id.chatKpMic);
        kpField = (android.widget.FrameLayout) findViewById(R.id.chatKpField);
        if (Prefs.chatStyle(this) == 2) setupKp();

        titleT.setText(Fmt.ltr(deviceName));
        subT.setText(R.string.chat_sub);
        if (group != null) {
            updateGroupHeader();
            UiKit.avatar(avatarT, deviceName, 40);
        } else {
            DeviceProfile.applyAvatar(avatarT, address, deviceName, 40);
        }

        adapter = new Adapter();
        list.setAdapter(adapter);
        setupJumpButton();
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                ChatStore.Msg m = msgs.get(pos);
                if (m.isVoice()) togglePlay(m);
                else if (m.isPic()) { if (style == 2) openImage(m); else onPicClick(pos, m); }
                else if (ChatStore.T_FILE.equals(m.kind)) openFileMessage(m);
                else if (ChatStore.T_TEXT.equals(m.kind)) copyMsg(m);
            }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                showMessageMenu(msgs.get(pos));
                return true;
            }
        });
        list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                // בלי notifyDataSetChanged: בניית כל השורות מחדש (תמונות גבוהות) מקפיצה את הגלילה ומשבשת את ניווט המקשים
                applySel(selView, false);
                selView = v;
                applySel(v, true);
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });

        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { send(); }
        });
        micBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleRecording(); }
        });
        attachBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onAttach(); }
        });
        recPauseBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePause(); }
        });
        recSendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stopRecordingAndSend(); }
        });
        recCancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cancelRecording(); }
        });
        sendProgressT.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cancelTransfer(); }
        });
        input.setOnEditorActionListener(new android.widget.TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int action, KeyEvent e) {
                // במקלדת T9 מקש Enter מחזיר IME_NULL
                boolean enter = action == EditorInfo.IME_NULL && e != null && e.getAction() == KeyEvent.ACTION_DOWN && Keys.isSelect(e.getKeyCode());
                if (action == EditorInfo.IME_ACTION_SEND || enter) { send(); return true; }
                return false;
            }
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { updateActionButtons(); }
            @Override public void afterTextChanged(Editable s) { if (style != 2) Emoticons.applyToEditable(ChatActivity.this, s, input.getTextSize()); }
        });
        applyStyle();
        reload();
        input.requestFocus();
    }

    // ------------------------------------------------------------ עיצוב

    private void applyStyle() {
        style = Prefs.chatStyle(this);
        boolean dark = ThemeUtil.isDark(this);
        if (style == 0) { // ווטסאפ
            cBg = dark ? 0xFF0B141A : 0xFFEFE7DE;
            cHeader = dark ? 0xFF1F2C34 : 0xFF008069;
            cHeaderText = 0xFFFFFFFF; cHeaderSub = 0xCCFFFFFF;
            cText = dark ? 0xFFE9EDEF : 0xFF111B21;
            cSub = dark ? 0xFF8696A0 : 0xFF667781;
            cMine = dark ? 0xFF005C4B : 0xFFD9FDD3;
            cTheirs = dark ? 0xFF202C33 : 0xFFFFFFFF;
            cAccent = 0xFF00A884;
            cInput = dark ? 0xFF2A3942 : 0xFFFFFFFF;
        } else if (style == 1) { // גוגל צ'אט
            cBg = dark ? 0xFF1F1F1F : 0xFFFFFFFF;
            cHeader = dark ? 0xFF1F1F1F : 0xFFFFFFFF;
            cHeaderText = dark ? 0xFFE3E3E3 : 0xFF1F1F1F; cHeaderSub = dark ? 0xFF9AA0A6 : 0xFF5F6368;
            cText = dark ? 0xFFE3E3E3 : 0xFF1F1F1F;
            cSub = dark ? 0xFF9AA0A6 : 0xFF5F6368;
            cMine = dark ? 0xFF2D2F31 : 0xFFE9EEF6;
            cTheirs = dark ? 0xFF2D2F31 : 0xFFF0F4F9;
            cAccent = dark ? 0xFFA8C7FA : 0xFF0B57D0;
            cInput = dark ? 0xFF2D2F31 : 0xFFF0F4F9;
        } else { // טקסט פשוט: אותה פלטה בכל ערכת נושא
            cBg = 0xFF5C5C5C;
            cHeader = 0xFF00BCD4;
            cHeaderText = 0xFFFFFFFF; cHeaderSub = 0xFFFFFFFF;
            cText = 0xFFF2F2F2;
            cSub = 0xFFCFCFCF;
            cMine = cBg; cTheirs = cBg;
            cAccent = 0xFF00BCD4;
            cInput = cBg;
        }
        root.setBackgroundColor(cBg);
        header.setBackgroundColor(cHeader);
        titleT.setTextColor(cHeaderText);
        if (menuBtn != null) menuBtn.setIconColor(cHeaderText);
        subT.setTextColor(cHeaderSub);
        emptyT.setTextColor(cSub);
        inputRow.setBackgroundColor(style == 0 ? 0x00000000 : cBg);
        input.setBackgroundDrawable(UiKit.rect(this, cInput, 24));
        input.setTextColor(cText);
        input.setHintTextColor(cSub);
        int fg = style == 1 && ThemeUtil.isDark(this) ? 0xFF1F1F1F : 0xFFFFFFFF;
        micBtn.setIcon(IconView.MIC);
        sendBtn.setIcon(IconView.SEND);
        attachBtn.setIcon(IconView.ATTACH);
        emoBtn.setIcon(IconView.SMILEY);
        emoBtn.setIconColor(fg);
        emoBtn.setBackgroundDrawable(focusCircle());
        micBtn.setIconColor(fg);
        sendBtn.setIconColor(fg);
        attachBtn.setIconColor(fg);
        micBtn.setBackgroundDrawable(focusCircle());
        sendBtn.setBackgroundDrawable(focusCircle());
        attachBtn.setBackgroundDrawable(focusCircle());
        // כפתורי פס ההקלטה על רקע אדום: עיגול שקוף-לבן, ובפוקוס טבעת לבנה
        recPauseBtn.setBackgroundDrawable(recCircle(0xFF546E7A));
        recSendBtn.setBackgroundDrawable(recCircle(0xFF1B9E4B));
        recCancelBtn.setBackgroundDrawable(recCircle(0xFFD64545));
        recSendBtn.setIcon(IconView.SEND);
        recCancelBtn.setIcon(IconView.TRASH);
        updateRecIcon();
        sendProgressT.setTextColor(cText);
        sendProgressT.setBackgroundColor(cInput);
        updateActionButtons();
        if (style == 2) applyKp();
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    // ------------------------------------------------------------ סגנון "טקסט פשוט"

    /** מעביר את שדה הכתיבה לשורת הכתיבה שבתוך השיחה, וקושר את שני כפתורי התחתית. נקרא רק כשהסגנון 2 פעיל ביצירה. */
    private void setupKp() {
        ViewGroup p = (ViewGroup) input.getParent();
        if (p != null) p.removeView(input);
        kpField.addView(input, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        input.setNextFocusLeftId(R.id.chatInput);
        input.setNextFocusRightId(R.id.chatInput);
        input.setNextFocusDownId(R.id.chatKpAttach);
        kpAttach.setIcon(IconView.ATTACH);
        kpAttach.setClickable(true);
        kpAttach.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onAttach(); }
        });
        kpMic.setIcon(IconView.MIC);
        kpMic.setClickable(true);
        kpMic.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleRecording(); }
        });
        kpEmo.setNextFocusLeftId(R.id.chatKpMic);
        kpEmo.setText(Fmt.ltr(":)"));
        kpEmo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showKpSmileys(); }
        });
        kpCompose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                input.requestFocus();
                android.view.inputmethod.InputMethodManager im = (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (im != null && touch) im.showSoftInput(input, 0);
            }
        });
    }

    private StateListDrawable kpFocus() {
        StateListDrawable sl = new StateListDrawable();
        GradientDrawable focused = UiKit.rect(this, 0x22FFFFFF, 8);
        focused.setStroke(UiKit.dp(this, 3), 0xFFFFFFFF);
        sl.addState(new int[]{android.R.attr.state_focused}, focused);
        sl.addState(new int[]{android.R.attr.state_pressed}, focused);
        sl.addState(new int[]{}, UiKit.rect(this, 0x00000000, 8));
        return sl;
    }

    private void applyKp() {
        inputRow.setVisibility(View.GONE);
        kpCompose.setVisibility(View.VISIBLE);
        kpBar.setVisibility(View.VISIBLE);
        kpBar.setBackgroundColor(0xFF686868);
        avatarT.setVisibility(View.GONE);
        subT.setVisibility(View.GONE);
        titleT.setGravity(Gravity.CENTER);
        titleT.setTextSize(22);
        titleT.setTypeface(null, android.graphics.Typeface.NORMAL);
        list.setVerticalScrollBarEnabled(false);
        kpWho.setText(getString(R.string.chat_me) + ":");
        kpWho.setTextColor(cText);
        kpCaret.setBackgroundColor(0xFFFFFFFF);
        input.setBackgroundDrawable(null);
        input.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 4));
        input.setMinHeight(0);
        input.setTextSize(22);
        input.setTextColor(cText);
        input.setHint(R.string.chat_hint_kp);
        input.setHintTextColor(0xFF9A9A9A);
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        kpAttach.setIconColor(cText);
        kpAttach.setBackgroundDrawable(kpFocus());
        kpMic.setIconColor(cText);
        kpMic.setBackgroundDrawable(kpFocus());
        styleRecBarKp();
        kpEmo.setTextColor(cText);
        kpEmo.setBackgroundDrawable(kpFocus());
        ui.removeCallbacks(kpBlink);
        ui.post(kpBlink);
    }

    /** תא של כפתור הקלטה: איקון עם תווית קצרה מתחתיו, כך שברור מה כל כפתור עושה. */
    private LinearLayout recCell(IconView icon, TextView label) {
        ViewGroup old = (ViewGroup) icon.getParent();
        if (old != null) old.removeView(icon);
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(UiKit.dp(this, 46), UiKit.dp(this, 46));
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        icon.setLayoutParams(ip);
        icon.setIconColor(cText);
        icon.setBackgroundDrawable(kpFocus());
        cell.addView(icon, ip);
        label.setTextColor(cText);
        label.setTextSize(13);
        label.setGravity(Gravity.CENTER);
        cell.addView(label, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return cell;
    }

    /** פס ההקלטה בסגנון הפשוט: שורה אחת אחידה: ביטול, זמן, השהיה, שליחה. בלי צבעים, כל כפתור עם תווית. */
    private void styleRecBarKp() {
        LinearLayout bar = (LinearLayout) recBar;
        View textCol = (View) recT.getParent();
        ViewGroup tp = (ViewGroup) textCol.getParent();
        if (tp != null) tp.removeView(textCol);
        bar.removeAllViews();
        bar.setBackgroundColor(0xFF686868);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8));
        recCancelBtn.setIcon(IconView.CLOSE);
        recSendBtn.setIcon(IconView.SEND);
        TextView lc = new TextView(this); lc.setText(R.string.rec_lbl_cancel);
        lblPause = new TextView(this); lblPause.setText(R.string.rec_lbl_pause);
        TextView ls = new TextView(this); ls.setText(R.string.rec_lbl_send);
        LinearLayout.LayoutParams w1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams w2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f);
        // משמאל לימין, תמיד: שלח, השהה, זמן, בטל. "שלח" הכי שמאלי.
        recT.setTextColor(cText);
        recT.setTextSize(18);
        recT.setGravity(Gravity.CENTER);
        bar.addView(recCell(recSendBtn, ls), w1);
        bar.addView(recCell(recPauseBtn, lblPause), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        textCol.setLayoutParams(w2);
        bar.addView(textCol, w2);
        bar.addView(recCell(recCancelBtn, lc), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // ניווט מקשים לפי הסדר הפיזי: חץ ימינה זז ימינה, חץ שמאלה זז שמאלה
        recSendBtn.setNextFocusLeftId(recSendBtn.getId());
        recSendBtn.setNextFocusRightId(recPauseBtn.getId());
        recPauseBtn.setNextFocusLeftId(recSendBtn.getId());
        recPauseBtn.setNextFocusRightId(recCancelBtn.getId());
        recCancelBtn.setNextFocusLeftId(recPauseBtn.getId());
        recCancelBtn.setNextFocusRightId(recCancelBtn.getId());
    }

    /** בחירת סמיילי בסגנון הפשוט: שני סימנים בלבד, מוכנסים לשדה כטקסט רגיל. */
    private void showKpSmileys() {
        final String[] codes = Emoticons.CODES;
        final String[] shown = new String[codes.length];
        for (int i = 0; i < codes.length; i++) shown[i] = Emoticons.NAMES[i] + "  " + Fmt.ltr(codes[i]);
        new UiKit.ListDialog(this)
                .setItems(shown, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) { insertEmoticon(codes[which]); }
                })
                .show();
    }

    /** עיגול צבעוני; בפוקוס (ניווט מקשים) נוספת טבעת בולטת. */
    private StateListDrawable focusCircle() {
        StateListDrawable sl = new StateListDrawable();
        GradientDrawable focused = UiKit.oval(cAccent);
        focused.setStroke(UiKit.dp(this, 3), style == 0 ? 0xFFFFFFFF : cText);
        sl.addState(new int[]{android.R.attr.state_focused}, focused);
        sl.addState(new int[]{android.R.attr.state_pressed}, focused);
        sl.addState(new int[]{}, UiKit.oval(cAccent));
        return sl;
    }

    /** עיגול צבעוני בפס ההקלטה; בפוקוס טבעת לבנה עבה. */
    private StateListDrawable recCircle(int color) {
        StateListDrawable sl = new StateListDrawable();
        GradientDrawable focused = UiKit.oval(color);
        focused.setStroke(UiKit.dp(this, 4), 0xFFFFFFFF);
        sl.addState(new int[]{android.R.attr.state_focused}, focused);
        sl.addState(new int[]{android.R.attr.state_pressed}, focused);
        GradientDrawable normal = UiKit.oval(color);
        normal.setStroke(UiKit.dp(this, 1), 0x66FFFFFF);
        sl.addState(new int[]{}, normal);
        return sl;
    }

    private void updateRecIcon() {
        recPauseBtn.setIcon(recorder != null && recorder.isPaused() ? IconView.PLAY : IconView.PAUSE);
    }

    /** כשיש טקסט: כפתור שליחה; כשאין: מיקרופון. */
    private void updateActionButtons() {
        boolean has = input.getText().length() > 0;
        if (group != null) { // בקבוצה רק טקסט: בלי מיקרופון וצירוף
            sendBtn.setVisibility(View.VISIBLE);
            micBtn.setVisibility(View.GONE);
            attachBtn.setVisibility(View.GONE);
            if (kpAttach != null) kpAttach.setVisibility(View.GONE);
            if (kpMic != null) kpMic.setVisibility(View.GONE);
            emoBtn.setNextFocusLeftId(R.id.chatSend);
            if (micBtn.hasFocus() || attachBtn.hasFocus()) input.requestFocus();
            return;
        }
        sendBtn.setVisibility(has ? View.VISIBLE : View.GONE);
        micBtn.setVisibility(has ? View.GONE : View.VISIBLE);
        // סדר פיזי מימין לשמאל: צרף, שדה, שליחה (עם טקסט) או מיקרופון (בלי טקסט)
        emoBtn.setNextFocusLeftId(has ? R.id.chatSend : R.id.chatMic);
        if (has && micBtn.hasFocus()) input.requestFocus();
        if (!has && sendBtn.hasFocus()) input.requestFocus();
    }

    // ------------------------------------------------------------ מחזור חיים

    @Override
    protected void onResume() {
        super.onResume();
        if (address == null) return;
        openAddress = address;
        Events.add(this);
        if (group != null) {
            Groups.Group g = Groups.get(this, address);
            if (g != null) group = g;
            updateGroupHeader();
            Groups.flushAsync(this); // הזדמנות לשלוח הודעות שממתינות
        }
        reload();
        flushReads();
        if (style == 2) { ui.removeCallbacks(kpBlink); ui.post(kpBlink); }
    }

    @Override
    protected void onPause() {
        if (address != null && address.equals(openAddress)) openAddress = null;
        ui.removeCallbacks(kpBlink);
        Events.remove(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        recorder.cancel();
        stopPlay();
        destroyed = true;
        picCancel.set(true);
        ui.removeCallbacks(clearHighlight);
        Session s = session;
        session = null;
        if (s != null) s.close();
        io.shutdownNow(); // מפסיק גם שליחה/המתנה שרצה
        super.onDestroy();
    }

    @Override
    public void onEvent(String kind, String arg) {
        if (Events.PROGRESS.equals(kind)) { onRxProgress(arg); return; }
        if (address == null || !address.equals(arg)) return;
        if (Events.CHAT.equals(kind)) {
            if (group != null) {
                Groups.Group g = Groups.get(this, address);
                if (g != null) { group = g; updateGroupHeader(); }
            }
            reload();
            flushReads();
        } else if (Events.VOICE.equals(kind)) {
            onVoiceArrived();
        }
    }

    private final Runnable clearHighlight = new Runnable() {
        @Override public void run() {
            highlightPos = -1;
            if (adapter != null) adapter.notifyDataSetChanged();
        }
    };

    /** הגיעה הודעה קולית והצ'אט פתוח: גוללים אליה, מדגישים לרגע ורוטטים קצרות. */
    private void onVoiceArrived() {
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (msgs.get(i).isVoice() && !msgs.get(i).out) {
                highlightPos = i;
                list.setSelection(i);
                adapter.notifyDataSetChanged();
                ui.removeCallbacks(clearHighlight);
                ui.postDelayed(clearHighlight, 2500);
                break;
            }
        }
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(150);
        } catch (RuntimeException ignored) { }
    }

    // ------------------------------------------------------------ אישורי קריאה

    /** הצ'אט גלוי: ההודעות הנכנסות נקראו. שולחים READ (פעם אחת לכל הודעה) ומסמנים. */
    private void flushReads() {
        if (address == null || destroyed) return;
        final Context app = getApplicationContext();
        ChatStore.markInboundSeen(app, address);
        BtService.refreshChatNotification(app); // מסיר מהסטטוס בר את ההתראות על הודעות שנקראו
        if (group != null) return; // בקבוצה אין אישורי קריאה
        try {
            io.execute(new Runnable() {
                @Override public void run() { sendPendingReads(app); }
            });
        } catch (RuntimeException ignored) { } // RejectedExecutionException אחרי onDestroy
    }

    private void sendPendingReads(Context app) {
        List<Long> ids = ChatStore.pendingReadIds(app, address);
        if (ids.isEmpty()) return;
        Session s = null;
        try {
            s = BtService.openSession(address); // מעדיפים חיבור נכנס פתוח
            if (s == null) s = ensureSession();
            for (Long id : ids) {
                s.sendRead(id);
                ChatStore.markReadSent(app, address, id);
            }
        } catch (IOException e) {
            if (s != null && s == session) { s.close(); session = null; }
        } catch (InterruptedException e) {
            // הצ'אט נסגר
        } catch (RuntimeException ignored) { }
    }

    // ------------------------------------------------------------ תמונות

    private void onPicClick(int pos, ChatStore.Msg m) {
        if (touch) { openImage(m); return; }
        // מכשיר מקשים: לחיצה כפולה על אישור
        long now = SystemClock.uptimeMillis();
        if (pos == lastPicPos && now - lastPicTime <= 700) {
            lastPicPos = -1;
            openImage(m);
        } else {
            lastPicPos = pos;
            lastPicTime = now;
            Toast.makeText(this, R.string.img_tap_again, Toast.LENGTH_SHORT).show();
        }
    }

    /** לחיצה על קובץ בשיחה: קובץ שהתקבל פותח את התיקייה שבה נשמר; קובץ שנשלח מציג הודעה שנשלח. */
    private void openFileMessage(ChatStore.Msg m) {
        if (m.out) {
            Toast.makeText(this, getString(R.string.chat_file_sent_toast, m.text), Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = Storage.folderIntent(this);
            if (getPackageManager().resolveActivity(i, 0) != null) { startActivity(i); return; }
        } catch (RuntimeException ignored) { }
        try {
            Intent d = new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS);
            if (getPackageManager().resolveActivity(d, 0) != null) { startActivity(d); return; }
        } catch (RuntimeException ignored) { }
        Toast.makeText(this, getString(R.string.chat_file_saved_toast, m.text, Storage.receiveDirLabel(this)), Toast.LENGTH_LONG).show();
    }

    private void openImage(ChatStore.Msg m) {
        Intent i = new Intent(this, ImageViewerActivity.class);
        i.putExtra(ImageViewerActivity.EXTRA_NAME, m.text);
        startActivity(i);
    }

    /** שם התצוגה של קובץ מצורף (כל סוג), או "file" אם אין. */
    private String attachNameOf(Uri u) {
        String name = null;
        if ("file".equals(u.getScheme())) {
            name = new File(u.getPath()).getName();
        } else {
            Cursor c = null;
            try {
                c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (RuntimeException ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
        return name == null || name.length() == 0 ? "file" : name;
    }

    /** גודל הקובץ המצורף בבתים, או -1 אם לא ידוע. */
    private long attachSizeOf(Uri u) {
        if ("file".equals(u.getScheme())) return new File(u.getPath()).length();
        Cursor c = null;
        try {
            c = getContentResolver().query(u, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (RuntimeException ignored) {
        } finally {
            if (c != null) c.close();
        }
        return -1;
    }

    private String imageNameOf(Uri u) {
        String name = null;
        if ("file".equals(u.getScheme())) {
            name = new File(u.getPath()).getName();
        } else {
            Cursor c = null;
            try {
                c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (RuntimeException ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
        if (name == null || name.length() == 0) name = "image";
        if (Storage.isImageName(name)) return name;
        String mime = null;
        try { mime = getContentResolver().getType(u); } catch (RuntimeException ignored) { }
        if (mime == null) return null;
        if (mime.equals("image/jpeg")) return name + ".jpg";
        if (mime.equals("image/png")) return name + ".png";
        if (mime.equals("image/gif")) return name + ".gif";
        if (mime.equals("image/webp")) return name + ".webp";
        if (mime.equals("image/bmp")) return name + ".bmp";
        return null;
    }

    /** ביטול ההעברה שמוצגת בשורת ההתקדמות: שליחה או קבלה. */
    private void cancelTransfer() {
        if (picSending) picCancel.set(true);
        else if (rxActive) BtService.cancelReceiving(address);
    }

    private void onRxProgress(String arg) {
        if (arg == null || address == null || picSending) return;
        String[] p = arg.split("\\|", 4);
        if (p.length < 4 || !address.equals(p[2])) return;
        int pct;
        try { pct = Integer.parseInt(p[1]); } catch (NumberFormatException e) { return; }
        if (pct < 0 || !"1".equals(p[3])) {
            if (rxActive) { rxActive = false; sendProgressT.setVisibility(View.GONE); }
            return;
        }
        String kind = Storage.isImageName(p[0]) ? getString(R.string.kind_image)
                : Storage.isVoiceName(p[0]) ? getString(R.string.kind_voice) : getString(R.string.kind_file);
        rxActive = true;
        sendProgressT.setText(getString(R.string.receiving_chat, kind, pct));
        sendProgressT.setVisibility(View.VISIBLE);
    }

    private void setPicProgress(final int idx, final int total, final int pct) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                sendProgressT.setText(getString(R.string.sending_pics, idx, total, pct));
                sendProgressT.setVisibility(View.VISIBLE);
            }
        });
    }

    /** שולח תמונות על ה-session של הצ'אט: עותק פנימי, בועה מיידית עם ✓, ואחרי השליחה ✓✓. */
    private void sendImages(final List<Uri> uris) {
        if (picSending) { Toast.makeText(this, R.string.sending_pics_busy, Toast.LENGTH_SHORT).show(); return; }
        final Context app = getApplicationContext();
        picSending = true;
        picCancel.set(false);
        setPicProgress(1, uris.size(), 0);
        try {
            io.execute(new Runnable() {
                @Override public void run() {
                    int total = uris.size();
                    final List<Uri> failed = new java.util.ArrayList<Uri>();
                    final String[] failReason = {null};
                    try {
                        for (int i = 0; i < total && !picCancel.get(); i++) {
                            final int idx = i + 1;
                            setPicProgress(idx, total, 0);
                            Uri u = uris.get(i);
                            String picName = imageNameOf(u);
                            final boolean isPic = picName != null;
                            String name = isPic ? picName : attachNameOf(u);
                            long declared = attachSizeOf(u);
                            if (declared > MAX_ATTACH_BYTES) { fail(getString(R.string.chat_file_too_big, name)); continue; }
                            File copy;
                            boolean temp = true; // עותק זמני שנמחק אחרי השליחה (קובץ מקורי לא נוגעים בו)
                            if (isPic) copy = Storage.storeImage(app, u, name);
                            else if ("file".equals(u.getScheme())) { copy = new File(u.getPath()); temp = false; }
                            else copy = Storage.storeTemp(app, u, name);
                            if (copy == null) { fail(getString(isPic ? R.string.img_open_failed : R.string.file_open_failed)); continue; }
                            if (copy.length() > MAX_ATTACH_BYTES) {
                                if (temp) copy.delete();
                                fail(getString(R.string.chat_file_too_big, name));
                                continue;
                            }
                            ChatStore.add(app, address, new ChatStore.Msg(System.currentTimeMillis(), true, isPic ? ChatStore.T_PIC : ChatStore.T_FILE, copy.getName(), 0, ChatStore.S_SENT));
                            Events.post(Events.CHAT, address);
                            String err = null;
                            try {
                                final int tot2 = total;
                                err = sendLocalFile(copy, picCancel, new Session.SendProgress() {
                                    @Override public void onProgress(long sent, long tot) {
                                        setPicProgress(idx, tot2, tot > 0 ? (int) (sent * 100 / tot) : 0);
                                    }
                                });
                            } catch (IOException e) {
                                err = Fmt.heb(e.getMessage());
                            } catch (RuntimeException e) {
                                err = Fmt.heb(e.getMessage());
                            }
                            if (err == null) {
                                ChatStore.markDelivered(app, address, copy.getName());
                                if (isPic) ChatStore.setMsgId(app, address, copy.getName(), session == null ? 0 : session.lastSentId);
                                else if (temp) copy.delete();
                            } else {
                                ChatStore.removeOut(app, address, copy.getName());
                                if (isPic || temp) copy.delete();
                                if (!picCancel.get()) { failed.add(u); failReason[0] = err; }
                            }
                            Events.post(Events.CHAT, address);
                        }
                    } catch (InterruptedException e) {
                        // הצ'אט נסגר
                    } finally {
                        picSending = false;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                sendProgressT.setVisibility(View.GONE);
                                if (!failed.isEmpty() && !destroyed) offerRetry(failed, failReason[0]);
                            }
                        });
                    }
                }
            });
        } catch (RuntimeException e) {
            picSending = false;
            sendProgressT.setVisibility(View.GONE);
        }
    }

    /** תמונות או קבצים לא נשלחו: מציעים לנסות שוב (למשל כשהמחשב היה כבוי). */
    private void offerRetry(final List<Uri> failed, String reason) {
        UiKit.AlertDlg d = new UiKit.Alert(this)
                .setMessage(getString(R.string.chat_failed) + ": " + reason + "\n\n" + getString(R.string.retry_offer, failed.size()))
                .setPositiveButton(R.string.retry_btn, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) { sendImages(failed); }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        d.show();
        android.widget.Button b = d.getButton(DialogInterface.BUTTON_POSITIVE);
        if (b != null) b.requestFocus();
    }

    private void reload() {
        int before = msgs.size();
        // גוללים לסוף רק אם המשתמש כבר היה בסוף, בטעינה הראשונה, או כשההודעה החדשה היא שלו.
        // אחרת מי שדפדף אחורה היה מקבל קפיצה בכל הודעה שמגיעה או בכל שינוי
        boolean follow = before == 0 || list.getLastVisiblePosition() >= before - 1;
        msgs.clear();
        msgs.addAll(ChatStore.load(this, address));
        if (!follow && msgs.size() > before && msgs.get(msgs.size() - 1).out) follow = true;
        emptyT.setVisibility(msgs.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
        if (follow && !msgs.isEmpty()) list.setSelection(msgs.size() - 1);
        updateJumpButton();
    }

    // ------------------------------------------------------------ חזרה להודעה האחרונה

    private TextView jumpBtn;

    /** כפתור עגול עם חץ למטה, למטה במרכז: מופיע כשמדפדפים אחורה וחוזר לסוף השיחה (גם במקשים: שמאלה = פוקוס, אישור = חזרה). */
    private void setupJumpButton() {
        jumpBtn = new TextView(this);
        jumpBtn.setText("↓");
        jumpBtn.setTextColor(0xFFFFFFFF);
        jumpBtn.setTextSize(18);
        jumpBtn.setGravity(android.view.Gravity.CENTER);
        jumpBtn.setContentDescription(getString(R.string.cd_jump_last));
        jumpBtn.setFocusable(true);
        jumpBtn.setClickable(true);
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, UiKit.rect(this, 0xFF1B9E4B, 22, 0xFFFFFFFF, 3));
        bg.addState(new int[]{android.R.attr.state_pressed}, UiKit.rect(this, 0xFF1B9E4B, 22));
        bg.addState(new int[]{}, UiKit.rect(this, 0xEE455A64, 22, 0x55FFFFFF, 1));
        jumpBtn.setBackgroundDrawable(bg);
        jumpBtn.setVisibility(View.GONE);
        jumpBtn.setNextFocusUpId(R.id.chatList);
        jumpBtn.setNextFocusDownId(R.id.chatInput);
        jumpBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { jumpToLast(); }
        });
        int size = UiKit.dp(this, 36);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(size, size,
                android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = UiKit.dp(this, 4);
        ((android.widget.FrameLayout) list.getParent()).addView(jumpBtn, lp);
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(android.widget.AbsListView v, int state) { }
            @Override public void onScroll(android.widget.AbsListView v, int first, int visible, int total) { updateJumpButton(); }
        });
    }

    private void updateJumpButton() {
        if (jumpBtn == null) return;
        boolean away = !msgs.isEmpty() && list.getLastVisiblePosition() < msgs.size() - 1;
        int want = away ? View.VISIBLE : View.GONE;
        if (jumpBtn.getVisibility() == want) return;
        // הכפתור נעלם כשהממוקד בו: מחזירים את הפוקוס לרשימה, כדי שלא יאבד
        if (!away && jumpBtn.hasFocus()) list.requestFocus();
        jumpBtn.setVisibility(want);
    }

    private void jumpToLast() {
        if (msgs.isEmpty()) return;
        list.requestFocus();
        list.setSelection(msgs.size() - 1);
        updateJumpButton();
    }

    private static String mmss(int s) {
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    // ------------------------------------------------------------ חיבור ושליחה

    /** חיבור פתוח לשליחה (מהשרשור של io בלבד). אם נפל, פותח חדש. */
    private Session ensureSession() throws IOException, InterruptedException {
        Session s0 = ensureSessionRaw();
        if (ChatStore.pendingAnnounce(getApplicationContext(), address)) {
            s0.sendNewChat(); // נכשל => IOException, והדגל נשאר לניסיון הבא
            ChatStore.setPendingAnnounce(getApplicationContext(), address, false);
        }
        return s0;
    }

    private Session ensureSessionRaw() throws IOException, InterruptedException {
        if (session == null || session.isClosed()) {
            BluetoothDevice dev = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address);
            Session s;
            try {
                s = Connector.connect(getApplicationContext(), dev, new Connector.QuietListener() {
                    @Override public void onRead(Session sess, long msgId) {
                        if (ChatStore.markRead(getApplicationContext(), address, msgId)) Events.post(Events.CHAT, address);
                    }
                }, null);
            } catch (IOException e) {
                throw new IOException(getString(R.string.chat_connect_failed));
            }
            if (destroyed) { // ה-Activity נסגר בזמן ההתחברות: לא משאירים חיבור יתום
                s.close();
                throw new InterruptedException();
            }
            s.newChatHandler = new Runnable() {
                @Override public void run() {
                    if (ChatStore.newThread(getApplicationContext(), address)) Events.post(Events.CHAT, address);
                }
            };
            session = s;
        }
        return session;
    }

    private void fail(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                Toast.makeText(ChatActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void send() {
        final String typed = input.getText().toString().trim();
        if (typed.length() == 0) return;
        if (group != null) { sendToGroup(typed); return; }
        // טיוטה שנשמרה קודם נשלחת יחד עם ההודעה הזו
        final String saved = Prefs.draft(getApplicationContext(), address);
        final String text = saved.length() == 0 ? typed : saved + "\n" + typed;
        input.setText("");
        input.requestFocus();
        final Context app = getApplicationContext();
        io.execute(new Runnable() {
            @Override public void run() {
                String err = null;
                long msgId = 0;
                try {
                    msgId = trySendText(text);
                    if (msgId == 0) err = "לא התקבל אישור";
                } catch (IOException e) {
                    err = Fmt.heb(e.getMessage());
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    err = Fmt.heb(e.getMessage());
                }
                if (err == null) {
                    Prefs.setDraft(app, address, "");
                    ChatStore.add(app, address, new ChatStore.Msg(System.currentTimeMillis(), true, ChatStore.T_TEXT, text, msgId, ChatStore.S_DELIVERED));
                    Events.post(Events.CHAT, address);
                } else {
                    final String m = err;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (destroyed) return;
                            offerDraft(text, m);
                        }
                    });
                }
            }
        });
    }

    // ------------------------------------------------------------ קבוצה

    /** כותרת המשנה: המשתתפים (או שהקבוצה נסגרה). */
    private void updateGroupHeader() {
        if (group == null) return;
        if (group.closed) { subT.setText(R.string.group_sub_closed); return; }
        List<String> others = group.others();
        StringBuilder sb = new StringBuilder(getString(R.string.chat_me));
        for (String n : others) sb.append(", ").append(n);
        subT.setText(sb.toString());
    }

    /** שליחה לקבוצה: ההודעה נשמרת מיד, והמסירה ממשיכה ברקע גם למי שלא בטווח כרגע. */
    private void sendToGroup(final String text) {
        if (group.closed) { Toast.makeText(this, R.string.group_closed_cant_send, Toast.LENGTH_LONG).show(); return; }
        input.setText("");
        input.requestFocus();
        final Context app = getApplicationContext();
        final Groups.Group g = group;
        io.execute(new Runnable() {
            @Override public void run() {
                final int pending = Groups.send(app, g, text);
                if (pending > 0) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (destroyed) return;
                            Toast.makeText(ChatActivity.this, getString(R.string.group_pending, pending), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        });
    }

    /** תפריט הקבוצה: משתתפים, הוספה/הוצאה (מנהל), יציאה או סגירה. */
    private void showGroupMenu() {
        final List<String> labels = new ArrayList<String>();
        final List<Integer> ids = new ArrayList<Integer>();
        labels.add(getString(R.string.group_members)); ids.add(0);
        if (group.mine() && !group.closed) {
            labels.add(getString(R.string.group_add_members)); ids.add(1);
            if (!group.members.isEmpty()) { labels.add(getString(R.string.group_remove_member)); ids.add(2); }
        }
        if (!group.closed) { labels.add(getString(group.mine() ? R.string.group_close : R.string.group_leave)); ids.add(3); }
        else { labels.add(getString(R.string.group_forget)); ids.add(4); }
        new UiKit.ListDialog(this)
                .setTitle(group.name)
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        int id = ids.get(which);
                        if (id == 0) showGroupMembers();
                        else if (id == 1) pickGroupMembers();
                        else if (id == 2) pickMemberToRemove();
                        else if (id == 3) confirmLeaveGroup();
                        else confirmForgetGroup();
                    }
                })
                .show();
    }

    private void showGroupMembers() {
        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.chat_me));
        if (group.mine()) sb.append(" (").append(getString(R.string.group_admin)).append(")");
        if (!group.mine()) sb.append("\n").append(group.ownerName).append(" (").append(getString(R.string.group_admin)).append(")");
        for (Groups.Member m : group.members) sb.append("\n").append(m.name);
        new UiKit.Alert(this)
                .setTitle(getString(R.string.group_members))
                .setMessage(sb.toString())
                .setPositiveButton(android.R.string.ok, null)
                .create().show();
    }

    /** הוספת חברים: מכשירים מצומדים שעוד לא בקבוצה. */
    private void pickGroupMembers() {
        final List<String> addrs = new ArrayList<String>();
        final List<String> names = new ArrayList<String>();
        BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
        try {
            if (bt != null && bt.getBondedDevices() != null) {
                for (BluetoothDevice d : bt.getBondedDevices()) {
                    if (MainActivity.isAudio(d) || group.member(d.getAddress()) != null) continue;
                    addrs.add(d.getAddress());
                    names.add(DeviceNames.display(this, d));
                }
            }
        } catch (SecurityException ignored) { }
        if (addrs.isEmpty()) { Toast.makeText(this, R.string.group_no_more_devices, Toast.LENGTH_SHORT).show(); return; }
        final boolean[] sel = new boolean[addrs.size()];
        new AlertDialog.Builder(this)
                .setTitle(R.string.group_add_members)
                .setMultiChoiceItems(names.toArray(new String[0]), sel, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(DialogInterface d, int which, boolean on) { sel[which] = on; }
                })
                .setPositiveButton(R.string.group_add_btn, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        final List<String> a = new ArrayList<String>(), n = new ArrayList<String>();
                        for (int i = 0; i < sel.length; i++) if (sel[i]) { a.add(addrs.get(i)); n.add(names.get(i)); }
                        if (a.isEmpty()) return;
                        Groups.addMembers(getApplicationContext(), group, a, n);
                        group = Groups.get(getApplicationContext(), address);
                        updateGroupHeader();
                        reload();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void pickMemberToRemove() {
        final List<Groups.Member> ms = new ArrayList<Groups.Member>(group.members);
        String[] names = new String[ms.size()];
        for (int i = 0; i < names.length; i++) names[i] = ms.get(i).name;
        new UiKit.ListDialog(this)
                .setTitle(getString(R.string.group_remove_member))
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Groups.removeMember(getApplicationContext(), group, ms.get(which).address);
                        group = Groups.get(getApplicationContext(), address);
                        updateGroupHeader();
                        reload();
                    }
                })
                .show();
    }

    private void confirmLeaveGroup() {
        UiKit.AlertDlg d = new UiKit.Alert(this)
                .setMessage(getString(group.mine() ? R.string.group_close_confirm : R.string.group_leave_confirm, group.name))
                .setPositiveButton(group.mine() ? R.string.group_close : R.string.group_leave, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) {
                        Groups.leave(getApplicationContext(), group);
                        group = Groups.get(getApplicationContext(), address);
                        updateGroupHeader();
                        reload();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        d.show();
        android.widget.Button neg = d.getButton(DialogInterface.BUTTON_NEGATIVE);
        if (neg != null) neg.requestFocus();
    }

    private void confirmForgetGroup() {
        UiKit.AlertDlg d = new UiKit.Alert(this)
                .setMessage(getString(R.string.group_forget_confirm, group.name))
                .setPositiveButton(R.string.chat_delete_btn, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) {
                        Groups.forget(getApplicationContext(), group);
                        finish();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        d.show();
        android.widget.Button neg = d.getButton(DialogInterface.BUTTON_NEGATIVE);
        if (neg != null) neg.requestFocus();
    }

    /** ההודעה לא נשלחה: מציעים לשמור אותה כטיוטה שתישלח עם ההודעה הבאה. ביטול מחזיר את הטקסט לתיבה. */
    private void offerDraft(final String text, String reason) {
        UiKit.AlertDlg d = new UiKit.Alert(this)
                .setMessage(getString(R.string.chat_failed) + ": " + reason + "\n\n" + getString(R.string.draft_offer))
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) {
                        Prefs.setDraft(getApplicationContext(), address, text);
                        Toast.makeText(ChatActivity.this, R.string.draft_saved, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) { restoreText(text); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface x) { restoreText(text); }
                })
                .create();
        d.show();
        android.widget.Button b = d.getButton(DialogInterface.BUTTON_POSITIVE);
        if (b != null) b.requestFocus();
    }

    private void restoreText(String text) {
        input.setText(text);
        input.setSelection(text.length());
    }

    /** שולח, ובכשל מנסה פעם אחת חיבור חדש (החיבור הישן אולי נפל). */
    private long trySendText(String text) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            Session s = ensureSession();
            try {
                long id = s.sendTextWithId(text);
                Usage.record(getApplicationContext(), address);
                return id;
            } catch (IOException e) {
                s.close();
                session = null;
                if (attempt == 1) throw e;
            }
        }
        return 0;
    }

    // ------------------------------------------------------------ הקלטה

    private void toggleRecording() {
        if (group != null) { Toast.makeText(this, R.string.group_text_only, Toast.LENGTH_SHORT).show(); return; }
        if (recorder.isRecording()) { stopRecordingAndSend(); return; }
        if (!Perms.has(this, Manifest.permission.RECORD_AUDIO)) {
            if (android.os.Build.VERSION.SDK_INT >= 23) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startRecording();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_MIC) {
            if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) startRecording();
            else Toast.makeText(this, R.string.voice_no_mic, Toast.LENGTH_LONG).show();
        }
    }

    private void startRecording() {
        stopPlay();
        if (!recorder.start(this)) {
            Toast.makeText(this, R.string.voice_no_mic, Toast.LENGTH_LONG).show();
            return;
        }
        recBar.setVisibility(View.VISIBLE);
        inputRow.setVisibility(View.GONE);
        if (style == 2) { kpCompose.setVisibility(View.GONE); kpBar.setVisibility(View.GONE); }
        recPauseBtn.setVisibility(recorder.canPause() ? View.VISIBLE : View.GONE);
        updateRecUi();
        ui.postDelayed(recTick, 300);
        recPauseBtn.requestFocus();
    }

    private void updateRecUi() {
        boolean paused = recorder.isPaused();
        recT.setText(getString(paused ? R.string.voice_paused : R.string.voice_recording, mmss((int) (recorder.elapsedMs() / 1000))));
        recPauseBtn.setIcon(paused ? IconView.PLAY : IconView.PAUSE);
        if (lblPause != null) lblPause.setText(paused ? R.string.rec_lbl_resume : R.string.rec_lbl_pause);
    }

    private void togglePause() {
        if (!recorder.isRecording() || !recorder.canPause()) return;
        if (recorder.isPaused()) recorder.resume(); else recorder.pause();
        updateRecUi();
    }

    private void endRecordingUi() {
        ui.removeCallbacks(recTick);
        recBar.setVisibility(View.GONE);
        if (style == 2) {
            kpCompose.setVisibility(View.VISIBLE);
            kpBar.setVisibility(View.VISIBLE);
        } else {
            inputRow.setVisibility(View.VISIBLE);
        }
        input.requestFocus();
    }

    private void cancelRecording() {
        recorder.cancel();
        endRecordingUi();
    }

    private void setVoiceProgress(final int pct) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                sendProgressT.setText(getString(R.string.sending_voice, pct));
                sendProgressT.setVisibility(View.VISIBLE);
            }
        });
    }

    private void stopRecordingAndSend() {
        final File f = recorder.stop(this);
        endRecordingUi();
        if (f == null) {
            Toast.makeText(this, R.string.voice_too_short, Toast.LENGTH_SHORT).show();
            return;
        }
        if (Prefs.voicePreview(this)) showVoicePreview(f); else sendRecorded(f);
    }

    /** האזנה להקלטה לפני שליחה (אם הוגדר בהגדרות): שלח, האזן, או מחק. */
    private void showVoicePreview(final File f) {
        final MediaPlayer[] mp = new MediaPlayer[1];
        final UiKit.AlertDlg d = new UiKit.Alert(this)
                .setMessage("ההקלטה מוכנה")
                .setCancelable(false)
                .setPositiveButton("שלח", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dl, int w) { releasePreview(mp); sendRecorded(f); }
                })
                .setNegativeButton("מחק", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dl, int w) { releasePreview(mp); f.delete(); }
                })
                .setNeutralButton("האזן", null)
                .create();
        d.show();
        d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mp[0] != null) { releasePreview(mp); return; }
                try {
                    MediaPlayer m = new MediaPlayer();
                    FileInputStream in = new FileInputStream(f);
                    try { m.setDataSource(in.getFD()); } finally { in.close(); }
                    m.prepare();
                    m.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                        @Override public void onCompletion(MediaPlayer p) { releasePreview(mp); }
                    });
                    m.start();
                    mp[0] = m;
                } catch (IOException e) {
                    Toast.makeText(ChatActivity.this, R.string.voice_play_failed, Toast.LENGTH_SHORT).show();
                } catch (RuntimeException e) {
                    Toast.makeText(ChatActivity.this, R.string.voice_play_failed, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private void releasePreview(MediaPlayer[] mp) {
        MediaPlayer m = mp[0];
        mp[0] = null;
        if (m == null) return;
        try { m.stop(); } catch (RuntimeException ignored) { }
        try { m.release(); } catch (RuntimeException ignored) { }
    }

    private void sendRecorded(final File f) {
        final Context app = getApplicationContext();
        final boolean track = !picSending; // אם נשלחות תמונות עכשיו: בלי שורת ביטול נפרדת
        final AtomicBoolean vcancel = track ? picCancel : new AtomicBoolean(false);
        if (track) {
            picSending = true;
            picCancel.set(false);
            setVoiceProgress(0);
        }
        io.execute(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    err = sendLocalFile(f, vcancel, track ? new Session.SendProgress() {
                        @Override public void onProgress(long sent, long tot) {
                            setVoiceProgress(tot > 0 ? (int) (sent * 100 / tot) : 0);
                        }
                    } : null);
                } catch (IOException e) {
                    err = Fmt.heb(e.getMessage());
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    err = Fmt.heb(e.getMessage());
                } finally {
                    if (track) {
                        picSending = false;
                        ui.post(new Runnable() {
                            @Override public void run() { sendProgressT.setVisibility(View.GONE); }
                        });
                    }
                }
                if (err == null) {
                    ChatStore.add(app, address, new ChatStore.Msg(System.currentTimeMillis(), true, ChatStore.T_VOICE, f.getName(), session == null ? 0 : session.lastSentId, ChatStore.S_DELIVERED));
                    Events.post(Events.CHAT, address);
                } else {
                    f.delete();
                    fail(getString(R.string.chat_failed) + ": " + err);
                }
            }
        });
    }

    /** שולח את ההקלטה כקובץ רגיל. מחזיר null בהצלחה, אחרת הודעת שגיאה. */
    private String sendLocalFile(File f, AtomicBoolean cancel, Session.SendProgress progress) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            Session s = ensureSession();
            try {
                FileInputStream in = new FileInputStream(f);
                int r;
                try {
                    r = s.sendFile(in, f.getName(), f.length(), progress, cancel, true);
                } finally {
                    try { in.close(); } catch (IOException ignored) { }
                }
                if (r == Session.R_OK) { Usage.record(getApplicationContext(), address); return null; }
                if (r == Session.R_REJECTED) return getString(R.string.send_rejected);
                if (r == Session.R_CANCELLED) return getString(R.string.send_cancelled);
                if (r == Session.R_HASH) return "הקובץ הגיע פגום";
                return "שגיאה בצד המקבל";
            } catch (IOException e) {
                s.close();
                session = null;
                if (attempt == 1) throw e;
            }
        }
        return "השליחה נכשלה";
    }

    // ------------------------------------------------------------ השמעה

    private void stopPlay() {
        MediaPlayer p = player;
        player = null;
        playingFile = null;
        playingWave = null;
        ui.removeCallbacks(playTick);
        if (p != null) {
            try { p.stop(); } catch (RuntimeException ignored) { }
            try { p.release(); } catch (RuntimeException ignored) { }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void togglePlay(ChatStore.Msg m) {
        boolean same = m.text.equals(playingFile);
        stopPlay();
        if (same) return;
        File f = new File(Storage.voiceDir(this), m.text);
        if (!f.exists()) { Toast.makeText(this, R.string.voice_play_failed, Toast.LENGTH_SHORT).show(); return; }
        MediaPlayer mp = new MediaPlayer();
        try {
            FileInputStream in = new FileInputStream(f);
            try { mp.setDataSource(in.getFD()); } finally { in.close(); }
            mp.prepare();
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) { stopPlay(); }
            });
            mp.start();
        } catch (IOException e) {
            try { mp.release(); } catch (RuntimeException ignored) { }
            Toast.makeText(this, R.string.voice_play_failed, Toast.LENGTH_SHORT).show();
            return;
        } catch (RuntimeException e) {
            try { mp.release(); } catch (RuntimeException ignored) { }
            Toast.makeText(this, R.string.voice_play_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        player = mp;
        playingFile = m.text;
        adapter.notifyDataSetChanged();
        ui.postDelayed(playTick, 150);
    }

    // ------------------------------------------------------------ מקשים ותפריט

    private void showMenu() {
        if (group != null) { showGroupChatMenu(); return; }
        final String[] items = {getString(R.string.chat_menu_style), getString(R.string.chat_menu_paste), getString(R.string.chat_delete), getString(R.string.menu_new_chat), getString(R.string.menu_other_chats)};
        new UiKit.ListDialog(this)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            chooseStyle();
                        } else if (which == 1) {
                            pasteFromClipboard();
                        } else if (which == 2) {
                            ChatStore.confirmDelete(ChatActivity.this, address, deviceName, new Runnable() {
                                @Override public void run() { stopPlay(); finish(); }
                            });
                        } else if (which == 3) {
                            stopPlay();
                            if (ChatStore.newThread(getApplicationContext(), address)) announceNewChat();
                            else Toast.makeText(ChatActivity.this, R.string.chat_new_still_empty, Toast.LENGTH_SHORT).show();
                            reload();
                        } else {
                            showOtherChats();
                        }
                    }
                })
                .show();
    }

    /** תפריט בשיחת קבוצה: הקבוצה, סגנון, הדבקה, מחיקת ההיסטוריה. */
    private void showGroupChatMenu() {
        final String[] items = {getString(R.string.group_menu), getString(R.string.chat_menu_style), getString(R.string.chat_menu_paste), getString(R.string.chat_delete)};
        new UiKit.ListDialog(this)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) showGroupMenu();
                        else if (which == 1) chooseStyle();
                        else if (which == 2) pasteFromClipboard();
                        else ChatStore.confirmDelete(ChatActivity.this, address, deviceName, new Runnable() {
                            @Override public void run() { reload(); }
                        });
                    }
                })
                .show();
    }

    /** הדבקה כללית מהלוח: תמונה נשלחת (אחרי תצוגה מקדימה), וטקסט מוכנס בתיבת הכתיבה בסמן. */
    private void pasteFromClipboard() { pasteFromClipboard(0); }

    /**
     * באנדרואיד 10 ומעלה (ובשיאומי במיוחד) הלוח נקרא רק כשהחלון בפוקוס, ובדיוק אחרי סגירת התפריט הפוקוס עוד לא חזר.
     * לכן ממתינים רגע וחוזרים על הניסיון פעם אחת, ורק אז מודיעים שאין מה להדביק.
     */
    private void pasteFromClipboard(final int attempt) {
        Uri pu = PasteEditText.clipImage(this);
        if (pu != null) { onImagePasted(pu); return; }
        CharSequence t = PasteEditText.clipText(this);
        if (t == null || t.length() == 0) {
            if (attempt < 2) {
                ui.postDelayed(new Runnable() {
                    @Override public void run() { if (!destroyed) pasteFromClipboard(attempt + 1); }
                }, 250);
                return;
            }
            Toast.makeText(this, R.string.paste_none, Toast.LENGTH_LONG).show();
            return;
        }
        int s = Math.max(0, input.getSelectionStart()), e = Math.max(0, input.getSelectionEnd());
        input.getText().replace(Math.min(s, e), Math.max(s, e), t);
        input.requestFocus();
    }

    /** מודיע לצד השני (אם מחובר) שנפתח צ'אט חדש, כדי שגם אצלו ההודעות ייכנסו לשיחה חדשה. */
    private void announceNewChat() {
        io.execute(new Runnable() {
            @Override public void run() {
                // הדגל נשמר עד שההודעה מגיעה למכשיר השני, גם אם הוא לא נגיש עכשיו
                ChatStore.setPendingAnnounce(getApplicationContext(), address, true);
                try { ensureSession(); } catch (Exception ignored) { } // ensureSession שולח את ההודעה ומנקה את הדגל
            }
        });
    }

    /** רשימת כל השיחות עם המכשיר (החדשה למעלה), עם תאריך תחילה ומספר הודעות; בחירה מעבירה אליה. */
    private void showOtherChats() {
        final List<Integer> ths = ChatStore.threads(this, address);
        if (ths.size() < 2) { Toast.makeText(this, R.string.chats_no_others, Toast.LENGTH_SHORT).show(); return; }
        final int act = ChatStore.activeThread(this, address);
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("dd/MM/yy HH:mm");
        String[] labels = new String[ths.size()];
        for (int i = 0; i < labels.length; i++) {
            List<ChatStore.Msg> l = ChatStore.loadThread(this, address, ths.get(i));
            String when = l.isEmpty() ? getString(R.string.chats_empty) : df.format(new Date(l.get(0).time)) + " · " + getString(R.string.chats_count, l.size());
            labels[i] = getString(R.string.chats_item, ths.get(i), when) + (ths.get(i) == act ? " ✓" : "");
        }
        new UiKit.ListDialog(this)
                .setTitle(getString(R.string.chats_title, Fmt.ltr(deviceName)))
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        stopPlay();
                        ChatStore.setActiveThread(getApplicationContext(), address, ths.get(which));
                        reload();
                    }
                })
                .show();
    }

    private static final long PASTE_MAX_BYTES = 25L * 1024 * 1024;

    /** תמונה שהודבקה: העתקה לקובץ זמני ברקע (עם הגבלת גודל), תצוגה מקדימה ואישור, ואז שליחה כתמונה רגילה מהצ'אט. */
    private void onImagePasted(final Uri uri) {
        if (group != null) { Toast.makeText(this, R.string.group_text_only, Toast.LENGTH_SHORT).show(); return; }
        final String name = imageNameOf(uri);
        if (name == null) { Toast.makeText(this, R.string.paste_failed, Toast.LENGTH_LONG).show(); return; }
        if (picSending) { Toast.makeText(this, R.string.sending_pics_busy, Toast.LENGTH_SHORT).show(); return; }
        final File dir = new File(getCacheDir(), "paste");
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File o : old) o.delete();
        final File dest = new File(dir, Storage.sanitize(name));
        try {
            io.execute(new Runnable() {
                @Override public void run() {
                    boolean ok = false;
                    java.io.InputStream in = null;
                    java.io.OutputStream out = null;
                    try {
                        in = getContentResolver().openInputStream(uri);
                        if (in != null) {
                            out = new java.io.FileOutputStream(dest);
                            byte[] buf = new byte[32 * 1024];
                            long total = 0;
                            int n;
                            ok = true;
                            while ((n = in.read(buf)) > 0) {
                                total += n;
                                if (total > PASTE_MAX_BYTES) { ok = false; break; }
                                out.write(buf, 0, n);
                            }
                        }
                    } catch (IOException e) {
                        ok = false;
                    } catch (RuntimeException e) { // כולל SecurityException
                        ok = false;
                    } finally {
                        try { if (in != null) in.close(); } catch (IOException ignored) { }
                        try { if (out != null) out.close(); } catch (IOException ignored) { }
                    }
                    if (!ok) dest.delete();
                    final Bitmap bm = ok ? Thumbs.decode(dest, 400, 600) : null;
                    final boolean fin = ok && bm != null;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (destroyed) return;
                            if (!fin) {
                                dest.delete();
                                Toast.makeText(ChatActivity.this, R.string.paste_failed, Toast.LENGTH_LONG).show();
                                return;
                            }
                            showPastePreview(dest, bm);
                        }
                    });
                }
            });
        } catch (RuntimeException e) {
            Toast.makeText(this, R.string.paste_failed, Toast.LENGTH_LONG).show();
        }
    }

    private void showPastePreview(final File f, Bitmap bm) {
        int pad = UiKit.dp(this, 12);
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bm);
        iv.setAdjustViewBounds(true);
        iv.setMaxHeight(UiKit.dp(this, 300));
        iv.setPadding(pad, pad, pad, pad);
        UiKit.AlertDlg d = new UiKit.Alert(this)
                .setTitle(R.string.paste_title)
                .setView(iv)
                .setPositiveButton(R.string.paste_send, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) {
                        sendImages(java.util.Collections.singletonList(Uri.fromFile(f)));
                    }
                })
                .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) { f.delete(); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface x) { f.delete(); }
                })
                .create();
        d.show();
        android.widget.Button b = d.getButton(DialogInterface.BUTTON_POSITIVE);
        if (b != null) b.requestFocus();
    }

    /** דיאלוג בחירת אייקון רגש: שורה לכל אייקון (ציור ושם); בחירה מכניסה את הקוד בסמן. */
    private void showEmoticons() {
        if (style == 2) { showKpSmileys(); return; }
        final String[] names = Emoticons.NAMES;
        final int sz = UiKit.dp(this, 34);
        android.widget.ArrayAdapter<String> ad = new android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, names) {
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                TextView tv = (TextView) super.getView(pos, convert, parent);
                tv.setTextSize(18);
                tv.setCompoundDrawables(null, null, Emoticons.icon(ChatActivity.this, pos, sz), null);
                tv.setCompoundDrawablePadding(UiKit.dp(ChatActivity.this, 12));
                return tv;
            }
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.chat_menu_emoticon)
                .setAdapter(ad, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) { insertEmoticon(Emoticons.CODES[which]); }
                })
                .show();
    }

    private void insertEmoticon(String code) {
        Editable e = input.getText();
        int a = Math.max(0, input.getSelectionStart());
        int b = Math.max(0, input.getSelectionEnd());
        e.replace(Math.min(a, b), Math.max(a, b), code);
        input.setSelection(Math.min(a, b) + code.length());
        input.requestFocus();
    }

    private void chooseStyle() {
        final String[] names = {getString(R.string.style_wa), getString(R.string.style_gc), getString(R.string.style_kp)};
        new AlertDialog.Builder(this)
                .setTitle(R.string.chat_menu_style)
                .setSingleChoiceItems(names, Prefs.chatStyle(this), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        int old = Prefs.chatStyle(ChatActivity.this);
                        Prefs.setChatStyle(ChatActivity.this, which);
                        d.dismiss();
                        if (which == old) return;
                        // לסגנון הפשוט (ומהסגנון הפשוט) עוברים בבנייה מחדש של המסך: שדה הכתיבה משנה מקום ב-layout
                        if (which == 2 || old == 2) recreate();
                        else applyStyle();
                    }
                })
                .show();
    }

    private static final int REQ_CAMERA = 4003;

    /** צירוף: במכשיר מגע עם מצלמה אפשר לבחור בין קובץ למצלמה; אחרת בורר הקבצים. */
    private void onAttach() {
        if (group != null) { Toast.makeText(this, R.string.group_text_only, Toast.LENGTH_SHORT).show(); return; }
        boolean cam = getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
                && getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA);
        if (!cam) { FilePicker.pick(this); return; }
        new UiKit.ListDialog(this)
                .setItems(new String[]{"קובץ", "מצלמה"}, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) FilePicker.pick(ChatActivity.this); else takePhoto();
                    }
                }).show();
    }

    private void takePhoto() {
        try {
            File f = CamProvider.file(this);
            if (f.exists()) f.delete();
            Intent i = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, CamProvider.uri(this));
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (android.os.Build.VERSION.SDK_INT < 21) {
                // בגרסאות ישנות ההרשאה לא עוברת עם ה-Intent: מעניקים לכל אפליקציית מצלמה
                for (android.content.pm.ResolveInfo ri : getPackageManager().queryIntentActivities(i, 0))
                    grantUriPermission(ri.activityInfo.packageName, CamProvider.uri(this), Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            startActivityForResult(i, REQ_CAMERA);
        } catch (RuntimeException e) {
            Toast.makeText(this, "לא נמצאה אפליקציית מצלמה", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CAMERA) {
            File shot = CamProvider.file(this);
            if (res == RESULT_OK && shot.isFile() && shot.length() > 0) {
                // עותק בשם ייחודי, כדי שהצילום הבא לא ידרוס את זה שעדיין נשלח
                File copy = new File(CamProvider.dir(this), "IMG_" + System.currentTimeMillis() + ".jpg");
                if (shot.renameTo(copy)) {
                    ArrayList<Uri> one = new ArrayList<Uri>();
                    one.add(Uri.fromFile(copy));
                    sendImages(one);
                }
            }
            return;
        }
        if (res != RESULT_OK || data == null) return;
        ArrayList<Uri> files = FilePicker.result(req, data);
        if (!files.isEmpty()) sendImages(files);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (recorder.isRecording()) {
            // בזמן הקלטה: אישור = השהה/המשך (או הכפתור הממוקד), תפריט/מקש רך שמאלי = שלח, חזרה/מקש רך ימני = בטל
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0;
            if (code == KeyEvent.KEYCODE_BACK || Keys.isBackAlt(code)) {
                if (down) cancelRecording();
                return true;
            }
            if (Keys.isMenu(code)) {
                if (down) stopRecordingAndSend();
                return true;
            }
            if (Keys.isSelect(code)) {
                View f = getCurrentFocus();
                if (f == recPauseBtn || f == recSendBtn || f == recCancelBtn) return super.dispatchKeyEvent(e); // לחיצה על הכפתור הממוקד
                if (down) togglePause();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                return super.dispatchKeyEvent(e); // מעבר בין שלושת הכפתורים
            }
            return true;
        }
        // דפדוף אחורה במקשים: שמאלה מהרשימה מעביר את הפוקוס לכפתור "חזרה לסוף", ואישור עליו חוזר להודעה האחרונה
        if (code == KeyEvent.KEYCODE_DPAD_LEFT && jumpBtn != null && jumpBtn.getVisibility() == View.VISIBLE && list.hasFocus()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) jumpBtn.requestFocus();
            return true;
        }
        if ((picSending || rxActive) && Keys.isBackAlt(code)) { // מקש רך ימני בזמן שליחה/קבלה = ביטול
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) cancelTransfer();
            return true;
        }
        // מחיקה (backspace) ליד קוד אייקון: מוחקת את הקוד כולו
        if (code == KeyEvent.KEYCODE_DEL && input != null && input.hasFocus() && input.getSelectionStart() == input.getSelectionEnd()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && Emoticons.deleteEndingAt(input.getText(), input.getSelectionStart())) return true;
        }
        // בשדה הקלט עם טקסט: אישור/Enter שולח (במקלדת מקשים תמיד אפשר לשלוח)
        if (Keys.isSelect(code) && input != null && input.hasFocus() && input.getText().toString().trim().length() > 0) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) send();
            return true;
        }
        // בשדה הקלט # הוא תו רגיל; התפריט נשאר זמין במקשי MENU והמקש הרך השמאלי
        boolean typingPound = code == KeyEvent.KEYCODE_POUND && input != null && input.hasFocus();
        if (Keys.isMenu(code) && !typingPound) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) showMenu();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        // במקלדת T9 אין מקש מחיקה: חזרה/CLEAR בשדה עם טקסט מוחקת תו אחרון, ורק בשדה ריק יוצאים
        if ((code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_CLEAR) && input != null && input.hasFocus() && input.getText().length() > 0) {
            int len = input.getText().length();
            if (!Emoticons.deleteEndingAt(input.getText(), len)) input.getText().delete(len - 1, len);
            return true;
        }
        if (Keys.isBackAlt(code)) { finish(); return true; }
        return super.onKeyDown(code, e);
    }

    // ------------------------------------------------------------ בניית שורות הודעה

    /** חלון עם טקסט ההודעה שאפשר לסמן ממנו חלק (לחיצה ארוכה), או להעתיק הכל. */
    /** לחיצה ארוכה על הודעה: סימון והעתקה (טקסט) ומחיקת ההודעה הבודדת (רק אצלנו). */
    private void showMessageMenu(final ChatStore.Msg m) {
        final boolean isText = ChatStore.T_TEXT.equals(m.kind);
        String[] items = isText
                ? new String[]{getString(R.string.msg_select_copy), getString(R.string.msg_delete)}
                : new String[]{getString(R.string.msg_delete)};
        new UiKit.ListDialog(this)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (isText && which == 0) showSelectable(m); else confirmDeleteMessage(m);
                    }
                })
                .show();
    }

    private void confirmDeleteMessage(final ChatStore.Msg m) {
        UiKit.AlertDlg d = new UiKit.Alert(this)
                .setMessage(R.string.msg_delete_confirm)
                .setPositiveButton(R.string.chat_delete_btn, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface x, int w) {
                        stopPlay();
                        ChatStore.deleteMessage(getApplicationContext(), address, m);
                        reload();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        d.show();
        android.widget.Button neg = d.getButton(DialogInterface.BUTTON_NEGATIVE);
        if (neg != null) neg.requestFocus();
    }

    private void showSelectable(final ChatStore.Msg m) {
        TextView t = new TextView(this);
        t.setText(bodyOf(m));
        t.setTextSize(18);
        t.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 14), UiKit.dp(this, 18), UiKit.dp(this, 6));
        if (android.os.Build.VERSION.SDK_INT >= 11) t.setTextIsSelectable(true);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(t);
        new UiKit.Alert(this)
                .setView(sv)
                .setPositiveButton("העתק הכל", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { copyMsg(m); }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** העתקת טקסט ההודעה ללוח (לחיצה או לחיצה ארוכה על הודעת טקסט). */
    private void copyMsg(ChatStore.Msg m) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("msg", bodyOf(m)));
            android.widget.Toast.makeText(this, "ההודעה הועתקה", android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) { }
    }

    private TextView text(String s, int color, float sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sp);
        return t;
    }

    /** תוכן ההודעה: טקסט, קובץ, או נגן קול (כפתור, גל קול ומשך). */
    private View content(ChatStore.Msg m) {
        if (m.isVoice()) {
            boolean playing = m.text.equals(playingFile);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            IconView play = new IconView(this);
            play.setFocusable(false);
            play.setIcon(playing ? IconView.STOP : IconView.PLAY);
            play.setBackgroundDrawable(UiKit.oval(cAccent));
            row.addView(play, new LinearLayout.LayoutParams(UiKit.dp(this, 36), UiKit.dp(this, 36)));
            UiKit.WaveView wave = new UiKit.WaveView(this, m.text.hashCode(), cAccent, (cSub & 0x00FFFFFF) | 0x88000000);
            // במסך צר (240dp) הגל הקבוע דחף את משך ההקלטה החוצה; מצמצמים אותו לפי הרוחב הפנוי
            int waveW = Math.max(UiKit.dp(this, 36), Math.min(UiKit.dp(this, 120), getResources().getDisplayMetrics().widthPixels - UiKit.dp(this, 200)));
            LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(0, UiKit.dp(this, 30), 1f);
            wl.leftMargin = UiKit.dp(this, 6); wl.rightMargin = UiKit.dp(this, 6);
            row.addView(wave, wl);
            if (playing) playingWave = wave;
            row.addView(text(mmss(Storage.voiceSeconds(m.text)), cSub, 12));
            // רוחב כולל מפורש שלא חורג מהמסך (הגל ממלא את השאר), כדי שהבועה לא תיחתך במסך צר
            int rowW = Math.min(UiKit.dp(this, 36 + 12 + 120 + 36), getResources().getDisplayMetrics().widthPixels - UiKit.dp(this, 100));
            row.setLayoutParams(new LinearLayout.LayoutParams(rowW, ViewGroup.LayoutParams.WRAP_CONTENT));
            return row;
        }
        if (m.isPic()) return picView(m);
        String body = bodyOf(m);
        TextView t = text(ChatStore.T_FILE.equals(m.kind) ? "[קובץ] " + body : body, cText, 16);
        if (ChatStore.T_TEXT.equals(m.kind)) t.setText(Emoticons.render(this, body, t.getTextSize()));
        if (isSystem(m)) { t.setTextColor(cSub); t.setTypeface(null, android.graphics.Typeface.ITALIC); }
        // הודעה בלי אותיות (רק אימוג'י/סימנים) נחשבת LTR ונדבקת שמאלה: מכריחים כיוון RTL כמו שאר הממשק
        if (android.os.Build.VERSION.SDK_INT >= 17 && !hasLetter(body)) t.setTextDirection(View.TEXT_DIRECTION_RTL);
        // רוחב מפורש לפי הטקסט: במכשירים ישנים wrap_content בתוך בועה היה מצמצם את הטקסט למילה אחת
        int maxW = Math.min(UiKit.dp(this, 270), getResources().getDisplayMetrics().widthPixels - UiKit.dp(this, 90));
        int want = (int) Math.ceil(android.text.Layout.getDesiredWidth(t.getText(), t.getPaint())) + UiKit.dp(this, 4);
        t.setLayoutParams(new LinearLayout.LayoutParams(Math.min(want, maxW), ViewGroup.LayoutParams.WRAP_CONTENT));
        return t;
    }

    /** שם הכותב של הודעה נכנסת בקבוצה ("" = הודעת מערכת); null מחוץ לקבוצה ובהודעות שלי. */
    private String authorOf(ChatStore.Msg m) {
        if (group == null || m == null || m.out || !ChatStore.T_TEXT.equals(m.kind)) return null;
        return Groups.author(m.text);
    }

    private boolean isSystem(ChatStore.Msg m) {
        String a = authorOf(m);
        return a != null && a.length() == 0;
    }

    /** טקסט ההודעה בלי שם הכותב (בקבוצה). */
    private String bodyOf(ChatStore.Msg m) {
        return group != null && !m.out && ChatStore.T_TEXT.equals(m.kind) ? Groups.body(m.text) : m.text;
    }

    private static boolean hasLetter(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) return true;
        return false;
    }

    private int picHeight(Bitmap b) {
        int w = UiKit.dp(this, 220);
        if (b == null || b.getWidth() == 0) return UiKit.dp(this, 150);
        int h = (int) ((long) w * b.getHeight() / b.getWidth());
        return Math.max(UiKit.dp(this, 90), Math.min(UiKit.dp(this, 300), h));
    }

    /** תמונה ממוזערת בבועה: מהמטמון מיד, אחרת פענוח ברקע. */
    private View picView(ChatStore.Msg m) {
        final File f = new File(Storage.imagesDir(this), new File(m.text).getName());
        final ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackgroundDrawable(UiKit.rect(this, 0x22888888, 10));
        iv.setTag(f.getPath());
        Bitmap b = Thumbs.cached(f);
        iv.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(this, 220), picHeight(b)));
        if (b != null) {
            iv.setImageBitmap(b);
        } else {
            Thumbs.load(f, new Thumbs.Callback() {
                @Override public void onThumb(Bitmap bm) {
                    if (bm == null || !f.getPath().equals(iv.getTag())) return;
                    iv.setImageBitmap(bm);
                    iv.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(ChatActivity.this, 220), picHeight(bm)));
                }
            });
        }
        return iv;
    }

    /** שעה, ולהודעה יוצאת גם סימני ✓ אפור (נשלחה/נמסרה), ✓✓ ירוק מודגש (נקראה). */
    private CharSequence timeWithTicks(ChatStore.Msg m, boolean withTime) {
        String t = withTime ? fmt.format(new Date(m.time)) : "";
        if (!m.out) return t;
        SpannableStringBuilder sb = new SpannableStringBuilder(withTime ? t + "  " : t);
        int start = sb.length();
        boolean read = ChatStore.S_READ.equals(m.status);
        // עד שנקרא: ✓ אפור בודד (גם "נמסרה"); אחרי קריאה: ✓✓ ירוק מודגש וגדול
        sb.append(read ? "✓✓" : "✓");
        int green = ThemeUtil.isDark(this) ? 0xFF5BE08A : 0xFF0A7A32;
        sb.setSpan(new ForegroundColorSpan(read ? green : cSub), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (read) {
            sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.RelativeSizeSpan(1.25f), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    private View selView;
    private IconView menuBtn;

    /** מסמן/מבטל סימון שורה נבחרת בלי לבנות את הרשימה מחדש. */
    private void applySel(View row, boolean sel) {
        if (row == null || !(row.getTag() instanceof ChatStore.Msg)) return;
        ChatStore.Msg m = (ChatStore.Msg) row.getTag();
        if (style == 0) {
            View b = ((ViewGroup) row).getChildAt(0);
            int color = m.out ? cMine : cTheirs;
            b.setBackgroundDrawable(sel ? UiKit.rect(this, color, 14, cAccent, 3) : UiKit.rect(this, color, 14));
        } else {
            row.setBackgroundDrawable(sel ? UiKit.rect(this, 0x00000000, 12, cAccent, 3) : null);
        }
    }

    private View waRow(ChatStore.Msg m, boolean sel) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 3), UiKit.dp(this, 12), UiKit.dp(this, 3));
        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setPadding(UiKit.dp(this, 11), UiKit.dp(this, 7), UiKit.dp(this, 11), UiKit.dp(this, 5));
        int color = m.out ? cMine : cTheirs;
        bubble.setBackgroundDrawable(sel ? UiKit.rect(this, color, 14, cAccent, 3) : UiKit.rect(this, color, 14));
        String author = authorOf(m);
        if (author != null && author.length() > 0) { // בקבוצה: שם הכותב מעל ההודעה
            TextView an = text(Fmt.ltr(author), cAccent, 13);
            an.setTypeface(null, android.graphics.Typeface.BOLD);
            bubble.addView(an);
        }
        bubble.addView(content(m));
        TextView time = text("", cSub, 11);
        time.setText(timeWithTicks(m, true));
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.gravity = Gravity.END;
        tl.topMargin = UiKit.dp(this, 2);
        bubble.addView(time, tl);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.gravity = m.out ? Gravity.START : Gravity.END;
        row.addView(bubble, bl);
        row.setTag(m);
        return row;
    }

    /** שורת הודעה בסגנון "טקסט פשוט": "אני: טקסט" בכתב גדול, בלי בועה, עם קו דק מתחתיה. */
    private View kpRow(ChatStore.Msg m, boolean sel) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        String author = authorOf(m);
        String who = isSystem(m) ? "" : (m.out ? getString(R.string.chat_me) : Fmt.ltr(author != null ? author : deviceName)) + ": ";
        SpannableStringBuilder sb = new SpannableStringBuilder(who);
        if (who.length() > 0) sb.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), 0, who.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        String body;
        boolean underline = false;
        if (m.isVoice()) {
            body = getString(R.string.kp_voice, mmss(Storage.voiceSeconds(m.text))) + " - "
                    + getString(m.text.equals(playingFile) ? R.string.kp_voice_stop : R.string.kp_voice_play);
            underline = true;
        } else if (m.isPic()) {
            body = getString(R.string.kp_pic);
            underline = true;
        } else if (ChatStore.T_FILE.equals(m.kind)) {
            body = getString(R.string.kp_file, m.text);
        } else {
            body = bodyOf(m);
        }
        int bs = sb.length();
        sb.append(body);
        if (underline) sb.setSpan(new UnderlineSpan(), bs, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (m.out) { // סימון קטן: ✓ אפור (נשלחה/נמסרה), ✓✓ ירוק (נקראה)
            boolean read = ChatStore.S_READ.equals(m.status);
            int ts = sb.length();
            sb.append(read ? "  ✓✓" : "  ✓");
            sb.setSpan(new ForegroundColorSpan(read ? 0xFF8CE9A8 : cSub), ts, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(0.65f), ts, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        TextView t = new TextView(this);
        t.setText(sb);
        t.setTextColor(cText);
        t.setTextSize(22);
        t.setGravity(Gravity.START);
        t.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 12), UiKit.dp(this, 14), UiKit.dp(this, 12));
        if (android.os.Build.VERSION.SDK_INT >= 17) t.setTextDirection(View.TEXT_DIRECTION_RTL);
        row.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View line = new View(this);
        line.setBackgroundColor(0xFFA9A9A9);
        row.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        if (sel) row.setBackgroundDrawable(UiKit.rect(this, 0x00000000, 4, cAccent, 3));
        row.setTag(m);
        return row;
    }

    private View gcRow(ChatStore.Msg m, ChatStore.Msg prev, boolean sel) {
        String author = authorOf(m);
        boolean grouped = prev != null && prev.out == m.out && (m.time - prev.time) < 6 * 60 * 1000
                && (author == null || author.equals(authorOf(prev))) && !isSystem(m);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(UiKit.dp(this, 14), UiKit.dp(this, grouped ? 1 : 10), UiKit.dp(this, 14), UiKit.dp(this, 1));
        String who = m.out ? getString(R.string.chat_me) : author != null && author.length() > 0 ? author : deviceName;
        TextView av = new TextView(this);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(UiKit.dp(this, 36), UiKit.dp(this, 36));
        al.rightMargin = UiKit.dp(this, 10);
        row.addView(av, al);
        if (grouped) av.setVisibility(View.INVISIBLE);
        UiKit.avatar(av, who, 36);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        if (!grouped) {
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            TextView n = text(m.out ? who : Fmt.ltr(who), cText, 14);
            n.setTypeface(null, android.graphics.Typeface.BOLD);
            head.addView(n);
            TextView tm = text("", cSub, 12);
            tm.setText(new SpannableStringBuilder("   ").append(timeWithTicks(m, true)));
            head.addView(tm);
            col.addView(head);
        }
        View c = content(m);
        if (m.isVoice()) {
            // בגוגל צ'אט הקול בתוך "גלולה"
            LinearLayout pill = new LinearLayout(this);
            pill.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 12), UiKit.dp(this, 6));
            pill.setBackgroundDrawable(UiKit.rect(this, m.out ? cMine : cTheirs, 22));
            pill.addView(c);
            LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pl.topMargin = UiKit.dp(this, 3);
            col.addView(pill, pl);
        } else {
            col.addView(c);
        }
        if (m.out && grouped) { // בלי כותרת: סימני הסטטוס בשורה קטנה מתחת להודעה
            TextView st = text("", cSub, 11);
            st.setText(timeWithTicks(m, false));
            col.addView(st);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (sel) row.setBackgroundDrawable(UiKit.rect(this, 0x00000000, 12, cAccent, 3));
        row.setTag(m);
        return row;
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return msgs.size(); }
        @Override public Object getItem(int i) { return msgs.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int pos, View convert, ViewGroup parent) {
            ChatStore.Msg m = msgs.get(pos);
            boolean sel = (list.hasFocus() && list.getSelectedItemPosition() == pos) || pos == highlightPos;
            return style == 0 ? waRow(m, sel) : style == 1 ? gcRow(m, pos > 0 ? msgs.get(pos - 1) : null, sel) : kpRow(m, sel);
        }
    }
}
