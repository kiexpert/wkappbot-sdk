namespace WKAppBot.Launcher;

partial class Program
{
    /// <summary>
    /// Owner security rule (2026-11-18), previously carried by the installed wkappbot.cmd shim: on an installed copy
    /// ask / agent / chat are refused with exit 3 and nothing is sent anywhere. Also sets the installed default output
    /// budget when the caller did not set one. A development copy (no marker beside the exe) is unchanged.
    /// Returns the exit code to stop with, or null to carry on.
    /// </summary>
    static int? ApplyInstalledCopyRules(string[] args)
    {
        if (!ExeLocation.IsInstalledCopy) return null;

        var calledAs = System.IO.Path.GetFileNameWithoutExtension(Environment.GetCommandLineArgs().FirstOrDefault() ?? "");
        var first = calledAs.Equals("wkchat", StringComparison.OrdinalIgnoreCase) ? "chat" : args.FirstOrDefault() ?? "";
        if (first.ToLowerInvariant() is "ask" or "agent" or "chat")
        {
            Console.Error.WriteLine($"wkappbot: '{first.ToLowerInvariant()}' is not available in this installation.");
            return 3;
        }

        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("WKAPPBOT_OUTPUT_BUDGET")))
            Environment.SetEnvironmentVariable("WKAPPBOT_OUTPUT_BUDGET", "7777");
        return null;
    }
}
