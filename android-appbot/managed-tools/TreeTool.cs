using System.Globalization;
using System.Text;

namespace WkTools;

/// Clean-room `tree`: written from the manual page and black-box runs of the system tree only.
internal static class TreeTool
{
    private const string Version = "tree (wktools clean-room) 1.0";
    private const string Usage = """
        usage: wktools tree [-adfN] [-L level] [-I pattern] [-P pattern] [--dirsfirst]
                            [--noreport] [--version] [--help] [directory ...]
          -a -d -f -N   all entries / directories only / path prefix / raw names
          -L level      descend at most level directories deep
          -I pattern    hide names matching pattern (* ? [set] and a|b)
          -P pattern    show only files whose names match pattern
          --dirsfirst   list directories before files
          --noreport    omit the directory and file count
        """;

    public static int Run(string[] args)
    {
        var o = new Options { Utf8 = IsUtf8Locale() };
        var roots = new List<string>();
        for (int i = 0; i < args.Length; i++)
        {
            string a = args[i];
            switch (a)
            {
                case "--help": Emit(Usage + "\n"); return 0;
                case "--version": Emit(Version + "\n"); return 0;
                case "--dirsfirst": o.DirsFirst = true; break;
                case "--noreport": o.NoReport = true; break;
                case "-L":
                    if (++i >= args.Length) return Fail("Missing argument to -L option.");
                    if (!int.TryParse(args[i], NumberStyles.None, CultureInfo.InvariantCulture, out int level) || level < 1)
                        return Fail("Invalid level, must be greater than 0.");
                    o.MaxDepth = level;
                    break;
                case "-I":
                case "-P":
                    if (++i >= args.Length) return Fail($"Missing argument to {a} option.");
                    string pattern = args[i];
                    if (Unterminated(pattern)) return Program.Unsupported("tree", $"{a} {pattern} (unterminated '[')");
                    if ((a == "-I" ? o.Exclude : o.Only) is not null) return Program.Unsupported("tree", "repeated " + a);
                    if (a == "-I") o.Exclude = pattern; else o.Only = pattern;
                    break;
                default:
                    if (a.Length < 2 || a[0] != '-') { roots.Add(a); break; }
                    if (a.StartsWith("--")) return Program.Unsupported("tree", a);
                    foreach (char c in a[1..])
                    {
                        switch (c)
                        {
                            case 'a': o.All = true; break;
                            case 'd': o.DirsOnly = true; break;
                            case 'f': o.FullPath = true; break;
                            case 'N': o.Raw = true; break;
                            default: return Program.Unsupported("tree", a);
                        }
                    }
                    break;
            }
        }
        if (roots.Count == 0) roots.Add(".");

        var listing = new Listing(o);
        foreach (string root in roots) listing.Root(root);
        Emit(listing.Finish());
        return listing.Failed ? 2 : 0;
    }

    private sealed class Options
    {
        public bool All, DirsOnly, FullPath, Raw, DirsFirst, NoReport, Utf8;
        public int MaxDepth = int.MaxValue;
        public string? Exclude, Only;
    }

    private readonly record struct Entry(string Name, string Path, string? Target, bool IsDir);
    private sealed class Listing(Options o)
    {
        private readonly StringBuilder _text = new();
        private int _dirs, _files;
        public bool Failed { get; private set; }

