using System.Net;
using System.Net.Http.Headers;

namespace WkTools;

/// wget subset on HttpClient. Written clean room from RFC 9110/9111/9112 and black-box runs of wget only.
internal static class WgetTool
{
    private const int MaxRedirects = 20;
    private const string Version = "wget (wktools) 1.0 - HttpClient subset";
    private const string Help = """
        Usage: wget [-qc] [-O FILE|-] [-P DIR] [--header "Name: value"]... URL...
          -q, --quiet              no progress messages (errors are still printed)
          -c, --continue           resume a partial file with a Range request
          -O, --output-document    write to FILE, or to stdout with "-"
          -P, --directory-prefix   save into DIR (created if missing)
              --header             extra request header, repeatable
              --version, --help
        """;

    private sealed class Options
    {
        public bool Quiet, Continue;
        public string? Output, Dir;
        public readonly List<(string Name, string Value)> Headers = [];
        public readonly List<string> Urls = [];
    }

    public static int Run(string[] args)
    {
        var o = new Options();
        int? early = Parse(args, o);
        if (early is not null) return early.Value;
        if (o.Urls.Count == 0) return Fail("missing URL; try --help");
        if (o.Output is not null && o.Urls.Count > 1) return Program.Unsupported("wget", "-O with several URLs");

        using var http = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false })
        {
            Timeout = TimeSpan.FromSeconds(900),
        };
        http.DefaultRequestHeaders.UserAgent.ParseAdd("wktools-wget/1.0");
        int rc = 0;
        foreach (string url in o.Urls)
        {
            int r = Download(http, url, o).GetAwaiter().GetResult();
            if (rc == 0) rc = r;
        }
        return rc;
    }

    /// Returns an exit code when parsing ends the run (help, version, usage error), otherwise null.
    private static int? Parse(string[] args, Options o)
    {
        bool endOfOptions = false;
        for (int i = 0; i < args.Length; i++)
        {
            string a = args[i];
            if (endOfOptions || a == "-" || !a.StartsWith('-')) { o.Urls.Add(a); continue; }
            if (a == "--") { endOfOptions = true; continue; }

            if (a.StartsWith("--"))
            {
                int eq = a.IndexOf('=');
                string name = eq < 0 ? a : a[..eq];
                string? attached = eq < 0 ? null : a[(eq + 1)..];
                switch (name)
                {
                    case "--quiet": o.Quiet = true; break;
                    case "--continue": o.Continue = true; break;
                    case "--version": Console.WriteLine(Version); return 0;
                    case "--help": Console.WriteLine(Help); return 0;
                    case "--output-document":
                    case "--directory-prefix":
                    case "--header":
                        string? v = attached ?? (++i < args.Length ? args[i] : null);
                        if (v is null) return Fail($"option '{name}' requires an argument");
                        if (name == "--header") { if (!AddHeader(o, v)) return Fail($"malformed header '{v}'"); }
                        else if (name == "--output-document") o.Output = v;
                        else o.Dir = v;
                        break;
                    default: return Program.Unsupported("wget", name);
                }
                continue;
            }

            for (int k = 1; k < a.Length; k++)
            {
                char c = a[k];
                if (c == 'q') o.Quiet = true;
                else if (c == 'c') o.Continue = true;
                else if (c is 'O' or 'P')
                {
                    string? v = k + 1 < a.Length ? a[(k + 1)..] : (++i < args.Length ? args[i] : null);
                    if (v is null) return Fail($"option '-{c}' requires an argument");
                    if (c == 'O') o.Output = v; else o.Dir = v;
                    break;
                }
                else return Program.Unsupported("wget", "-" + c);
            }
        }
        return null;
    }

    private static bool AddHeader(Options o, string raw)
    {
        int colon = raw.IndexOf(':');
        if (colon <= 0) return false;
        o.Headers.Add((raw[..colon].Trim(), raw[(colon + 1)..].Trim()));
        return true;
    }

    private static async Task<int> Download(HttpClient http, string url, Options o)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https"))
            return Fail($"unsupported URL '{url}' (http and https only)");

        // The file name comes from the URL as typed, not from a redirect target (as wget does by default).
        Uri origin = uri;
        string file = o.Output ?? Path.Combine(o.Dir ?? ".", FileNameFor(origin));
        long resumeAt = o.Continue && o.Output != "-" ? ExistingLength(file) : 0;
        try
        {
            for (int hop = 0; ; hop++)
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, uri);
                foreach (var (name, value) in o.Headers)
                    if (!IsCredential(name) || SameOrigin(origin, uri)) req.Headers.TryAddWithoutValidation(name, value);
                if (resumeAt > 0) req.Headers.Range = new RangeHeaderValue(resumeAt, null);

                using HttpResponseMessage resp = await http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead);
                if (IsRedirect(resp.StatusCode) && resp.Headers.Location is { } next)
                {
                    if (hop >= MaxRedirects) return Fail("too many redirects", 8);
                    uri = new Uri(uri, next);
                    continue;
                }
                return await Save(resp, o, file, resumeAt);
            }
        }
        catch (HttpRequestException e) { return Fail($"network failure: {e.InnerException?.Message ?? e.Message}", 4); }
        catch (TaskCanceledException) { return Fail($"timed out: {url}", 4); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { return Fail(e.Message, 3); }
    }

    private static async Task<int> Save(HttpResponseMessage resp, Options o, string file, long resumeAt)
    {
        if (resumeAt > 0 && resp.StatusCode == HttpStatusCode.RequestedRangeNotSatisfiable)
        {
            Info(o, $"'{file}': already fully retrieved");
            return 0;
        }
        if (!resp.IsSuccessStatusCode) return Fail($"ERROR {(int)resp.StatusCode}: {resp.ReasonPhrase}", 8);

        if (o.Output == "-")
        {
            await CopyBody(resp, Console.OpenStandardOutput());
            return 0;
        }
        if (o.Output is null && o.Dir is not null) Directory.CreateDirectory(o.Dir);

        if (resumeAt > 0 && resp.StatusCode == HttpStatusCode.PartialContent)
        {
            // Append only when the server's Content-Range starts exactly where the file ends.
            if (resp.Content.Headers.ContentRange?.From != resumeAt)
                return Fail($"bad Content-Range; '{file}' left unchanged", 4);
            await using var fs = new FileStream(file, FileMode.Append, FileAccess.Write);
            await CopyBody(resp, fs);
            Info(o, $"'{file}' saved (resumed)");
            return 0;
        }

        // A full body (including a server that ignored Range) is written through a temp file, then renamed.
        bool replace = o.Output is not null || o.Continue;
        string target = replace ? file : UniqueName(file);
        await WriteThenRename(resp, target, replace);
        Info(o, $"'{target}' saved");
        return 0;
    }

    private static async Task WriteThenRename(HttpResponseMessage resp, string target, bool overwrite)
    {
        string full = Path.GetFullPath(target);
        string temp = Path.Combine(Path.GetDirectoryName(full)!, $".{Path.GetFileName(full)}.{Guid.NewGuid():N}.part");
        try
        {
            await using (var fs = new FileStream(temp, FileMode.CreateNew, FileAccess.Write))
                await CopyBody(resp, fs);
            File.Move(temp, full, overwrite);
        }
        finally
        {
            if (File.Exists(temp)) File.Delete(temp);
        }
    }

    private static async Task CopyBody(HttpResponseMessage resp, Stream dst)
    {
        await using Stream src = await resp.Content.ReadAsStreamAsync();
        await src.CopyToAsync(dst);
        await dst.FlushAsync();
    }

    private static string UniqueName(string file)
    {
        if (!File.Exists(file)) return file;
        for (int n = 1; n < 10000; n++)
            if (!File.Exists($"{file}.{n}")) return $"{file}.{n}";
        throw new IOException($"no free file name for '{file}'");
    }

    private static long ExistingLength(string file) => File.Exists(file) ? new FileInfo(file).Length : 0;

    /// Last path segment, percent-decoded as UTF-8; "index.html" for a directory URL. Unsafe characters become "_".
    private static string FileNameFor(Uri uri)
    {
        string decoded = Uri.UnescapeDataString(uri.AbsolutePath.Split('/').Last());
        string safe = new(decoded.Select(c => c < 0x20 || "<>:\"/\\|?*".Contains(c) ? '_' : c).ToArray());
        safe = safe.Trim();
        return safe is "" or "." or ".." ? "index.html" : safe;
    }

    private static bool IsCredential(string name) =>
        name.Equals("Authorization", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("Cookie", StringComparison.OrdinalIgnoreCase);

    private static bool SameOrigin(Uri a, Uri b) => a.Scheme == b.Scheme && a.Host == b.Host && a.Port == b.Port;

    private static bool IsRedirect(HttpStatusCode code) => code is HttpStatusCode.MovedPermanently or HttpStatusCode.Found
        or HttpStatusCode.SeeOther or HttpStatusCode.TemporaryRedirect or HttpStatusCode.PermanentRedirect;

    private static void Info(Options o, string message)
    {
        if (!o.Quiet) Console.Error.WriteLine(message);
    }

    private static int Fail(string message, int code = 2)
    {
        Console.Error.WriteLine("wget: " + message);
        return code;
    }
}
