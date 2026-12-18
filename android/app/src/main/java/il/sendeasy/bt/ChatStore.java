package il.sendeasy.bt;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

/**
 * היסטוריית צ'אט בקבצים (לא ב-SharedPreferences): קובץ אחד לכל מכשיר, שורה לכל הודעה.
 * פורמט שורה: זמן|כיוון|סוג|תוכן. סוג: t טקסט, v קול, f קובץ, p תמונה.
 * כיוון: i או o, ואופציונלית עם מזהה וסטטוס: "o:msgIdHex:סטטוס" (שורות ישנות בלי זה ממשיכות להיקרא).
 * סטטוס יוצא: s נשלחה, d נמסרה, r נקראה. סטטוס נכנס: u לא נקראה, n נקראה (READ עוד לא נשלח), r נקראה ו-READ נשלח.
 * קול/תמונה: שם הקובץ בתיקיית voice / images. קובץ: שם הקובץ שהתקבל או נשלח.
 */
final class ChatStore {
    private ChatStore() {}

    static final String T_TEXT = "t", T_VOICE = "v", T_FILE = "f", T_PIC = "p";
    static final String S_SENT = "s", S_DELIVERED = "d", S_READ = "r", S_UNREAD = "u", S_READ_PENDING = "n";

    static final class Msg {
        final long time;
        final boolean out;
        final String kind;
        final String text;
        final long msgId;
        final String status;
        Msg(long time, boolean out, String kind, String text) { this(time, out, kind, text, 0, out ? S_DELIVERED : S_READ); }
        Msg(long time, boolean out, String kind, String text, long msgId, String status) {
            this.time = time; this.out = out; this.kind = kind; this.text = text; this.msgId = msgId; this.status = status;
        }
        Msg withStatus(String st) { return new Msg(time, out, kind, text, msgId, st); }
        boolean isVoice() { return T_VOICE.equals(kind); }
        boolean isPic() { return T_PIC.equals(kind); }
    }

    private static final int MAX_KEEP = 500;

    private static String base(String address) {
        return address.replace(":", "").toLowerCase();
    }

    private static File dir(Context c) {
        File dir = new File(c.getFilesDir(), "chat");
        dir.mkdirs();
        return dir;
    }

    /** קובץ של שיחה מספר n עם המכשיר (1 = הקובץ המקורי, בלי סיומת מספר). */
    private static File threadFile(Context c, String address, int n) {
        return new File(dir(c), base(address) + (n <= 1 ? "" : "." + n) + ".log");
    }

    /** קובץ השיחה הפעילה: אליה נכנסות הודעות חדשות ואותה הצ'אט מציג. */
    private static File file(Context c, String address) {
        return threadFile(c, address, activeThread(c, address));
    }

    private static android.content.SharedPreferences threadPrefs(Context c) {
        return c.getSharedPreferences("chat_threads", Context.MODE_PRIVATE);
    }

    static int activeThread(Context c, String address) {
        return threadPrefs(c).getInt(base(address), 1);
    }

    static void setActiveThread(Context c, String address, int n) {
        threadPrefs(c).edit().putInt(base(address), n).commit();
    }

    /** מספרי כל השיחות הקיימות עם המכשיר (כולל הפעילה גם אם עוד ריקה), מהחדשה לישנה. */
    static synchronized List<Integer> threads(Context c, String address) {
        List<Integer> out = new ArrayList<Integer>();
        String b = base(address);
        File[] fs = dir(c).listFiles();
        if (fs != null) for (File f : fs) {
            String nm = f.getName();
            if (!nm.startsWith(b) || !nm.endsWith(".log")) continue;
            String mid = nm.substring(b.length(), nm.length() - 4);
            if (mid.length() == 0) out.add(1);
            else if (mid.startsWith(".")) {
                try { out.add(Integer.parseInt(mid.substring(1))); } catch (NumberFormatException ignored) { }
            }
        }
        int act = activeThread(c, address);
        if (!out.contains(act)) out.add(act);
        java.util.Collections.sort(out, java.util.Collections.reverseOrder());
        return out;
    }

    /** הודעות של שיחה מסוימת (לתצוגה ברשימת השיחות). */
    static List<Msg> loadThread(Context c, String address, int n) {
        return loadFile(threadFile(c, address, n));
    }

