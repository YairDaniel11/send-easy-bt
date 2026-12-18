package il.sendeasy.bt;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * קבוצות צ'אט.
 * בלוטוס קלאסי מחבר שני מכשירים בכל פעם, ולכן הקבוצה בנויה סביב מי שפתח אותה ("המנהל"):
 * כל חבר שולח את ההודעות שלו למנהל, והמנהל מעביר אותן לשאר החברים. כך כל חבר צריך להיות בצימוד
 * ובטווח רק של המנהל. בשלב זה רק טקסט (ואייקוני רגש).
 * הודעה שלא נמסרה (המכשיר כבוי או רחוק) נשמרת בתור, ונשלחת שוב בהזדמנות הבאה.
 * מכשיר בלי תמיכה בקבוצות (גרסה ישנה, התוכנה למחשב) מקבל את הודעות הקבוצה כהודעות רגילות עם שם הקבוצה.
 * הפרוטוקול: מסגרת GROUP (0x14), ראה PROTOCOL.md.
 */
final class Groups {
    private Groups() {}

    /** מפתח השיחה של קבוצה (במקום כתובת מכשיר) ב-ChatStore ובצ'אט. */
    static final String PREFIX = "grp:";
    /** מפריד בין שם הכותב לגוף ההודעה, בהודעות נכנסות שנשמרות בשיחה. כותב ריק = הודעת מערכת. */
    static final char SEP = '\u001F';

    static final class Member {
        final String address; // ריק אצל חבר (הוא מכיר רק את השמות)
        final String name;
        Member(String address, String name) { this.address = address; this.name = name; }
    }

    static final class Group {
        String id = "";
        String name = "";
        /** כתובת המנהל; ריק = אני המנהל. */
        String owner = "";
        String ownerName = "";
        boolean closed;
        long created;
        final List<Member> members = new ArrayList<Member>();

        String key() { return PREFIX + id; }
        boolean mine() { return owner.length() == 0; }

        Member member(String address) {
            for (Member m : members) if (m.address.length() > 0 && m.address.equalsIgnoreCase(address)) return m;
            return null;
        }

        /** כל המשתתפים מלבדי, לתצוגה. */
        List<String> others() {
            List<String> out = new ArrayList<String>();
            if (!mine() && ownerName.length() > 0) out.add(ownerName);
            for (Member m : members) out.add(m.name);
            return out;
        }
    }

    static boolean isGroup(String key) { return key != null && key.startsWith(PREFIX); }

    static String idOf(String key) { return isGroup(key) ? key.substring(PREFIX.length()) : ""; }

    private static boolean validId(String id) { return id != null && id.matches("[0-9a-f]{16}"); }

