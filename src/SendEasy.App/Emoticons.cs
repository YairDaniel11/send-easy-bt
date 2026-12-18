using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Media;
using System.Windows.Shapes;

namespace SendEasy.App;

/// <summary>
/// אייקוני רגש בצ'אט. בפרוטוקול ובהיסטוריה הם נשמרים כקוד טקסט (תאימות לגרסאות ישנות ולאפליקציה בטלפון),
/// למשל :) שמח, :( עצוב, :+1: לייק, :heart: לב. בהצגה הקודים מוחלפים בתמונה (Noto Emoji).
/// הרשימה זהה לזו שבאפליקציית האנדרואיד (Emoticons.java).
/// </summary>
static class Emoticons
{
    /// <summary>Group: קבוצה בתפריט הבחירה (0 = ראשי, 1 = פרצופים, 2 = ידיים ולב, 3 = חגיגה וחפצים).</summary>
    public sealed record Item(string Code, string Glyph, string Name, string File, int Group = 0);

    public static readonly Item[] All =
    {
        new(":)", "\U0001F642", "שמח", "happy"),
        new(":(", "\U0001F61E", "עצוב", "sad"),
        new(":+1:", "\U0001F44D", "לייק", "like"),
        new(":-1:", "\U0001F44E", "דיסלייק", "dislike"),
        new(":pray:", "\U0001F64F", "תודה", "thanks"),
        new(":laugh:", "\U0001F602", "צוחק עד דמעות", "laugh", 1),
        new(":smile:", "\U0001F604", "חיוך רחב", "smile", 1),
        new(":wink:", "\U0001F609", "קריצה", "wink", 1),
        new(":shy:", "\U0001F60A", "מסמיק", "shy", 1),
        new(":sweat:", "\U0001F605", "חיוך נבוך", "sweat", 1),
        new(":cool:", "\U0001F60E", "מגניב", "cool", 1),
        new(":think:", "\U0001F914", "חושב", "think", 1),
        new(":wow:", "\U0001F62E", "מופתע", "wow", 1),
        new(":cry:", "\U0001F622", "בוכה", "cry", 1),
        new(":angry:", "\U0001F620", "כועס", "angry", 1),
        new(":sleep:", "\U0001F634", "ישן", "sleep", 1),
        new(":hug:", "\U0001F917", "חיבוק", "hug", 1),
        new(":heart:", "\u2764\uFE0F", "לב", "heart", 2),
        new(":ok:", "\U0001F44C", "בסדר גמור", "ok", 2),
        new(":clap:", "\U0001F44F", "מחיאות כפיים", "clap", 2),
        new(":strong:", "\U0001F4AA", "חזק", "strong", 2),
        new(":wave:", "\U0001F44B", "נפנוף שלום", "wave", 2),
        new(":check:", "\u2705", "וי", "check", 2),
        new(":x:", "\u274C", "איקס", "cross", 2),
        new(":100:", "\U0001F4AF", "מאה אחוז", "hundred", 2),
        new(":fire:", "\U0001F525", "אש", "fire", 2),
        new(":star:", "\u2B50", "כוכב", "star", 2),
        new(":party:", "\U0001F389", "מסיבה", "party", 3),
        new(":gift:", "\U0001F381", "מתנה", "gift", 3),
        new(":cake:", "\U0001F382", "עוגה", "cake", 3),
        new(":flower:", "\U0001F338", "פרח", "flower", 3),
        new(":candle:", "\U0001F56F\uFE0F", "נר", "candle", 3),
        new(":book:", "\U0001F4D6", "ספר", "book", 3),
        new(":phone:", "\U0001F4F1", "טלפון", "phone", 3),
        new(":clock:", "\u23F0", "שעון", "clock", 3),
        new(":sun:", "\u2600\uFE0F", "שמש", "sun", 3),
    };

    static readonly string[] GroupNames = { "", "פרצופים", "ידיים, לב וסימנים", "חגיגה וחפצים" };

