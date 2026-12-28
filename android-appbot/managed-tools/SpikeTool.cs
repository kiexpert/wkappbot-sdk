using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;

namespace WkTools;

/// Temporary: proves the managed runtime inside the app (TLS, zlib, SHA1, a Hangul file name, raw stdin bytes).
internal static class SpikeTool
{
    public static int Run(string[] args)
    {
        var failed = 0;
        void Row(string label, Func<string> body)
        {
            try { Console.WriteLine($"PASS {label}: {body()}"); }
            catch (Exception e) { failed++; Console.WriteLine($"FAIL {label}: {e.GetType().Name}: {e.Message} {e.InnerException?.Message}"); }
        }
        if (args is ["start"]) return 0;
        Row("runtime", () => $"{System.Runtime.InteropServices.RuntimeInformation.FrameworkDescription} mono={Type.GetType("Mono.Runtime") != null} corelib={typeof(object).Assembly.FullName}");
        Row("tls", () =>
        {
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(20) };
            return $"{http.GetStringAsync("https://github.com/robots.txt").GetAwaiter().GetResult().Length} characters";
        });
        Row("zlib", () =>
        {
            var packed = new MemoryStream();
            using (var z = new ZLibStream(packed, CompressionMode.Compress, true)) z.Write(Encoding.UTF8.GetBytes("바늘바늘바늘"));
            packed.Position = 0;
            using var back = new StreamReader(new ZLibStream(packed, CompressionMode.Decompress));
            return back.ReadToEnd();
        });
        Row("sha1", () => Convert.ToHexString(SHA1.HashData("abc"u8)));
        Row("hangul file", () =>
        {
            File.WriteAllText("건초.txt", "바늘");
            return File.ReadAllText(Directory.GetFiles(".", "건초*").Single());
        });
        Row("raw stdin", () =>
        {
            var bytes = new byte[64];
            var n = Console.OpenStandardInput().Read(bytes, 0, bytes.Length);
            return $"{n} bytes {Convert.ToHexString(bytes, 0, n)} redirected={Console.IsInputRedirected}";
        });
        return failed == 0 ? 0 : 1;
    }
}