    // ------------------------------------------------------------ שמירה

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("groups", Context.MODE_PRIVATE);
    }

    static synchronized List<Group> all(Context c) {
        List<Group> out = new ArrayList<Group>();
        for (Map.Entry<String, ?> e : prefs(c).getAll().entrySet()) {
            if (!e.getKey().startsWith("g_") || !(e.getValue() instanceof String)) continue;
            Group g = parse((String) e.getValue());
            if (g != null) out.add(g);
        }
        Collections.sort(out, new Comparator<Group>() {
            @Override public int compare(Group a, Group b) { return a.name.compareToIgnoreCase(b.name); }
        });
        return out;
    }

    static synchronized Group get(Context c, String idOrKey) {
        String id = isGroup(idOrKey) ? idOf(idOrKey) : idOrKey;
        String s = prefs(c).getString("g_" + id, null);
        return s == null ? null : parse(s);
    }

    static synchronized void save(Context c, Group g) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", g.id);
            o.put("name", g.name);
            o.put("owner", g.owner);
            o.put("ownerName", g.ownerName);
            o.put("closed", g.closed);
            o.put("created", g.created);
            JSONArray ms = new JSONArray();
            for (Member m : g.members) {
                JSONObject mo = new JSONObject();
                mo.put("a", m.address);
                mo.put("n", m.name);
                ms.put(mo);
            }
            o.put("members", ms);
            prefs(c).edit().putString("g_" + g.id, o.toString()).commit();
        } catch (JSONException ignored) { }
    }

    /** מוחק את הקבוצה מהמכשיר (בלי להודיע לאף אחד) ואת השיחה שלה. */
    static synchronized void forget(Context c, Group g) {
        prefs(c).edit().remove("g_" + g.id).commit();
        ChatStore.deleteAll(c, g.key());
    }

    private static Group parse(String s) {
        try {
            JSONObject o = new JSONObject(s);
            Group g = new Group();
            g.id = o.optString("id");
            if (!validId(g.id)) return null;
            g.name = o.optString("name");
            g.owner = o.optString("owner");
            g.ownerName = o.optString("ownerName");
            g.closed = o.optBoolean("closed");
            g.created = o.optLong("created");
            JSONArray ms = o.optJSONArray("members");
            if (ms != null) {
                for (int i = 0; i < ms.length(); i++) {
                    JSONObject mo = ms.optJSONObject(i);
                    if (mo != null) g.members.add(new Member(mo.optString("a"), mo.optString("n")));
                }
            }
            return g;
        } catch (JSONException e) {
            return null;
        }
    }

    private static final SecureRandom RND = new SecureRandom();

    private static String newHex() {
        long v;
        do { v = RND.nextLong(); } while (v == 0);
        String h = Long.toHexString(v);
        while (h.length() < 16) h = "0" + h;
        return h;
    }

    // ------------------------------------------------------------ פעולות המשתמש

    /** יוצר קבוצה שאני המנהל שלה, ושולח הזמנה לכל חבר. כתובות ושמות באותו סדר. */
    static Group create(Context c, String name, List<String> addresses, List<String> names) {
        Group g = new Group();
        g.id = newHex();
        g.name = name;
        g.created = System.currentTimeMillis();
        for (int i = 0; i < addresses.size(); i++) g.members.add(new Member(addresses.get(i), names.get(i)));
        save(c, g);
        systemLine(c, g, c.getString(R.string.group_created, name), false);
        for (Member m : g.members) queueDefinition(c, g, m);
        flushAsync(c);
        return g;
    }

    /** שולח הודעת טקסט לקבוצה (נקרא ברקע). שומר אותה בשיחה מיד; ✓✓ כשהגיעה לכל מי שצריך. מחזיר כמה נמענים עוד ממתינים. */
    static int send(Context c, Group g, String text) {
        String uid = newHex();
        long ref = Long.parseLong(uid.substring(1), 16) | 1L; // מזהה ההודעה בשיחה (לא אפס)
        String me = Connector.myName(c);
        ChatStore.add(c, g.key(), new ChatStore.Msg(System.currentTimeMillis(), true, ChatStore.T_TEXT, text, ref, ChatStore.S_SENT));
        Events.post(Events.CHAT, g.key());
        if (g.mine()) {
            for (Member m : g.members) queue(c, m.address, message(g, uid, me, true, text), fallback(g, me, text), g.key(), ref);
        } else {
            queue(c, g.owner, message(g, uid, me, false, text), "", g.key(), ref);
        }
        flushNow(c);
        return pendingFor(c, g.key(), ref);
    }

    /** יציאה מהקבוצה (חבר) או סגירתה (מנהל). החברים מקבלים הודעה; השיחה נשארת לקריאה. */
    static void leave(Context c, Group g) {
        if (g.closed) return;
        if (g.mine()) {
            for (Member m : g.members) queue(c, m.address, simple(g, "x"), c.getString(R.string.group_closed_fallback, g.name), null, 0);
            systemLine(c, g, c.getString(R.string.group_you_closed), false);
        } else {
            queue(c, g.owner, simple(g, "l"), "", null, 0);
            systemLine(c, g, c.getString(R.string.group_you_left), false);
        }
        g.closed = true;
        save(c, g);
        flushAsync(c);
    }

    /** המנהל מוסיף חברים. */
    static void addMembers(Context c, Group g, List<String> addresses, List<String> names) {
        if (!g.mine() || g.closed) return;
        List<Member> added = new ArrayList<Member>();
        for (int i = 0; i < addresses.size(); i++) {
            if (g.member(addresses.get(i)) != null) continue;
            Member m = new Member(addresses.get(i), names.get(i));
            g.members.add(m);
            added.add(m);
        }
        if (added.isEmpty()) return;
        save(c, g);
        StringBuilder sb = new StringBuilder();
        for (Member m : added) { if (sb.length() > 0) sb.append(", "); sb.append(m.name); }
        systemLine(c, g, c.getString(R.string.group_added, sb.toString()), false);
        for (Member m : g.members) queueDefinition(c, g, m); // כולם מקבלים את רשימת החברים המעודכנת
        flushAsync(c);
    }

    /** המנהל מוציא חבר. */
    static void removeMember(Context c, Group g, String address) {
        if (!g.mine()) return;
        Member m = g.member(address);
        if (m == null) return;
        g.members.remove(m);
        save(c, g);
        queue(c, m.address, simple(g, "x"), c.getString(R.string.group_closed_fallback, g.name), null, 0);
        systemLine(c, g, c.getString(R.string.group_removed, m.name), false);
        for (Member o : g.members) queueDefinition(c, g, o);
        flushAsync(c);
    }

    // ------------------------------------------------------------ מסגרות

    private static String message(Group g, String uid, String author, boolean fromOwner, String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("g", g.id);
            o.put("k", "m");
            o.put("n", g.name);
            o.put("i", uid);
            o.put("a", author);
            if (fromOwner) o.put("o", 1);
            o.put("t", text);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private static String simple(Group g, String kind) {
        try {
            JSONObject o = new JSONObject();
            o.put("g", g.id);
            o.put("k", kind);
            o.put("n", g.name);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** הגדרת הקבוצה לחבר אחד: השם, ושמות שאר החברים (בלי הנמען עצמו). */
    private static void queueDefinition(Context c, Group g, Member to) {
        try {
            JSONObject o = new JSONObject();
            o.put("g", g.id);
            o.put("k", "d");
            o.put("n", g.name);
            JSONArray names = new JSONArray();
            for (Member m : g.members) if (m != to) names.put(m.name);
            o.put("m", names);
            queue(c, to.address, o.toString(), c.getString(R.string.group_invite_fallback, g.name), null, 0);
        } catch (JSONException ignored) { }
    }

    /** טקסט רגיל למכשיר שלא מכיר קבוצות. */
    private static String fallback(Group g, String author, String text) {
        return "[" + g.name + "] " + author + ": " + text;
    }

    // ------------------------------------------------------------ קבלה

    /** מזהי הודעות שכבר התקבלו (הגנה מכפילות כשאישור הלך לאיבוד והשולח שלח שוב). */
    private static final LinkedHashSet<String> SEEN = new LinkedHashSet<String>();

    private static synchronized boolean seen(String uid) {
        if (uid == null || uid.length() == 0) return false;
        if (SEEN.contains(uid)) return true;
        SEEN.add(uid);
        if (SEEN.size() > 300) SEEN.remove(SEEN.iterator().next());
        return false;
    }

    /** מטפל ב-GROUP שמגיע בחיבור עם המכשיר בכתובת הזו. */
    static Session.GroupHandler handler(Context c, final String address) {
        final Context app = c.getApplicationContext();
        return new Session.GroupHandler() {
            @Override public boolean onGroup(Session s, long msgId, String json) {
                String real = s.peerName();
                String name = DeviceNames.resolve(app, address, real == null || real.length() == 0 ? address : real);
                return onFrame(app, address, name, json);
            }
        };
    }

    /** true = התקבל (שולחים ACK). גם הודעה שמתעלמים ממנה מאושרת, כדי שהשולח לא ינסה שוב לנצח. */
    static boolean onFrame(Context c, String from, String fromName, String json) {
        JSONObject o;
        try {
            o = new JSONObject(json);
        } catch (JSONException e) {
            return true;
        }
        String id = o.optString("g");
        String k = o.optString("k");
        if (!validId(id)) return true;
        synchronized (Groups.class) {
            Group g = get(c, id);
            if (g != null && g.mine()) {
                Member who = g.member(from);
                if (who == null || g.closed) return true; // רק חברים, ורק כשהקבוצה פתוחה
                if ("m".equals(k)) {
                    String text = o.optString("t");
                    String uid = o.optString("i");
                    if (text.length() == 0 || seen(uid)) return true;
                    if (uid.length() == 0) uid = newHex();
                    storeIn(c, g, who.name, text);
                    for (Member m : g.members) {
                        if (m == who) continue;
                        queue(c, m.address, message(g, uid, who.name, false, text), fallback(g, who.name, text), null, 0);
                    }
                    flushAsync(c);
                } else if ("l".equals(k)) {
                    g.members.remove(who);
                    save(c, g);
                    systemLine(c, g, c.getString(R.string.group_left, who.name), true);
                    for (Member m : g.members) queueDefinition(c, g, m);
                    flushAsync(c);
                }
                return true;
            }
            // אני חבר: מקבלים רק מהמנהל של הקבוצה
            if (g != null && !g.owner.equalsIgnoreCase(from)) return true;
            if ("d".equals(k)) {
                boolean isNew = g == null;
                if (isNew) {
                    g = new Group();
                    g.id = id;
                    g.owner = from;
                    g.created = System.currentTimeMillis();
                }
                g.name = nonEmpty(o.optString("n"), g.name, c.getString(R.string.group_default_name));
                g.ownerName = fromName;
                boolean reopened = g.closed;
                g.closed = false;
                g.members.clear();
                JSONArray names = o.optJSONArray("m");
                if (names != null) for (int i = 0; i < names.length(); i++) g.members.add(new Member("", names.optString(i)));
                save(c, g);
                if (isNew || reopened) systemLine(c, g, c.getString(R.string.group_joined, fromName, g.name), true);
                else Events.post(Events.CHAT, g.key());
            } else if ("m".equals(k)) {
                if (g == null) { // ההזמנה לא הגיעה (גרסה ישנה, או נמחקה): מקימים את הקבוצה מההודעה
                    g = new Group();
                    g.id = id;
                    g.owner = from;
                    g.ownerName = fromName;
                    g.name = nonEmpty(o.optString("n"), "", c.getString(R.string.group_default_name));
                    g.created = System.currentTimeMillis();
                    save(c, g);
                }
                if (g.closed) return true;
                String text = o.optString("t");
                if (text.length() == 0 || seen(o.optString("i"))) return true;
                String author = o.optInt("o", 0) == 1 ? g.ownerName : o.optString("a");
                storeIn(c, g, author, text);
            } else if ("x".equals(k)) {
                if (g != null && !g.closed) {
                    g.closed = true;
                    save(c, g);
                    systemLine(c, g, c.getString(R.string.group_ended), true);
                }
            }
            return true;
        }
    }

    private static String nonEmpty(String a, String b, String def) {
        if (a != null && a.trim().length() > 0) return a.trim();
        if (b != null && b.trim().length() > 0) return b.trim();
        return def;
    }

    private static void storeIn(Context c, Group g, String author, String text) {
        ChatStore.add(c, g.key(), new ChatStore.Msg(System.currentTimeMillis(), false, ChatStore.T_TEXT,
                author + SEP + text, 0, ChatStore.S_UNREAD));
        Events.post(Events.CHAT, g.key());
        BtService.notifyGroup(c, g.key(), g.name + " · " + author, text);
    }

    /** שורת מערכת בשיחת הקבוצה (בלי כותב). notify = להתריע (שינוי שמישהו אחר עשה). */
    private static void systemLine(Context c, Group g, String text, boolean notify) {
        ChatStore.add(c, g.key(), new ChatStore.Msg(System.currentTimeMillis(), false, ChatStore.T_TEXT,
                SEP + text, 0, notify ? ChatStore.S_UNREAD : ChatStore.S_READ));
        Events.post(Events.CHAT, g.key());
        if (notify) BtService.notifyGroup(c, g.key(), g.name, text);
    }

    /** שם הכותב של הודעה נכנסת בשיחת קבוצה ("" = הודעת מערכת), או null אם ההודעה לא בפורמט קבוצה. */
    static String author(String stored) {
        int i = stored.indexOf(SEP);
        return i < 0 ? null : stored.substring(0, i);
    }

    /** גוף ההודעה בלי שם הכותב. */
    static String body(String stored) {
        int i = stored.indexOf(SEP);
        return i < 0 ? stored : stored.substring(i + 1);
    }

    // ------------------------------------------------------------ תור שליחה

    private static final Object OUTBOX_LOCK = new Object();
    private static final Object FLUSH_LOCK = new Object();
    private static final ExecutorService BG = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean SCHEDULED = new AtomicBoolean(false);
    private static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;

    private static SharedPreferences outboxPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("group_outbox", Context.MODE_PRIVATE);
    }

    private static JSONArray loadOutbox(Context c) {
        try {
            return new JSONArray(outboxPrefs(c).getString("q", "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private static void saveOutbox(Context c, JSONArray q) {
        outboxPrefs(c).edit().putString("q", q.toString()).commit();
    }

    /** ref/key: ההודעה בשיחה שלי שתסומן ✓✓ כשכל הנמענים קיבלו (null/0 = בלי). */
    private static void queue(Context c, String to, String json, String fallback, String key, long ref) {
        if (to == null || to.length() == 0) return;
        synchronized (OUTBOX_LOCK) {
            JSONArray q = loadOutbox(c);
            try {
                JSONObject e = new JSONObject();
                e.put("to", to);
                e.put("j", json);
                e.put("f", fallback == null ? "" : fallback);
                e.put("t", System.currentTimeMillis());
                if (key != null && ref != 0) { e.put("k", key); e.put("r", ref); }
                q.put(e);
            } catch (JSONException ignored) { }
            saveOutbox(c, q);
        }
    }

    private static int pendingFor(Context c, String key, long ref) {
        int n = 0;
        synchronized (OUTBOX_LOCK) {
            JSONArray q = loadOutbox(c);
            for (int i = 0; i < q.length(); i++) {
                JSONObject e = q.optJSONObject(i);
                if (e != null && key.equals(e.optString("k")) && e.optLong("r") == ref) n++;
            }
        }
        return n;
    }

    static boolean hasPending(Context c) {
        synchronized (OUTBOX_LOCK) { return loadOutbox(c).length() > 0; }
    }

    /** שולח ברקע את כל מה שממתין (אם אין שליחה שכבר מתוזמנת). */
    static void flushAsync(Context c) {
        final Context app = c.getApplicationContext();
        if (!SCHEDULED.compareAndSet(false, true)) return;
        try {
            BG.execute(new Runnable() {
                @Override public void run() {
                    SCHEDULED.set(false);
                    flushNow(app);
                }
            });
        } catch (RuntimeException e) {
            SCHEDULED.set(false);
        }
    }

    /** הצד השני התחבר אלינו: הזדמנות לשלוח לו מה שממתין. */
    static void onDeviceSeen(Context c, String address) {
        if (hasPendingFor(c, address)) flushAsync(c);
    }

    private static boolean hasPendingFor(Context c, String address) {
        synchronized (OUTBOX_LOCK) {
            JSONArray q = loadOutbox(c);
            for (int i = 0; i < q.length(); i++) {
                JSONObject e = q.optJSONObject(i);
                if (e != null && address.equalsIgnoreCase(e.optString("to"))) return true;
            }
        }
        return false;
    }

    /** מנסה למסור את כל מה שבתור, חיבור אחד לכל מכשיר. רץ בשרשור רקע. */
    static void flushNow(Context c) {
        synchronized (FLUSH_LOCK) {
            JSONArray q;
            synchronized (OUTBOX_LOCK) { q = loadOutbox(c); }
            if (q.length() == 0) return;
            // לפי מכשיר, בסדר ההוספה
            List<String> targets = new ArrayList<String>();
            for (int i = 0; i < q.length(); i++) {
                JSONObject e = q.optJSONObject(i);
                if (e == null) continue;
                String to = e.optString("to").toUpperCase(Locale.US);
                if (!targets.contains(to)) targets.add(to);
            }
            Set<String> delivered = new HashSet<String>(); // "t" של רשומות שנמסרו (מזהה ייחודי מספיק יחד עם הנמען)
            Set<String> touchedRefs = new HashSet<String>();
            long now = System.currentTimeMillis();
            for (String to : targets) {
                List<JSONObject> items = new ArrayList<JSONObject>();
                for (int i = 0; i < q.length(); i++) {
                    JSONObject e = q.optJSONObject(i);
                    if (e != null && to.equalsIgnoreCase(e.optString("to"))) items.add(e);
                }
                List<JSONObject> done = deliverAll(c, to, items);
                for (JSONObject e : done) {
                    delivered.add(entryKey(e));
                    if (e.has("k")) touchedRefs.add(e.optString("k") + "|" + e.optLong("r"));
                }
            }
            // מסירים מהתור את מה שנמסר ואת מה שהתיישן (התור עלול להשתנות בינתיים: קוראים מחדש)
            synchronized (OUTBOX_LOCK) {
                JSONArray cur = loadOutbox(c);
                JSONArray keep = new JSONArray();
                for (int i = 0; i < cur.length(); i++) {
                    JSONObject e = cur.optJSONObject(i);
                    if (e == null || delivered.contains(entryKey(e))) continue;
                    if (now - e.optLong("t") > KEEP_MS) continue;
                    keep.put(e);
                }
                saveOutbox(c, keep);
            }
            for (String kr : touchedRefs) {
                int bar = kr.lastIndexOf('|');
                String key = kr.substring(0, bar);
                long ref = Long.parseLong(kr.substring(bar + 1));
                if (pendingFor(c, key, ref) == 0 && ChatStore.markOutDelivered(c, key, ref)) Events.post(Events.CHAT, key);
            }
        }
    }

    private static String entryKey(JSONObject e) {
        return e.optString("to").toUpperCase(Locale.US) + "|" + e.optLong("t") + "|" + e.optString("j").hashCode();
    }

    /** מוסר למכשיר אחד את כל ההודעות שלו בחיבור אחד. מחזיר את אלה שנמסרו (עד הכשל הראשון). */
    private static List<JSONObject> deliverAll(Context c, String address, List<JSONObject> items) {
        List<JSONObject> done = new ArrayList<JSONObject>();
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        if (a == null || !a.isEnabled() || !Perms.hasBluetooth(c)) return done;
        Session s = null;
        boolean own = true;
        try {
            BluetoothDevice dev = a.getRemoteDevice(address);
            try {
                s = Connector.connect(c, dev, new Connector.QuietListener(), null);
            } catch (IOException e) {
                // אולי כבר יש חיבור פתוח מהמכשיר הזה אלינו (למשל הצ'אט פתוח אצלו)
                Session in = BtService.openSession(address);
                if (in == null || !in.supportsGroups()) return done;
                s = in;
                own = false;
            }
            for (JSONObject e : items) {
                boolean ok;
                if (s.supportsGroups()) {
                    ok = s.sendGroup(e.optString("j")) != 0;
                } else {
                    String f = e.optString("f");
                    ok = f.length() == 0 || s.sendTextWithId(f) != 0;
                }
                if (!ok) break;
                done.add(e);
            }
        } catch (IOException e) {
            // נכשל באמצע: מה שנמסר נשאר ב-done
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // כתובת לא תקינה, הרשאה חסרה
        } finally {
            if (s != null && own) s.close();
        }
        return done;
    }
}
