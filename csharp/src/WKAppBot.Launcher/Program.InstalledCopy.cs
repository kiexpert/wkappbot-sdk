using System.Text;

namespace WKAppBot.Launcher;

partial class Program
{
    /// <summary>
    /// Owner security rule (2026-11-18), previously carried by the installed wkappbot.cmd shim and now the only barrier:
    /// on an installed copy ask / agent / chat are refused with exit 3 and nothing is sent anywhere. Also sets the
    /// installed default output budget when the caller did not set one. A development copy (no marker beside the exe)
    /// is unchanged. Returns the exit code to stop with, or null to carry on.
    /// </summary>
    static int? ApplyInstalledCopyRules(string[] args)
    {
        if (!ExeLocation.IsInstalledCopy) return null;

        if (RefusedCommand(CommandThatWouldRun(args)) is string blocked)
            return Refuse(blocked, Console.Error);

        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("WKAPPBOT_OUTPUT_BUDGET")))
            Environment.SetEnvironmentVariable("WKAPPBOT_OUTPUT_BUDGET", "7777");
        return null;
    }

    static int Refuse(string command, TextWriter stderr)
    {
        stderr.WriteLine($"wkappbot: '{command}' is not available in this installation.");
        stderr.Flush();
        return 3;
    }

    static string? RefusedCommand(string command)
        => command.ToLowerInvariant() is "ask" or "agent" or "chat" ? command.ToLowerInvariant() : null;

    /// <summary>
    /// The command Main would end up running, found with the same steps Main takes: the busybox name the process was
    /// called by, --args-file expansion, then the launcher's own control flags.
    /// </summary>
    static string CommandThatWouldRun(string[] args)
    {
        var calledAs = System.IO.Path.GetFileNameWithoutExtension(Environment.GetCommandLineArgs().FirstOrDefault() ?? "")
            .ToLowerInvariant();
        var effective = ApplyBusybox(calledAs, args);
        TryExpandArgsFile(ref effective, out _); // a missing file is reported by Main
        return SkipLeadingLauncherFlags(effective);
    }

    /// <summary>Busybox: a11y.exe, wkchat.exe, ... prepend their implicit command.</summary>
    static string[] ApplyBusybox(string exeBase, string[] args)
    {
        var implicitCmd = BusyboxAliases
            .Where(x => exeBase == x.name || exeBase.Contains(x.name))
            .Select(x => x.cmd)
            .FirstOrDefault();
        if (implicitCmd == null) return args;
        // grap/grep: pass the alias name to Core (not "logcat") -- Core handles arg-order translation + help.
        var prependCmd = (exeBase == "grap" || exeBase == "grep") ? exeBase : implicitCmd;
        // wkedit: prepend "file" + "edit" (two args, not one)
        if (exeBase == "wkedit") return new[] { "file", "edit" }.Concat(args).ToArray();
        if (args.Length == 0 || args[0].ToLowerInvariant() != prependCmd)
            return new[] { prependCmd }.Concat(args).ToArray();
        return args;
    }

    /// <summary>--args-file &lt;path&gt;: replace the pair with the file's non-empty UTF-8 lines, one argument each.</summary>
    static bool TryExpandArgsFile(ref string[] args, out string? missing)
    {
        missing = null;
        var i = Array.FindIndex(args, a => a == "--args-file");
        if (i < 0 || i + 1 >= args.Length) return true;
        var path = args[i + 1];
        if (!File.Exists(path)) { missing = path; return false; }
        var fileArgs = File.ReadAllLines(path, Encoding.UTF8).Where(l => l.Length > 0).ToArray();
        args = args[..i].Concat(fileArgs).Concat(args[(i + 2)..]).ToArray();
        return true;
    }

    /// <summary>
    /// First argument that is not a launcher control flag (or such a flag's value). --only-eye, --only-core, --stderr
    /// and --core are removed by Main wherever they stand; --sudo, --timeout and --timeout-exit may lead the command.
    /// </summary>
    static string SkipLeadingLauncherFlags(string[] args)
    {
        for (var i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--only-eye" or "--only-core" or "--stderr" or "--sudo": break;
                case "--core" or "--timeout" or "--timeout-exit": i++; break;
                default: return args[i];
            }
        }
        return "";
    }
}
