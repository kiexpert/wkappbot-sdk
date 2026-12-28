using System.Diagnostics;

namespace WKAppBot.Launcher;

partial class Program
{
    /// <summary>
    /// Print what `wkappbot-core --version` prints, from the core file's version resource, without starting it.
    /// Returns false (the caller then starts core as before) when there is no core or it carries no version.
    /// </summary>
    static bool TryPrintCoreVersion()
    {
        try
        {
            var core = Path.Combine(Path.GetDirectoryName(ExeLocation.Path) ?? ".", "wkappbot-core.exe");
            if (!File.Exists(core)) return false;
            var version = FileVersionInfo.GetVersionInfo(core).ProductVersion?.Split('+')[0].Trim();
            if (string.IsNullOrEmpty(version)) return false;
            Console.Out.WriteLine($"wkappbot v{version}");
            Console.Out.Flush();
            return true;
        }
        catch { return false; }
    }
}
