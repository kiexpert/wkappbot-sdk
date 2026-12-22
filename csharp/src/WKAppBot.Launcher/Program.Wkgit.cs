using System.Diagnostics;

namespace WKAppBot.Launcher;

partial class Program
{
    /// <summary>
    /// Invoked as wkgit / wkgit.exe: run "wkappbot-core git &lt;args&gt;". The core inherits standard input, output and error
    /// (nothing is redirected, so bytes pass unchanged) and its exit code is returned. Launcher flags are not parsed here,
    /// because git has options of its own with the same names. Returns null when called by any other name.
    /// </summary>
    static int? RunAsWkgit(string[] args)
    {
        var calledAs = System.IO.Path.GetFileNameWithoutExtension(Environment.GetCommandLineArgs().FirstOrDefault() ?? "");
        if (!calledAs.Equals("wkgit", StringComparison.OrdinalIgnoreCase)) return null;

        var psi = new ProcessStartInfo(ResolveCoreExe()) { UseShellExecute = false };
        psi.ArgumentList.Add("git");
        foreach (var arg in args) psi.ArgumentList.Add(arg);
        try
        {
            using var core = Process.Start(psi)!;
            core.WaitForExit();
            return core.ExitCode;
        }
        catch (System.ComponentModel.Win32Exception ex)
        {
            Console.Error.WriteLine($"wkgit: cannot start the core: {ex.Message}");
            return 127;
        }
    }
}