    /**
     * פותח שיחה חדשה עם המכשיר והופך אותה לפעילה. אם הפעילה עדיין ריקה, נשארים בה (לא יוצרים ריקות).
     * מחזיר true אם נוצרה שיחה חדשה.
     */
    static synchronized boolean newThread(Context c, String address) {
        int act = activeThread(c, address);
        if (!file(c, address).exists() || file(c, address).length() == 0) return false;
        int max = act;
        for (int n : threads(c, address)) if (n > max) max = n;
        setActiveThread(c, address, max + 1);
        Events.post(Events.CHAT, address);
        return true;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\r", "").replace("\n", "\\n");
    }

    private static String unesc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                sb.append(n == 'n' ? '\n' : n);
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String line(Msg m) {
        return m.time + "|" + (m.out ? "o" : "i") + ":" + Long.toHexString(m.msgId) + ":" + m.status + "|" + m.kind + "|" + esc(m.text) + "\n";
    }

    static void append(Context c, String address, boolean out, String text, long time) {
        add(c, address, new Msg(time, out, T_TEXT, text));
    }

    /** מחליף את הקובץ כולו (קורא את הכל, משנה לפי mode, וכותב רק אם משהו השתנה). מחזיר את מספר ההודעות ששונו. */
    private static final int M_OUT_READ = 1, M_IN_PENDING = 2, M_IN_SENT = 3, M_OUT_DELIVERED = 4, M_REMOVE = 5, M_SET_ID = 6,
            M_OUT_DELIVERED_ID = 7;
    /** READ שהגיע לפני ששמרנו את ההודעה היוצאת (מרוץ קצר): ייושם ב-add. */
    private static final java.util.LinkedHashSet<Long> EARLY = new java.util.LinkedHashSet<Long>();

    private static synchronized int rewrite(Context c, String address, int mode, long id) {
        return rewrite(c, address, mode, id, null);
    }

