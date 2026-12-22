namespace WKAppBot.Launcher;

/// <summary>
/// Where the launcher really lives. Started through a symlink, Environment.ProcessPath can name the link, so
/// wkappbot-core.exe and its data must be looked up beside the final target. Busybox names are NOT taken from here:
/// they keep following the name the process was called with (argv0).
/// </summary>
internal static class ExeLocation
{
    static string? _path;

    public static string? Path => _path ??= Resolve(Environment.ProcessPath);

    /// <summary>Marker the npm installer leaves beside an installed copy.</summary>
    public static bool IsInstalledCopy =>
        File.Exists(System.IO.Path.Combine(System.IO.Path.GetDirectoryName(Path ?? "") ?? ".", ".wkappbot-code-install"));

    static string? Resolve(string? processPath)
    {
        if (string.IsNullOrEmpty(processPath)) return processPath;
        try { return File.ResolveLinkTarget(processPath, returnFinalTarget: true)?.FullName ?? processPath; }
        catch { return processPath; } // not resolvable (permissions, odd volume): keep the path we were started with
    }
}