    // הארוכים קודם, כדי ש-:+1: לא ייתפס חלקית
    static readonly Regex CodeRx = new(
        string.Join("|", All.Select(i => i.Code).OrderByDescending(c => c.Length).Select(Regex.Escape)),
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    static Item? ByCode(string code) => All.FirstOrDefault(i => i.Code.Equals(code, StringComparison.OrdinalIgnoreCase));

    /// <summary>ממלא TextBlock בטקסט, כשכל קוד מוחלף באייקון מצויר בגודל הגופן.</summary>
    public static void Fill(TextBlock tb, string text, double fontSize)
    {
        tb.Inlines.Clear();
        text = ToCodes(text); // גם אימוג'י רגיל שהוקלד/הגיע מהטלפון מוצג כתמונה אחידה
        int pos = 0;
        foreach (Match m in CodeRx.Matches(text))
        {
            if (IsInsideUrl(text, m.Index)) continue;
            if (m.Index > pos) tb.Inlines.Add(new Run(text[pos..m.Index]));
            var item = ByCode(m.Value);
            if (item == null) { tb.Inlines.Add(new Run(m.Value)); }
            else
            {
                var icon = Icon(item.File, fontSize * 1.35);
                icon.Margin = new Thickness(1, 0, 1, -fontSize * 0.25);
                tb.Inlines.Add(new InlineUIContainer(icon) { BaselineAlignment = BaselineAlignment.Center });
            }
            pos = m.Index + m.Length;
        }
        if (pos < text.Length) tb.Inlines.Add(new Run(text[pos..]));
    }

    static bool IsInsideUrl(string text, int index)
    {
        int ws = text.LastIndexOfAny(new[] { ' ', '\n', '\t' }, Math.Max(0, index - 1));
        var word = text[(ws < 0 ? 0 : ws + 1)..index];
        return word.Contains("://");
    }

    /// <summary>קודים → תווי אימוג'י (להצגה בתיבת ההקלדה ובתצוגות מקדימות, שהן טקסט רגיל).</summary>
    public static string ToGlyphs(string text) =>
        CodeRx.Replace(text, m => ByCode(m.Value)?.Glyph ?? m.Value);

    /// <summary>תווי אימוג'י → קודים (לפני השליחה).</summary>
    public static string ToCodes(string text)
    {
        foreach (var i in All)
        {
            text = text.Replace(i.Glyph, i.Code);
            var bare = i.Glyph.TrimEnd('\uFE0F'); // אותו אימוג'י בלי בורר הסגנון (למשל לב שהוקלד במקלדת)
            if (bare.Length > 0 && bare != i.Glyph) text = text.Replace(bare, i.Code);
        }
        return text;
    }

    public static bool HasCode(string text) => CodeRx.IsMatch(text);

    // ---- תמונות (Noto Emoji, Apache 2.0) ----

    static readonly Dictionary<string, System.Windows.Media.Imaging.BitmapImage> Cache = new();

    static System.Windows.Media.Imaging.BitmapImage Bitmap(string file)
    {
        if (Cache.TryGetValue(file, out var b)) return b;
        b = new System.Windows.Media.Imaging.BitmapImage(new Uri($"pack://application:,,,/Assets/emoji/{file}.png"));
        b.Freeze();
        return Cache[file] = b;
    }

    /// <summary>אייקון האימוג'י בגודל הנתון (פיקסלים לוגיים).</summary>
    public static FrameworkElement Icon(string file, double size)
    {
        var img = new Image { Source = Bitmap(file), Width = size, Height = size, Stretch = Stretch.Uniform };
        RenderOptions.SetBitmapScalingMode(img, BitmapScalingMode.HighQuality);
        return img;
    }

    /// <summary>מפצל טקסט לחלקי טקסט וקודים (לתיבת ההקלדה). Item != null = קוד אייקון.</summary>
    public static List<(string Text, Item? Item)> Split(string text)
    {
        var res = new List<(string, Item?)>();
        int pos = 0;
        foreach (Match m in CodeRx.Matches(text))
        {
            if (IsInsideUrl(text, m.Index)) continue;
            var item = ByCode(m.Value);
            if (item == null) continue;
            if (m.Index > pos) res.Add((text[pos..m.Index], null));
            res.Add((m.Value, item));
            pos = m.Index + m.Length;
        }
        if (pos < text.Length) res.Add((text[pos..], null));
        return res;
    }
    /// <summary>תפריט בחירת אייקון: חמשת הנפוצים בראש, והשאר בתתי-תפריטים לפי נושא. מפעיל את onPick עם הפריט שנבחר.</summary>
    public static ContextMenu BuildMenu(Action<Item> onPick)
    {
        var menu = new ContextMenu { FlowDirection = FlowDirection.RightToLeft };
        foreach (var item in All.Where(i => i.Group == 0)) menu.Items.Add(MenuFor(item, onPick));
        for (int g = 1; g < GroupNames.Length; g++)
        {
            var sub = new MenuItem { Header = new TextBlock { Text = GroupNames[g], FontFamily = new FontFamily("Segoe UI"), FontSize = 14 } };
            foreach (var item in All.Where(i => i.Group == g)) sub.Items.Add(MenuFor(item, onPick));
            menu.Items.Add(sub);
        }
        return menu;
    }

    static MenuItem MenuFor(Item item, Action<Item> onPick)
    {
        var sp = new StackPanel { Orientation = Orientation.Horizontal };
        sp.Children.Add(Icon(item.File, 24));
        sp.Children.Add(new TextBlock { Text = "  " + item.Name + "  ", FontFamily = new FontFamily("Segoe UI"), FontSize = 14, VerticalAlignment = VerticalAlignment.Center });
        sp.Children.Add(new TextBlock { Text = item.Code, FlowDirection = FlowDirection.LeftToRight, FontFamily = new FontFamily("Segoe UI"), FontSize = 13, Opacity = 0.55, VerticalAlignment = VerticalAlignment.Center });
        var mi = new MenuItem { Header = sp };
        mi.Click += (_, _) => onPick(item);
        return mi;
    }
}