    private static synchronized int rewrite(Context c, String address, int mode, long id, String key) {
        List<Msg> all = load(c, address);
        int changed = 0;
        for (int i = 0; i < all.size(); i++) {
            Msg m = all.get(i);
            if (mode == M_OUT_READ && m.out && id != 0 && m.msgId == id && !S_READ.equals(m.status)) {
                all.set(i, m.withStatus(S_READ)); changed++;
            } else if (mode == M_IN_PENDING && !m.out && S_UNREAD.equals(m.status)) {
                all.set(i, m.withStatus(m.msgId != 0 ? S_READ_PENDING : S_READ)); changed++;
            } else if (mode == M_OUT_DELIVERED && m.out && key != null && key.equals(m.text) && S_SENT.equals(m.status)) {
                all.set(i, m.withStatus(S_DELIVERED)); changed++;
            } else if (mode == M_REMOVE && m.out && key != null && key.equals(m.text) && S_SENT.equals(m.status)) {
                all.remove(i--); changed++;
            } else if (mode == M_SET_ID && m.out && key != null && key.equals(m.text) && m.msgId == 0) {
                all.set(i, new Msg(m.time, true, m.kind, m.text, id, EARLY.remove(id) ? S_READ : m.status)); changed++;
            } else if (mode == M_OUT_DELIVERED_ID && m.out && id != 0 && m.msgId == id && S_SENT.equals(m.status)) {
                all.set(i, m.withStatus(S_DELIVERED)); changed++;
            } else if (mode == M_IN_SENT && !m.out && id != 0 && m.msgId == id && S_READ_PENDING.equals(m.status)) {
                all.set(i, m.withStatus(S_READ)); changed++;
            }
        }
        if (changed == 0) return 0;
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(file(c, address), false), "UTF-8");
            try { for (Msg m : all) w.write(line(m)); } finally { w.close(); }
        } catch (IOException ignored) { }
        return changed;
    }

    /** הודעה יוצאת עם msgId זה נקראה אצל הצד השני (קיבלנו READ). true אם משהו השתנה. */
    static boolean markRead(Context c, String address, long msgId) {
        synchronized (ChatStore.class) {
            boolean ok = rewrite(c, address, M_OUT_READ, msgId) > 0;
            if (!ok && msgId != 0) {
                EARLY.add(msgId);
                if (EARLY.size() > 64) EARLY.remove(EARLY.iterator().next());
            }
            return ok;
        }
    }

    /** תמונה יוצאת (לפי שם הקובץ) נמסרה: ✓ הופך ל-✓✓. */
    static void markDelivered(Context c, String address, String fileName) {
        rewrite(c, address, M_OUT_DELIVERED, 0, fileName);
    }

    /** הודעה יוצאת (לפי msgId) נמסרה לכל הנמענים (קבוצות): ✓ הופך ל-✓✓. */
    static boolean markOutDelivered(Context c, String address, long msgId) {
        return rewrite(c, address, M_OUT_DELIVERED_ID, msgId) > 0;
    }

    /** מצמיד לתמונה/הקלטה יוצאת את מזהה ההעברה, כדי שאישור קריאה (READ) יסמן אותה כנקראה. */
    static synchronized void setMsgId(Context c, String address, String fileName, long msgId) {
        if (msgId != 0) rewrite(c, address, M_SET_ID, msgId, fileName);
    }

    /** מסיר תמונה יוצאת שהשליחה שלה נכשלה או בוטלה. */
    static void removeOut(Context c, String address, String fileName) {
        rewrite(c, address, M_REMOVE, 0, fileName);
    }

    /** המשתמש ראה את ההודעות הנכנסות: הכל נקרא. הודעות עם msgId נשארות "ממתינות ל-READ" עד markReadSent. */
    static boolean markInboundSeen(Context c, String address) {
        return rewrite(c, address, M_IN_PENDING, 0) > 0;
    }

    /** מזהי הודעות נכנסות שנקראו אך עוד לא נשלח עליהן READ. */
    static synchronized List<Long> pendingReadIds(Context c, String address) {
        List<Long> ids = new ArrayList<Long>();
        for (Msg m : load(c, address)) {
            if (!m.out && m.msgId != 0 && S_READ_PENDING.equals(m.status)) ids.add(m.msgId);
        }
        return ids;
    }

    /** נשלח READ על ההודעה הנכנסת: לא נשלח שוב. */
    static void markReadSent(Context c, String address, long msgId) {
        rewrite(c, address, M_IN_SENT, msgId);
    }

    /** כתובות המכשירים שיש בשיחה הפעילה שלהם הודעות שלא נקראו, ומספר ההודעות אצל כל אחד. */
    static synchronized java.util.LinkedHashMap<String, Integer> unreadAll(Context c) {
        java.util.LinkedHashMap<String, Integer> out = new java.util.LinkedHashMap<String, Integer>();
        File[] fs = dir(c).listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String nm = f.getName();
            if (!nm.endsWith(".log")) continue;
            String b = nm.substring(0, nm.length() - 4);
            int n = 1;
            int dot = b.indexOf('.');
            if (dot >= 0) {
                try { n = Integer.parseInt(b.substring(dot + 1)); } catch (NumberFormatException e) { continue; }
                b = b.substring(0, dot);
            }
            boolean group = b.length() == 19 && b.startsWith("grp"); // שיחת קבוצה: "grp" + 16 תווים
            if ((b.length() != 12 && !group) || n != threadPrefs(c).getInt(b, 1)) continue; // רק השיחה הפעילה
            int cnt = 0;
            for (Msg m : loadFile(f)) if (!m.out && S_UNREAD.equals(m.status)) cnt++;
            if (cnt == 0) continue;
            if (group) { out.put(Groups.PREFIX + b.substring(3), cnt); continue; }
            StringBuilder addr = new StringBuilder();
            for (int i = 0; i < 12; i += 2) { if (i > 0) addr.append(':'); addr.append(b.substring(i, i + 2).toUpperCase()); }
            out.put(addr.toString(), cnt);
        }
        return out;
    }

    /** מספר ההודעות הנכנסות שלא נקראו. */
    static synchronized int unread(Context c, String address) {
        int n = 0;
        for (Msg m : load(c, address)) if (!m.out && S_UNREAD.equals(m.status)) n++;
        return n;
    }

    static synchronized void add(Context c, String address, Msg m) {
        if (m.out && m.msgId != 0 && EARLY.remove(m.msgId)) m = m.withStatus(S_READ);
        File f = file(c, address);
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
            try { w.write(line(m)); } finally { w.close(); }
        } catch (IOException ignored) {
            return;
        }
        if (f.length() > 200 * 1024) {
            List<Msg> all = load(c, address);
            int from = Math.max(0, all.size() - MAX_KEEP);
            try {
                Writer w = new OutputStreamWriter(new FileOutputStream(f, false), "UTF-8");
                try { for (int i = from; i < all.size(); i++) w.write(line(all.get(i))); } finally { w.close(); }
            } catch (IOException ignored) { }
        }
    }

    /** מוחק את השיחה הפעילה: את קובץ ההיסטוריה ואת ההקלטות והתמונות הפנימיות שהוזכרו בה. קבצים בתיקיית ההורדות לא נוגעים. */
    static synchronized void delete(Context c, String address) {
        deleteFile(c, file(c, address), load(c, address));
        int act = activeThread(c, address);
        // עוברים לשיחה הקודמת הקיימת, אם יש
        int next = 1;
        for (int n : threads(c, address)) if (n != act && threadFile(c, address, n).exists()) { next = n; break; }
        setActiveThread(c, address, next);
        Events.post(Events.CHAT, address);
    }

    /** מוחק הודעה אחת מהשיחה הפעילה (רק אצלנו), ואת ההקלטה או התמונה הפנימית שלה. true אם נמחקה. */
    static synchronized boolean deleteMessage(Context c, String address, Msg target) {
        List<Msg> all = load(c, address);
        boolean found = false;
        for (int i = 0; i < all.size(); i++) {
            Msg m = all.get(i);
            if (m.time == target.time && m.out == target.out && m.kind.equals(target.kind) && m.text.equals(target.text)) {
                all.remove(i);
                found = true;
                break;
            }
        }
        if (!found) return false;
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(file(c, address), false), "UTF-8");
            try { for (Msg m : all) w.write(line(m)); } finally { w.close(); }
        } catch (IOException e) {
            return false;
        }
        String n = new File(target.text).getName();
        if (n.length() > 0) {
            if (target.isVoice()) new File(Storage.voiceDir(c), n).delete();
            else if (target.isPic()) new File(Storage.imagesDir(c), n).delete();
        }
        Events.post(Events.CHAT, address);
        return true;
    }

    /**
     * נפתחה שיחה חדשה אצלנו אבל המכשיר השני לא היה נגיש ולא קיבל את ההודעה "שיחה חדשה".
     * הדגל נשמר עד לחיבור המוצלח הבא, ואז נשלח לפני כל הודעה, כדי שההודעות לא ייכנסו אצלו לשיחה הקודמת.
     */
    static void setPendingAnnounce(Context c, String address, boolean pending) {
        threadPrefs(c).edit().putBoolean("pa_" + base(address), pending).commit();
    }

    static boolean pendingAnnounce(Context c, String address) {
        return threadPrefs(c).getBoolean("pa_" + base(address), false);
    }

    /** מוחק את כל השיחות עם המכשיר. */
    static synchronized void deleteAll(Context c, String address) {
        for (int n : threads(c, address)) deleteFile(c, threadFile(c, address, n), loadThread(c, address, n));
        setActiveThread(c, address, 1);
        Events.post(Events.CHAT, address);
    }

    private static void deleteFile(Context c, File f, List<Msg> msgs) {
        for (Msg m : msgs) {
            String n = new File(m.text).getName();
            if (n.length() == 0) continue;
            if (m.isVoice()) new File(Storage.voiceDir(c), n).delete();
            else if (m.isPic()) new File(Storage.imagesDir(c), n).delete();
        }
        f.delete();
    }

    /** דיאלוג אישור למחיקת שיחה. פוקוס התחלתי על "ביטול". */
    static void confirmDelete(android.app.Activity a, final String address, String name, final Runnable after) {
        final Context app = a.getApplicationContext();
        UiKit.AlertDlg d = new UiKit.Alert(a)
                .setMessage(a.getString(R.string.chat_delete_confirm, Fmt.ltr(name)))
                .setPositiveButton(R.string.chat_delete_btn, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface x, int w) {
                        delete(app, address);
                        if (after != null) after.run();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        d.show();
        android.widget.Button neg = d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE);
        if (neg != null) neg.requestFocus();
    }

    static synchronized List<Msg> load(Context c, String address) {
        return loadFile(file(c, address));
    }

    private static synchronized List<Msg> loadFile(File f) {
        List<Msg> list = new ArrayList<Msg>();
        if (!f.exists()) return list;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            try {
                String ln;
                while ((ln = r.readLine()) != null) {
                    String[] p = ln.split("\\|", 4);
                    try {
                        if (p.length == 4 && (T_TEXT.equals(p[2]) || T_VOICE.equals(p[2]) || T_FILE.equals(p[2]) || T_PIC.equals(p[2]))) {
                            String[] d = p[1].split(":");
                            boolean out = "o".equals(d[0]);
                            long id = 0;
                            String st = out ? S_DELIVERED : S_READ;
                            if (d.length >= 3) {
                                id = new java.math.BigInteger(d[1], 16).longValue();
                                if (d[2].length() == 1) st = d[2];
                            }
                            list.add(new Msg(Long.parseLong(p[0]), out, p[2], unesc(p[3]), id, st));
                        } else if (p.length == 3) { // פורמט ישן: בלי סוג
                            list.add(new Msg(Long.parseLong(p[0]), "o".equals(p[1]), T_TEXT, unesc(p[2])));
                        }
                    } catch (NumberFormatException ignored) { }
                }
            } finally {
                r.close();
            }
        } catch (IOException ignored) { }
        return list;
    }
}