        public void Root(string root)
        {
            string shown = o.FullPath ? TrimSlashes(root) : root;
            string head = Escape(shown, o);
            List<Entry>? entries = Directory.Exists(root) ? Read(root) : null;
            if (entries is null)
            {
                // Missing paths exit 2; an unopenable or non-directory root is counted as a file, as the system tree does.
                if (!Directory.Exists(root) && !File.Exists(root) && new FileInfo(root).LinkTarget is null) Failed = true;
                else _files++;
                Line(head + "  [error opening dir]");
                return;
            }
            Line(head);
            if (entries.Count > 0) _dirs++;
            Children(shown, "", entries, 1);
        }
        public string Finish()
        {
            if (o.NoReport) return _text.ToString();
            _text.Append('\n').Append(Count(_dirs, "directory", "directories"));
            if (!o.DirsOnly) _text.Append(", ").Append(Count(_files, "file", "files"));
            return _text.Append('\n').ToString();
        }
        private void Children(string label, string indent, List<Entry> entries, int level)
        {
            for (int i = 0; i < entries.Count; i++)
            {
                Entry e = entries[i];
                bool last = i == entries.Count - 1;
                string shown = o.FullPath ? JoinLabel(label, e.Name) : e.Name;
                string line = indent + Branch(last, o.Utf8) + Escape(shown, o)
                    + (e.Target is null ? "" : " -> " + Escape(e.Target, o));
                if (e.IsDir) _dirs++; else _files++;
                if (!e.IsDir || e.Target is not null || level >= o.MaxDepth) { Line(line); continue; }
                List<Entry>? sub = Read(e.Path);
                if (sub is null)
                {
                    Failed = true;
                    Line(line + "  [error opening dir]");
                    continue;
                }
                Line(line);
                Children(shown, indent + (last ? "    " : o.Utf8 ? "\u2502\u00a0\u00a0 " : "|   "), sub, level + 1);
            }
        }
        /// Applies the hidden, -d, -I and -P filters; sorts by UTF-8 bytes, directories first with --dirsfirst.
        private List<Entry>? Read(string dir)
        {
            List<FileSystemInfo> infos;
            try { infos = new DirectoryInfo(dir).EnumerateFileSystemInfos().ToList(); }
            catch (Exception ex) when (ex is UnauthorizedAccessException or IOException) { return null; }
            var list = new List<Entry>();
            foreach (FileSystemInfo fi in infos)
            {
                string name = fi.Name;
                string path = Path.Combine(dir, name);
                bool isDir = Directory.Exists(path);
                bool realDir = isDir && fi.LinkTarget is null;
                if (!o.All && name.StartsWith('.')) continue;
                if (o.DirsOnly && !isDir) continue;
                if (o.Exclude is { } exclude && Matches(exclude, name)) continue;
                if (o.Only is { } only && !realDir && !Matches(only, name)) continue;
                list.Add(new Entry(name, path, fi.LinkTarget, isDir));
            }
            list.Sort((x, y) =>
            {
                if (o.DirsFirst && x.IsDir != y.IsDir) return x.IsDir ? -1 : 1;
                return Encoding.UTF8.GetBytes(x.Name).AsSpan().SequenceCompareTo(Encoding.UTF8.GetBytes(y.Name).AsSpan());
            });
            return list;
        }
        private void Line(string text) => _text.Append(text).Append('\n');
    }
    private static string Branch(bool last, bool utf8) => utf8 ? (last ? "\u2514\u2500\u2500 " : "\u251C\u2500\u2500 ") : (last ? "`-- " : "|-- ");
    private static string Count(int n, string one, string many) => $"{n} {(n == 1 ? one : many)}";
    private static string TrimSlashes(string s) => s.Length > 0 && s.Trim('/').Length == 0 ? "/" : s.TrimEnd('/');
    private static string JoinLabel(string label, string name) => (label.EndsWith('/') ? label : label + "/") + name;
    /// Default output escapes like the system tree: C locale uses backslash escapes, a UTF-8 locale keeps printable text.
    private static string Escape(string s, Options o)
    {
        if (o.Raw) return s;
        var sb = new StringBuilder();
        if (o.Utf8)
        {
            foreach (char c in s)
            {
                if (c < 0x20 || (c >= 0x7F && c <= 0x9F)) foreach (byte b in Encoding.UTF8.GetBytes(c.ToString())) AppendOctal(sb, b);
                else sb.Append(c);
            }
            return sb.ToString();
        }
        foreach (byte b in Encoding.UTF8.GetBytes(s))
        {
            if (b == '\\') sb.Append("\\\\");
            else if (b == ' ') sb.Append("\\ ");
            else if (b >= 7 && b <= 13) sb.Append('\\').Append("abtnvfr"[b - 7]);
            else if (b < 0x20 || b >= 0x7F) AppendOctal(sb, b);
            else sb.Append((char)b);
        }
        return sb.ToString();
    }
    private static void AppendOctal(StringBuilder sb, byte b) => sb.Append('\\').Append(Convert.ToString(b, 8).PadLeft(3, '0'));
    private static bool IsUtf8Locale() => (Env("LC_ALL") ?? Env("LC_CTYPE") ?? Env("LANG") ?? "").Replace("-", "").Contains("utf8", StringComparison.OrdinalIgnoreCase);
    private static string? Env(string name) => Environment.GetEnvironmentVariable(name) is { Length: > 0 } v ? v : null;

    private static bool Unterminated(string pattern) => pattern.Split('|').Any(p => p.IndexOf('[') is var open && open >= 0 && p.IndexOf(']', open + 1) < 0);
    /// Shell-style matching with `|` alternatives. `[^set]` negates; `!` is literal, as in the system tree.
    private static bool Matches(string pattern, string name) => pattern.Split('|').Any(p => Glob(p, 0, name, 0));

    private static bool Glob(string p, int pi, string s, int si)
    {
        for (; pi < p.Length; pi++, si++)
        {
            if (p[pi] == '*')
            {
                for (int k = si; k <= s.Length; k++)
                    if (Glob(p, pi + 1, s, k)) return true;
                return false;
            }
            if (si >= s.Length) return false;
            if (p[pi] == '?') continue;
            if (p[pi] != '[') { if (p[pi] != s[si]) return false; continue; }
            int end = p.IndexOf(']', pi + 1);
            int j = pi + 1;
            bool negate = p[j] == '^';
            if (negate) j++;
            bool hit = false;
            for (; j < end; j++)
            {
                if (j + 2 < end && p[j + 1] == '-') { hit |= s[si] >= p[j] && s[si] <= p[j + 2]; j += 2; }
                else hit |= s[si] == p[j];
            }
            if (hit == negate) return false;
            pi = end;
        }
        return si == s.Length;
    }
    private static void Emit(string text)
    {
        using Stream stdout = Console.OpenStandardOutput();
        stdout.Write(Encoding.UTF8.GetBytes(text));
    }
    private static int Fail(string message)
    {
        Console.Error.WriteLine("tree: " + message);
        return 1;
    }
}
